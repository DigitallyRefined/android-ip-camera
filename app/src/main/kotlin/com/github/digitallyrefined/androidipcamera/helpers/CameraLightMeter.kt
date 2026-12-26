package com.github.digitallyrefined.androidipcamera.helpers

import androidx.camera.core.ImageProxy
import java.nio.ByteBuffer
import kotlin.math.max

/**
 * Live camera brightness telemetry for the Camera AE auto-night-mode trigger.
 *
 * Two sources feed it:
 *  - Camera2 `CaptureResult` values (ISO / exposure / frame duration) on CameraX/manual sessions.
 *  - Average luma from live preview/analysis frames when capture results are unavailable
 *    (notably the legacy Camera1 stream).
 *
 * Processed night stills are never a source: they are deliberately brightened, so using their luma
 * makes night mode turn itself off and immediately back on.
 *
 * The decision uses hysteresis and dwell times so a passing light or a single dark frame cannot
 * flap night mode:
 *  - Enter night: ISO >= threshold% of maximum AND exposure >= 90% of the frame duration,
 *    OR a clearly dark frame luma (<= 40).
 *  - Exit day: low ISO/exposure AND a bright frame luma (default >= 60, configurable). When luma
 *    is unavailable the AE decision is used alone.
 *  - Luma-only fallback: enter below 40, exit at/above the configured day-exit luma (default 60,
 *    0..255 scale). The gap is wide enough not to flap on a dim room, and lowering the exit luma
 *    lets dim indoor scenes leave night mode when their fully lit frames stay below 60.
 *  - A nearly pure-white day-referenced frame (luma >= 240) exits night mode even when AE
 *    telemetry still looks dark, because an overexposed scene otherwise stays on indefinitely.
 *  - 15 seconds of continuous darkness to enter, 60 seconds of continuous brightness to leave,
 *    10 seconds for an almost-white frame.
 *  - While [LowLightExposure] drives the sensor, the scene is dark by definition: the brightened
 *    video says as little about the light as a night still does.
 */
object CameraLightMeter {
    /** Which pipeline supplied the latest metering sample. */
    enum class Source(val label: String) {
        NONE("none"),
        VIDEO("video"),
        NIGHT_PREVIEW("night-preview"),
        NIGHT_ANALYSIS("night-analysis"),
    }

    data class Sample(
        val iso: Int?,
        val isoMax: Int?,
        val exposureNs: Long?,
        val frameDurationNs: Long?,
        val luma: Float?,
        val atMs: Long,
    )

    const val DEFAULT_THRESHOLD_PERCENT = 90
    const val MIN_THRESHOLD_PERCENT = 50
    const val MAX_THRESHOLD_PERCENT = 100

    /** Day-exit luma range. The default works for most sensors; dim indoor scenes can lower it. */
    const val DEFAULT_EXIT_LUMA = 60
    const val MIN_EXIT_LUMA = 45
    const val MAX_EXIT_LUMA = 200

    private const val SAMPLE_STALE_MS = 15_000L
    private const val LUMA_STALE_MS = 10_000L
    private const val LUMA_SAMPLE_INTERVAL_MS = 1_000L
    private const val DECISION_SETTLE_MS = 5_000L
    private const val ENTER_DWELL_MS = 15_000L
    private const val EXIT_DWELL_MS = 60_000L
    private const val WHITE_EXIT_DWELL_MS = 10_000L
    private const val ENTER_EXPOSURE_FRACTION = 0.90
    private const val EXIT_ISO_FRACTION = 0.35
    private const val EXIT_EXPOSURE_NS = 40_000_000L
    private const val LUMA_ENTER_MAX = 40f
    private const val LUMA_WHITE_EXIT_MIN = 240f
    private const val LUMA_GRID_X = 64
    private const val LUMA_GRID_Y = 36

    private val lock = Any()
    private var iso: Int? = null
    private var isoMax: Int? = null
    private var exposureNs: Long? = null
    private var frameDurationNs: Long? = null
    private var luma: Float? = null
    private var lumaAtMs = 0L
    private var sampleAtMs = 0L
    private var lastLumaSampleAtMs = 0L
    private var source = Source.NONE
    private var holdUntilMs = 0L
    private var latched = false
    private var manualLowLight = false

    /** Last settled decision. Starts as day so entering a dark scene waits for the entry dwell. */
    private var decidedNight = false
    private var pendingNight = false
    private var pendingSinceMs = 0L

    fun reportAe(
        iso: Int?,
        isoMax: Int?,
        exposureNs: Long?,
        frameDurationNs: Long?,
        nowMs: Long = System.currentTimeMillis(),
        source: Source = Source.VIDEO,
    ) {
        synchronized(lock) {
            this.iso = iso?.takeIf { it > 0 }
            this.isoMax = isoMax?.takeIf { it > 0 }
            this.exposureNs = exposureNs?.takeIf { it > 0 }
            this.frameDurationNs = frameDurationNs?.takeIf { it > 0 }
            this.source = source
            sampleAtMs = nowMs
        }
    }

