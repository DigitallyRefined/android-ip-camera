package com.github.digitallyrefined.androidipcamera.helpers

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.util.Log

/**
 * Exposure compensation of one camera, as advertised by
 * [CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE] and CONTROL_AE_COMPENSATION_STEP.
 *
 * Camera2 takes the shift as an integer number of steps; the EV change is `index * stepEv`, so a
 * pivot of ±10 steps means ±3.3 EV on a device that steps by 1/3 EV. A camera that reports the
 * range 0..0 (or no step at all) has no compensation: `setExposureCompensationIndex()` is then a
 * silent no-op, which is why the range is checked before a shift is offered or stored.
 */
data class ExposureCompensation(val minIndex: Int, val maxIndex: Int, val stepEv: Float) {
    val range: IntRange get() = minIndex..maxIndex

    /** The nearest index this camera actually accepts. */
    fun clamp(index: Int): Int = index.coerceIn(minIndex, maxIndex)

    /** The EV shift [index] stands for, e.g. 6 steps of 1/3 EV = +2.0 EV. */
    fun ev(index: Int): Float = clamp(index) * stepEv

    companion object {
        private const val TAG = "ExposureCompensation"

        /**
         * Builds from the plain numbers behind CONTROL_AE_COMPENSATION_RANGE and _STEP so the
         * conversion stays testable off-device. Null when the camera has no usable compensation.
         */
        fun of(minIndex: Int, maxIndex: Int, stepNumerator: Int, stepDenominator: Int): ExposureCompensation? {
            if (stepNumerator <= 0 || stepDenominator <= 0) return null
            if (maxIndex < minIndex) return null
            // 0..0 is how a camera says "exposure compensation is not supported".
            if (minIndex == 0 && maxIndex == 0) return null
            return ExposureCompensation(minIndex, maxIndex, stepNumerator.toFloat() / stepDenominator)
        }

        /** Compensation of the selected camera, or null when it has none / cannot be read. */
        fun forCamera(context: Context, cameraId: String?): ExposureCompensation? = try {
            forCamera(context.getSystemService(Context.CAMERA_SERVICE) as CameraManager, cameraId)
        } catch (e: Exception) {
            Log.w(TAG, "range: ${e.message}")
            null
        }

        fun forCamera(cm: CameraManager, cameraId: String?): ExposureCompensation? = try {
            val ch = NightMode.characteristics(cm, cameraId)
            val range = ch?.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
            val step = ch?.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)
            if (range == null || step == null) {
                null
            } else {
                of(range.lower, range.upper, step.numerator, step.denominator)
            }
        } catch (e: Exception) {
            Log.w(TAG, "range: ${e.message}")
            null
        }
    }
}
