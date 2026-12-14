package com.github.digitallyrefined.androidipcamera.helpers

import kotlin.math.abs

/**
 * Pure-JVM frame-difference motion detector working on a coarse luma grid.
 *
 * Each sampled frame is reduced to [GRID_W]×[GRID_H] block averages and compared against a slowly
 * adapting background. A cell counts as changed when it differs by more than the sensitivity's
 * threshold after removing the frame-wide brightness shift (so auto-exposure drift is ignored).
 * Motion starts after [startFrames] consecutive positive frames and ends [holdMs] after the last.
 * Lighting changes re-seed the background instead of counting as motion: a jump in overall
 * brightness of more than [LIGHTING_JUMP] (e.g. an off-frame TV cutting between scenes, a lamp)
 * or a change covering most of the frame. Detection then pauses for [LIGHTING_HOLD_FRAMES].
 * For [warmupMs] after the first frame (and after every [reset] or [startWarmup]) the background
 * just follows the scene, because a freshly opened camera spends a few seconds settling exposure,
 * white balance and focus, and that settling looks like motion.
 */
class MotionDetectorCore(
    private val sensitivity: () -> Int = { 5 },      // 1 (least) .. 10 (most sensitive)
    private val holdMs: Long = 8_000L,
    private val startFrames: Int = 2,
    private val warmupMs: Long = 0L,
    private val onMotion: (Boolean) -> Unit,
) {
    companion object {
        const val GRID_W = 48
        const val GRID_H = 27
        private const val CELLS = GRID_W * GRID_H
        private const val LIGHTING_CHANGE_FRACTION = 0.5
        /** Relative jump in mean brightness treated as a lighting change (tuned on TV-lit footage). */
        private const val LIGHTING_JUMP = 0.35
        private const val LIGHTING_HOLD_FRAMES = 5
        private const val MAX_RESEED_FRAMES = 10
        private const val BG_ALPHA = 0.05
    }

    private val bg = DoubleArray(CELLS)
    private val cur = DoubleArray(CELLS)
    /** 1 for cells inside the enabled motion zones; null means the whole frame. */
    @Volatile private var zoneMask: ByteArray? = null
    @Volatile private var zoneCells = CELLS
    private var seeded = false
    private var reseedFrames = 0
    /** Wall-clock start of the post-camera-start warm-up, or null when none is pending. */
    private var warmupStartedAtMs: Long? = null
    private var positives = 0
    /** Timestamp of the last frame that counted as motion (0 until the first detection). */
    @Volatile var lastMotionAtMs = 0L
        private set
    private var cooldown = 0

    @Volatile var active = false
        private set
    /** Fraction of grid cells that changed on the last evaluated frame (diagnostics / UI). */
    @Volatile var lastChangedFraction = 0.0
        private set

    fun reset() {
        seeded = false; reseedFrames = 0; positives = 0; warmupStartedAtMs = null
        if (active) { active = false; onMotion(false) }
    }

    /**
     * Start the post-camera-start warm-up at [nowMs]. Called when a camera session becomes ready,
     * so the window covers the settling frames even before the first one is sampled. The next
     * frame re-seeds the background and an event that was already active is left alone: this only
     * pauses decisions, it does not report motion as cleared.
     */
    fun startWarmup(nowMs: Long) {
        if (warmupMs <= 0L) return
        warmupStartedAtMs = nowMs
        seeded = false
        reseedFrames = 0
        positives = 0
    }

    /**
     * Restrict the changed-cell count to these grid cells. Null (or an empty mask) means the whole
     * frame. The mask is produced by [MotionZoneMapper] in raw sensor grid space.
     */
    fun setZoneMask(mask: ByteArray?) {
        if (mask != null && mask.size != CELLS) {
            zoneMask = null
            zoneCells = CELLS
            return
        }
        zoneMask = mask
        zoneCells = mask?.count { it.toInt() != 0 }?.takeIf { it > 0 } ?: CELLS
        // A zone change must not be reported as motion from the old baseline.
        reset()
    }

    /**
     * Re-seed the background over a few frames without ending an active event. Used after a torch
     * switch so the brightness step is absorbed as the new baseline instead of being reported as
     * motion, even when the switch lands a frame or two after this call.
     */
    fun reseed(frames: Int = 3) {
        seeded = false
        positives = 0
        reseedFrames = frames.coerceIn(1, MAX_RESEED_FRAMES)
    }

    /**
     * Evaluate one frame. [luma] is read as unsigned bytes at index `y * rowStride + x * pixelStride`.
     */
    fun process(luma: (Int) -> Int, width: Int, height: Int, rowStride: Int, pixelStride: Int, nowMs: Long) {
        if (width < GRID_W || height < GRID_H) return
        // Block averages over a sparse 4×4 sample per cell — plenty for motion and cheap at 1080p.
        val cw = width / GRID_W; val ch = height / GRID_H
        for (gy in 0 until GRID_H) for (gx in 0 until GRID_W) {
            var sum = 0
            for (sy in 0 until 4) {
                val y = gy * ch + (sy * ch) / 4 + ch / 8
                val row = y * rowStride
                for (sx in 0 until 4) {
                    val x = gx * cw + (sx * cw) / 4 + cw / 8
                    sum += luma(row + x * pixelStride)
                }
            }
            cur[gy * GRID_W + gx] = sum / 16.0
        }
        evaluate(nowMs)
    }

    /** Variant for tests/callers that already have a grid of [GRID_W]×[GRID_H] luma values. */
    fun processGrid(grid: DoubleArray, nowMs: Long) {
        require(grid.size == CELLS)
        grid.copyInto(cur)
        evaluate(nowMs)
    }

    private fun evaluate(nowMs: Long) {
        // Seed on the first frame, and keep re-seeding for a few frames after a torch switch so
        // the new brightness (which may arrive asynchronously) becomes the baseline.
        if (!seeded || reseedFrames > 0) {
            cur.copyInto(bg)
            seeded = true
            // A warm-up started by startWarmup() keeps the session-ready timestamp; otherwise the
            // first frame after a reset starts it, as before. A torch reseed must not start one.
            if (warmupStartedAtMs == null && reseedFrames == 0) warmupStartedAtMs = nowMs
            reseedFrames = (reseedFrames - 1).coerceAtLeast(0)
            positives = 0
            return
        }
        // Still warming up: track the scene instead of judging it. A clock that went backwards
        // (negative elapsed) ends the warm-up rather than stalling detection until it catches up.
        val warmupStart = warmupStartedAtMs
        if (warmupMs > 0L && warmupStart != null) {
            val warmingUpFor = nowMs - warmupStart
            when {
                warmingUpFor < 0L -> warmupStartedAtMs = null
                warmingUpFor < warmupMs -> {
                    cur.copyInto(bg); lastChangedFraction = 0.0
                    return
                }
                else -> warmupStartedAtMs = null
            }
        }
        var shift = 0.0
        var bgMean = 0.0
        for (i in 0 until CELLS) { shift += cur[i] - bg[i]; bgMean += bg[i] }
        shift /= CELLS; bgMean /= CELLS
        val s = sensitivity().coerceIn(1, 10)
        val threshold = 34.0 - s * 2.6            // luma delta per cell: ~31 (s=1) .. 8 (s=10)
        val areaFraction = 0.04 / s               // share of the frame: 4% (s=1) .. 0.4% (s=10)
        val mask = zoneMask
        var changed = 0
        for (i in 0 until CELLS) {
            if (mask != null && mask[i].toInt() == 0) continue
            if (abs(cur[i] - bg[i] - shift) > threshold) changed++
        }
        val fraction = changed.toDouble() / CELLS
        lastChangedFraction = fraction

        if (fraction > LIGHTING_CHANGE_FRACTION || abs(shift) / maxOf(bgMean, 10.0) > LIGHTING_JUMP) {
            // Lighting change (TV scene cut, lamp, camera moved): re-seed, don't call it motion.
            cur.copyInto(bg); positives = 0; cooldown = LIGHTING_HOLD_FRAMES
            endIfIdle(nowMs)
            return
        }
        // Adapt slowly toward the current frame so gradual light changes fade into the background.
        for (i in 0 until CELLS) bg[i] += (cur[i] - bg[i]) * BG_ALPHA
        if (cooldown > 0) { cooldown--; endIfIdle(nowMs); return }

        val requiredCells = (zoneCells * areaFraction).toInt().coerceAtLeast(1)
        if (changed >= requiredCells) {
            positives++
            if (positives >= startFrames) {
                lastMotionAtMs = nowMs
                if (!active) { active = true; onMotion(true) }
            }
        } else {
            positives = 0
            endIfIdle(nowMs)
        }
    }

    private fun endIfIdle(nowMs: Long) {
        if (active && nowMs - lastMotionAtMs >= holdMs) { active = false; onMotion(false) }
    }
}