    fun reportLuma(
        luma: Float?,
        nowMs: Long = System.currentTimeMillis(),
        clearAe: Boolean = false,
        source: Source = Source.VIDEO,
    ) {
        synchronized(lock) {
            if (luma != null && luma.isFinite() && luma >= 0f) {
                this.luma = luma
                lumaAtMs = nowMs
            }
            if (clearAe) {
                iso = null
                isoMax = null
                exposureNs = null
                frameDurationNs = null
            }
            this.source = source
            sampleAtMs = nowMs
        }
    }

    /** Sparse luma from a Camera1 NV21 preview frame. Throttled to once a second. */
    fun reportNv21Luma(data: ByteArray, width: Int, height: Int, nowMs: Long = System.currentTimeMillis()) {
        if (width <= 0 || height <= 0 || data.size < width * height) return
        synchronized(lock) {
            if (nowMs - lastLumaSampleAtMs < LUMA_SAMPLE_INTERVAL_MS) return
            lastLumaSampleAtMs = nowMs
        }
        var sum = 0L
        var count = 0
        val stepX = max(1, width / LUMA_GRID_X)
        val stepY = max(1, height / LUMA_GRID_Y)
        var y = 0
        while (y < height) {
            val row = y * width
            var x = 0
            while (x < width) {
                sum += data[row + x].toInt() and 0xFF
                count++
                x += stepX
            }
            y += stepY
        }
        if (count > 0) reportLuma(sum.toFloat() / count, nowMs, clearAe = true)
    }

    /** Sparse luma from a CameraX YUV analysis frame. Throttled to once a second. */
    fun reportYuvLuma(
        image: ImageProxy,
        nowMs: Long = System.currentTimeMillis(),
        source: Source = Source.VIDEO,
    ) {
        synchronized(lock) {
            if (nowMs - lastLumaSampleAtMs < LUMA_SAMPLE_INTERVAL_MS) return
            lastLumaSampleAtMs = nowMs
        }
        try {
            val plane = image.planes[0]
            val crop = image.cropRect
            val average = averageLuma(
                plane.buffer,
                plane.rowStride,
                plane.pixelStride,
                crop.left,
                crop.top,
                crop.width(),
                crop.height(),
            )
            if (average != null) reportLuma(average, nowMs, source = source)
        } catch (_: Exception) {
            // A closing ImageProxy can invalidate its buffer; the next frame will supply a sample.
        }
    }

    /** Sparse luma from a raw YUV_420_888 Y plane, such as a Camera2 night-session preview. */
    fun reportYuvLuma(
        buffer: ByteBuffer,
        rowStride: Int,
        pixelStride: Int,
        width: Int,
        height: Int,
        nowMs: Long = System.currentTimeMillis(),
        source: Source = Source.VIDEO,
    ) {
        synchronized(lock) {
            if (nowMs - lastLumaSampleAtMs < LUMA_SAMPLE_INTERVAL_MS) return
            lastLumaSampleAtMs = nowMs
        }
        val average = try {
            averageLuma(buffer, rowStride, pixelStride, 0, 0, width, height)
        } catch (_: Exception) {
            null
        }
        if (average != null) reportLuma(average, nowMs, source = source)
    }

    private fun averageLuma(
        buffer: ByteBuffer,
        rowStride: Int,
        pixelStride: Int,
        left: Int,
        top: Int,
        width: Int,
        height: Int,
    ): Float? {
        if (width <= 0 || height <= 0) return null
        val stepX = max(1, width / LUMA_GRID_X)
        val stepY = max(1, height / LUMA_GRID_Y)
        var sum = 0L
        var count = 0
        var y = 0
        while (y < height) {
            val row = (top + y) * rowStride + left * pixelStride
            var x = 0
            while (x < width) {
                val index = row + x * pixelStride
                if (index < buffer.limit()) {
                    sum += buffer.get(index).toInt() and 0xFF
                    count++
                }
                x += stepX
            }
            y += stepY
        }
        return if (count > 0) sum.toFloat() / count else null
    }

    fun sample(): Sample? = synchronized(lock) {
        if (sampleAtMs == 0L) return null
        Sample(iso, isoMax, exposureNs, frameDurationNs, luma, sampleAtMs)
    }

    /** Last settled decision for display. Does not advance the state machine. */
    fun currentDecision(): Boolean? = synchronized(lock) {
        if (sampleAtMs == 0L) null else decidedNight
    }

    /** Pipeline that supplied the last fresh sample, or "none" when it is stale. */
    fun currentSource(): String = synchronized(lock) {
        if (sampleAtMs == 0L || System.currentTimeMillis() - sampleAtMs > SAMPLE_STALE_MS) {
            Source.NONE.label
        } else {
            source.label
        }
    }

    /** Live video is exposed by [LowLightExposure] instead of auto-exposure. */
    fun reportManualLowLight(active: Boolean) = synchronized(lock) { manualLowLight = active }

    fun isManualLowLight(): Boolean = synchronized(lock) { manualLowLight }

