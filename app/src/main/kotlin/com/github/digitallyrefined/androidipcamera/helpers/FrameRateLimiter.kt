package com.github.digitallyrefined.androidipcamera.helpers

/** Timestamp-based frame pacing for camera surfaces that produce faster than the encoder target. */
internal class FrameRateLimiter(targetFps: Int) {
    @Volatile private var intervalNs = intervalFor(targetFps)
    @Volatile private var nextFrameNs = Long.MIN_VALUE
    @Volatile private var lastTimestampNs = Long.MIN_VALUE

    /** Change the pacing target without replacing the limiter (e.g. the live night profile). */
    fun setTargetFps(targetFps: Int) {
        val next = intervalFor(targetFps)
        if (next == intervalNs) return
        intervalNs = next
        reset()
    }

    private fun intervalFor(fps: Int): Long = 1_000_000_000L / fps.coerceIn(1, 60)

    fun shouldEmit(timestampNs: Long): Boolean {
        if (lastTimestampNs != Long.MIN_VALUE && timestampNs < lastTimestampNs) reset()
        lastTimestampNs = timestampNs

        if (nextFrameNs == Long.MIN_VALUE) {
            nextFrameNs = timestampNs + intervalNs
            return true
        }
        if (timestampNs < nextFrameNs) return false

        // Jump straight to the first deadline after this frame in O(1) even after a long pause.
        val missed = (timestampNs - nextFrameNs) / intervalNs + 1
        nextFrameNs += missed * intervalNs
        return true
    }

    fun reset() {
        nextFrameNs = Long.MIN_VALUE
        lastTimestampNs = Long.MIN_VALUE
    }
}
