package com.github.digitallyrefined.androidipcamera.helpers

/**
 * A camera-supported zoom-ratio interval. Ratios below 1.0 represent a wider field of view
 * (ultra-wide lenses); CameraX and Camera2 reject zero and negative ratios.
 */
class ZoomRange private constructor(val min: Float, val max: Float) {
    /** Clamps [value] into [min]..[max], mapping non-finite input to the nearest usable bound. */
    fun clamp(value: Float): Float = when {
        value.isNaN() -> min
        value <= min -> min
        value >= max -> max
        else -> value
    }

    companion object {
        /**
         * Creates a usable range only when both camera-reported bounds are finite, positive and
         * ordered. Returns null for unusable metadata (e.g. a camera that reports no zoom ratios)
         * so callers can fall back to applying the requested ratio unchanged.
         */
        fun from(min: Float, max: Float): ZoomRange? =
            if (min.isFinite() && max.isFinite() && min > 0f && max >= min) ZoomRange(min, max) else null
    }
}