    /** True while a night session without a day-referenced meter holds its last decision. */
    fun isLatched(): Boolean = synchronized(lock) { latched }

    /** Hold the current settled decision while a newly opened session settles its AE. */
    fun holdDecision(
        nowMs: Long = System.currentTimeMillis(),
        durationMs: Long = DECISION_SETTLE_MS,
    ) {
        synchronized(lock) {
            pendingNight = decidedNight
            pendingSinceMs = nowMs
            holdUntilMs = maxOf(holdUntilMs, nowMs + durationMs)
        }
    }

    /**
     * Keep the settled decision until the metering session ends. Used when a night session has no
     * day-referenced preview/analysis stream (CameraX night extensions), so the processed still
     * cannot flip the decision back to day.
     */
    fun latchDecision() {
        synchronized(lock) {
            latched = true
            holdUntilMs = 0L
            pendingNight = decidedNight
        }
    }

    fun unlatchDecision(nowMs: Long = System.currentTimeMillis()) {
        synchronized(lock) {
            latched = false
            holdUntilMs = 0L
            pendingNight = decidedNight
            pendingSinceMs = nowMs
        }
    }

    /** The settled decision, or null when the latest sample is too old to trust. */
    fun decide(
        thresholdPercent: Int,
        nowMs: Long = System.currentTimeMillis(),
        exitLuma: Int = DEFAULT_EXIT_LUMA,
    ): Boolean? = synchronized(lock) {
        if (latched) return decidedNight
        if (nowMs < holdUntilMs) return decidedNight
        if (sampleAtMs == 0L || nowMs - sampleAtMs > SAMPLE_STALE_MS) return null
        val threshold = thresholdPercent.coerceIn(MIN_THRESHOLD_PERCENT, MAX_THRESHOLD_PERCENT) / 100.0
        val dayExitLuma = exitLuma.coerceIn(MIN_EXIT_LUMA, MAX_EXIT_LUMA).toFloat()
        val isoValue = iso
        val isoMaxValue = isoMax
        val exposureValue = exposureNs
        val frameValue = frameDurationNs

        val aeUsable = isoValue != null && isoMaxValue != null && exposureValue != null &&
            frameValue != null && frameValue > 0
        // Night stills are deliberately excluded from this meter: their processed brightness says
        // nothing about the scene. Only the day-referenced video/preview luma is used here.
        val lumaValue = if (lumaAtMs > 0L && nowMs - lumaAtMs <= LUMA_STALE_MS) luma else null
        val lumaEnter = lumaValue != null && lumaValue <= LUMA_ENTER_MAX
        val lumaExit = lumaValue != null && lumaValue >= dayExitLuma
        val whiteFrame = lumaValue != null && lumaValue >= LUMA_WHITE_EXIT_MIN

        // A visibly dark frame must be able to override AE telemetry. Some HALs stay well below
        // the ISO/exposure ceilings even when the picture is almost black, and relying on AE alone
        // left Camera AE stuck in day mode on real devices.
        val enterDark: Boolean
        val exitDay: Boolean
        if (manualLowLight) {
            enterDark = true
            exitDay = false
        } else if (aeUsable) {
            val isoFraction = isoValue.toDouble() / isoMaxValue.toDouble()
            val exposureFraction = exposureValue.toDouble() / frameValue.toDouble()
            enterDark = (isoFraction >= threshold && exposureFraction >= ENTER_EXPOSURE_FRACTION) || lumaEnter
            // Leaving night mode requires the picture to be bright again, not just low AE values.
            exitDay = (isoFraction < EXIT_ISO_FRACTION || exposureValue < EXIT_EXPOSURE_NS) &&
                (lumaValue == null || lumaExit)
        } else {
            val value = lumaValue ?: return null
            enterDark = value <= LUMA_ENTER_MAX
            exitDay = value >= dayExitLuma
        }

        val target = if (decidedNight) !(exitDay || (whiteFrame && !manualLowLight)) else enterDark
        if (target == decidedNight) {
            pendingNight = decidedNight
            pendingSinceMs = nowMs
            return decidedNight
        }
        if (pendingNight != target) {
            pendingNight = target
            pendingSinceMs = nowMs
        }
        val dwell = when {
            target -> ENTER_DWELL_MS
            whiteFrame -> WHITE_EXIT_DWELL_MS
            else -> EXIT_DWELL_MS
        }
        if (nowMs - pendingSinceMs >= dwell) {
            decidedNight = target
            pendingSinceMs = nowMs
        }
        return decidedNight
    }

    fun reset() {
        synchronized(lock) {
            iso = null
            isoMax = null
            exposureNs = null
            frameDurationNs = null
            luma = null
            lumaAtMs = 0L
            sampleAtMs = 0L
            lastLumaSampleAtMs = 0L
            source = Source.NONE
            holdUntilMs = 0L
            latched = false
            manualLowLight = false
            decidedNight = false
            pendingNight = false
            pendingSinceMs = 0L
        }
    }
}
