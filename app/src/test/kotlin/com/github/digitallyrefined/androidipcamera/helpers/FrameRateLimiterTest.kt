package com.github.digitallyrefined.androidipcamera.helpers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FrameRateLimiterTest {
    @Test
    fun `paces a 30 fps source to 10 fps`() {
        val limiter = FrameRateLimiter(10)
        val emitted = (0 until 90).count { frame ->
            limiter.shouldEmit(frame * 1_000_000_000L / 30)
        }

        assertTrue(emitted in 30..31)
    }

    @Test
    fun `keeps accurate average with a 25 fps source`() {
        val limiter = FrameRateLimiter(10)
        val emitted = (0 until 250).count { frame ->
            limiter.shouldEmit(frame * 1_000_000_000L / 25)
        }

        assertTrue(emitted in 100..101)
    }

    @Test
    fun `resets when camera timestamps move backwards`() {
        val limiter = FrameRateLimiter(10)
        assertTrue(limiter.shouldEmit(1_000_000_000L))
        limiter.shouldEmit(1_050_000_000L)

        assertTrue(limiter.shouldEmit(10L))
    }

    @Test
    fun `clamps invalid target to one frame per second`() {
        val limiter = FrameRateLimiter(0)
        val emitted = (0..20).count { limiter.shouldEmit(it * 100_000_000L) }

        assertEquals(3, emitted)
    }

    @Test
    fun `changing the target rate re-paces the existing limiter`() {
        val limiter = FrameRateLimiter(10)
        val daytime = (0 until 30).count { frame ->
            limiter.shouldEmit(frame * 1_000_000_000L / 30)
        }
        assertTrue(daytime in 10..11)

        // The live night profile can allow the night FPS range without rebuilding the pipe.
        limiter.setTargetFps(30)
        val night = (0 until 30).count { frame ->
            limiter.shouldEmit(1_000_000_000L + frame * 1_000_000_000L / 30)
        }
        assertEquals(30, night)
    }

    @Test
    fun `30 fps cap keeps every frame from a slightly slower camera`() {
        val limiter = FrameRateLimiter(30)
        // Regression for #311: a 1600x1200 camera reports ~33.35 ms AE cadence. With integer-ms
        // pacing and callback-time resets, a 30 FPS cap dropped alternate frames (~22 FPS).
        val framePeriodNs = 33_350_000L
        val emitted = (0 until 180).count { frame ->
            limiter.shouldEmit(frame * framePeriodNs)
        }

        assertEquals(180, emitted)
    }

    @Test
    fun `30 fps cap holds the target for a slightly faster camera`() {
        val limiter = FrameRateLimiter(30)
        // 33 ms frame period is 30.30 FPS; the 30 FPS ceiling must emit ~30 FPS, not ~15.
        val emitted = (0 until 181).count { frame ->
            limiter.shouldEmit(frame * 33_000_000L)
        }

        assertTrue(emitted in 178..180)
    }

    @Test
    fun `target changes keep pacing at the camera cadence`() {
        val limiter = FrameRateLimiter(30)
        val framePeriodNs = 33_350_000L
        var emitted = 0
        var timestamp = 0L
        for (fps in listOf(30, 31, 35, 60, 30, 60, 30)) {
            limiter.setTargetFps(fps)
            repeat(30) {
                if (limiter.shouldEmit(timestamp)) emitted++
                timestamp += framePeriodNs
            }
        }

        // Every target is at least the ~29.98 FPS camera cadence, so no frame should be dropped.
        assertEquals(210, emitted)
    }

    @Test
    fun `a long timestamp gap re-anchors to the next deadline`() {
        val limiter = FrameRateLimiter(30)
        assertTrue(limiter.shouldEmit(0L))
        assertTrue(limiter.shouldEmit(10_000_000_000L))
        assertTrue(!limiter.shouldEmit(10_000_000_000L + 33_000_000L))
        assertTrue(limiter.shouldEmit(10_000_000_000L + 33_340_000L))
    }
}
