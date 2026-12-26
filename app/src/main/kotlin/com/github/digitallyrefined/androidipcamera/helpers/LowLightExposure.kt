package com.github.digitallyrefined.androidipcamera.helpers

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import kotlin.math.roundToInt

/**
 * Longer exposures for **live video** in the dark, for cameras whose auto-exposure stops early.
 *
 * Lowering the floor of the AE target range ([CaptureFps]) only *allows* the driver to slow down.
 * Some HALs never use it: a camera advertising `[5,30]` can keep its video AE table at 1/10 s, so
 * the picture stays dark although both the sensor and the requested range would take longer.
 *
 * When auto-exposure is at its ceiling and the frame is still dark, this controller takes over
 * with auto-exposure off and the user's exposure time. It then trims the gain to hold a usable
 * brightness and gives control back as soon as auto-exposure could manage alone. Unlike
 * night-sight mode the camera keeps streaming video, at one frame per exposure.
 *
 * The class holds no Android camera objects, so its decisions are testable off-device.
 */
class LowLightExposure(private val targetMs: Int, private val capability: Capability) {
    /** What the sensor accepts with auto-exposure off. [maxBoost] is in percent; 100 = no boost. */
    data class Capability(
        val maxExposureMs: Int,
        val minIso: Int,
        val maxIso: Int,
        val maxBoost: Int = NO_BOOST,
        val minExposureMs: Int = 1,
    )

    /** One set of manual sensor values. Total gain is `iso * boost / 100`. */
    data class Manual(val exposureNs: Long, val iso: Int, val boost: Int)

    /** Values from one capture result, plus the average luma (0..255) of the analysed frame. */
    data class Sample(
        val iso: Int?,
        val boost: Int?,
        val exposureNs: Long?,
        val frameDurationNs: Long?,
        val luma: Float?,
        /** False while auto-exposure is off in the capture result. */
        val autoExposure: Boolean,
        val nowMs: Long,
    )

    sealed interface Action {
        data object None : Action
        data class Apply(val manual: Manual) : Action
        data object Release : Action
    }

    /** Manual values in use, or null while auto-exposure is in control. */
    @Volatile
    var manual: Manual? = null
        private set

    private val exposureNs = effectiveMs(targetMs, capability) * NS_PER_MS
    private var autoCeiling = 0.0
    private var darkSinceMs: Long? = null
    private var changedAtMs: Long? = null
    private var releasedAtMs: Long? = null

    fun onSample(sample: Sample): Action {
        val current = manual ?: return enterIfTooDark(sample)
        // A rebind or a focus command clears the request options, which silently restores AE.
        val settled = changedAtMs?.let { sample.nowMs - it >= SETTLE_MS } ?: true
        if (!settled) return Action.None
        if (sample.autoExposure) return apply(current, sample.nowMs)
        val luma = sample.luma ?: return Action.None
        if (luma >= BLOWN_OUT_LUMA) return release(sample.nowMs)

        val gain = current.iso.toDouble() * current.boost / NO_BOOST
        val step = (TARGET_LUMA / luma.coerceAtLeast(1f)).toDouble()
        if (step in IN_BAND) return Action.None
        val wanted = gain * step.coerceIn(MIN_STEP, MAX_STEP)
        // Auto-exposure has headroom again, so it can expose this scene without the longer frames.
        if (wanted * current.exposureNs <= autoCeiling * RELEASE_FRACTION) return release(sample.nowMs)
        val next = manualFor(wanted)
        return if (next == current) Action.None else apply(next, sample.nowMs)
    }

    /** Hand control back at once, for example while a torch lights the scene. */
    fun release(nowMs: Long): Action {
        darkSinceMs = null
        if (manual == null) return Action.None
        manual = null
        changedAtMs = nowMs
        releasedAtMs = nowMs
        return Action.Release
    }

    private fun enterIfTooDark(sample: Sample): Action {
        val exposure = sample.exposureNs
        val frame = sample.frameDurationNs
        val iso = sample.iso
        val luma = sample.luma
        val coolingDown = releasedAtMs?.let { sample.nowMs - it < REENTRY_MS } ?: false
        val atCeiling = exposure != null && frame != null && iso != null &&
            exposure >= frame * CEILING_FRACTION && iso >= capability.maxIso * CEILING_FRACTION
        // Below this gain in exposure time the lower frame rate is not worth it.
        val worthIt = exposure != null && exposureNs >= exposure * MIN_EXPOSURE_GAIN
        if (coolingDown || !sample.autoExposure || !atCeiling || !worthIt || luma == null || luma > DARK_LUMA) {
            darkSinceMs = null
            return Action.None
        }
        val since = darkSinceMs ?: sample.nowMs.also { darkSinceMs = it }
        if (sample.nowMs - since < ENTER_DWELL_MS) return Action.None
        darkSinceMs = null
        val gain = iso.toDouble() * (sample.boost ?: NO_BOOST) / NO_BOOST
        autoCeiling = gain * exposure
        // Start at the gain that should land on the target, so a barely dark scene is not blown out
        // by the longer exposure and handed straight back.
        val brighter = luma.coerceAtLeast(1f) * (exposureNs.toDouble() / exposure)
        return apply(manualFor(gain * (TARGET_LUMA / brighter).coerceAtMost(1.0)), sample.nowMs)
    }

    /**
     * Sensor gain first, then the post-raw boost. Drivers may report an AE sensitivity above the
     * sensor's own range (the digital part included), which is not a valid manual request.
     */
    private fun manualFor(gain: Double): Manual {
        val iso = gain.roundToInt().coerceIn(capability.minIso, capability.maxIso)
        val boost = (gain * NO_BOOST / iso).roundToInt().coerceIn(NO_BOOST, capability.maxBoost.coerceAtLeast(NO_BOOST))
        return Manual(exposureNs, iso, boost)
    }

    private fun apply(next: Manual, nowMs: Long): Action {
        manual = next
        changedAtMs = nowMs
        return Action.Apply(next)
    }

    companion object {
        const val PREF = "stream_low_light_exposure"
        const val OFF = 0
        /** Slowest live rate is 2 fps: anything slower is what night-sight stills are for. */
        const val MAX_LIVE_MS = 500
        const val MIN_LIVE_MS = 50
        const val NO_BOOST = 100
        /** How often a capture result is worth evaluating; luma is only refreshed once a second. */
        const val SAMPLE_INTERVAL_MS = 1_000L

        private const val NS_PER_MS = 1_000_000L
        private const val DARK_LUMA = 40f
        private const val TARGET_LUMA = 70f
        private const val BLOWN_OUT_LUMA = 200f
        private const val CEILING_FRACTION = 0.90
        private const val MIN_EXPOSURE_GAIN = 1.25
        private const val RELEASE_FRACTION = 0.60
        private const val ENTER_DWELL_MS = 3_000L
        private const val SETTLE_MS = 2_000L
        private const val REENTRY_MS = 10_000L
        private const val MIN_STEP = 0.5
        private const val MAX_STEP = 1.5
        private val IN_BAND = 0.80..1.25

        /** Parses a control or stored value; null when it is not a valid choice. */
        fun parse(value: String): Int? = when (val text = value.trim().lowercase()) {
            "off", "false" -> OFF
            else -> text.toIntOrNull()?.takeIf { it >= 0 }
                ?.let { if (it == OFF) OFF else it.coerceIn(MIN_LIVE_MS, MAX_LIVE_MS) }
        }

        /** Stored/requested exposure clamped to what [capability] actually accepts; 0 stays off. */
        fun effectiveMs(requestedMs: Int, capability: Capability): Int {
            if (requestedMs <= OFF) return OFF
            val low = capability.minExposureMs.coerceAtLeast(1)
            val high = capability.maxExposureMs.coerceAtLeast(low)
            return requestedMs.coerceIn(low, high)
        }

        /** Limits of [cameraId], or null when it cannot be driven with auto-exposure off. */
        fun capability(context: Context, cameraId: String?): Capability? = try {
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            NightMode.manualExposure(cm, cameraId)?.let { range ->
                val minExposureMs = range.minExposureMs.coerceAtLeast(1L)
                val maxExposureMs = range.maxExposureMs.coerceAtMost(MAX_LIVE_MS.toLong())
                if (maxExposureMs < minExposureMs || maxExposureMs < MIN_LIVE_MS) return@let null
                val boost = NightMode.characteristics(cm, cameraId)
                    ?.get(CameraCharacteristics.CONTROL_POST_RAW_SENSITIVITY_BOOST_RANGE)?.upper ?: NO_BOOST
                Capability(
                    maxExposureMs = maxExposureMs.toInt(),
                    minIso = range.minIso,
                    maxIso = range.maxIso,
                    maxBoost = boost,
                    minExposureMs = minExposureMs.toInt(),
                )
            }
        } catch (_: Exception) {
            null
        }
    }
}
