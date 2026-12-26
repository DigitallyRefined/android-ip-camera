package com.github.digitallyrefined.androidipcamera.helpers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class CameraLightMeterTest {
    @Before
    fun reset() {
        CameraLightMeter.reset()
    }

    private fun dark(at: Long) {
        CameraLightMeter.reportAe(
            iso = 6300,
            isoMax = 6400,
            exposureNs = 1_000_000_000,
            frameDurationNs = 1_000_000_000,
            nowMs = at,
        )
    }

    @Test
    fun `camera ae defaults to the expected iso threshold`() {
        assertEquals(90, CameraLightMeter.DEFAULT_THRESHOLD_PERCENT)
    }

    private fun bright(at: Long) {
        CameraLightMeter.reportAe(
            iso = 1000,
            isoMax = 6400,
            exposureNs = 10_000_000,
            frameDurationNs = 33_333_333,
            nowMs = at,
        )
    }

    @Test
    fun `camera ae enters night after the darkness dwell`() {
        val start = 1_000_000L
        dark(start)
        assertFalse(CameraLightMeter.decide(95, start) == true)
        dark(start + 14_999)
        assertFalse(CameraLightMeter.decide(95, start + 14_999) == true)
        dark(start + 15_000)
        assertTrue(CameraLightMeter.decide(95, start + 15_000) == true)
    }

    @Test
    fun `camera ae exits day after the brightness dwell`() {
        val night = 2_000_000L
        dark(night)
        CameraLightMeter.decide(95, night)
        dark(night + 15_000)
        assertTrue(CameraLightMeter.decide(95, night + 15_000) == true)

        val brightStart = night + 20_000
        bright(brightStart)
        assertTrue(CameraLightMeter.decide(95, brightStart) == true)
        bright(brightStart + 59_999)
        assertTrue(CameraLightMeter.decide(95, brightStart + 59_999) == true)
        bright(brightStart + 60_000)
        assertFalse(CameraLightMeter.decide(95, brightStart + 60_000) == true)
    }

    @Test
    fun `luma fallback uses its own hysteresis`() {
        val start = 3_000_000L
        CameraLightMeter.reportLuma(20f, start, clearAe = true)
        assertFalse(CameraLightMeter.decide(95, start) == true)
        CameraLightMeter.reportLuma(20f, start + 15_000)
        assertTrue(CameraLightMeter.decide(95, start + 15_000) == true)

        val bright = start + 30_000
        CameraLightMeter.reportLuma(90f, bright)
        assertTrue(CameraLightMeter.decide(95, bright) == true)
        CameraLightMeter.reportLuma(90f, bright + 60_000)
        assertFalse(CameraLightMeter.decide(95, bright + 60_000) == true)
    }

    @Test
    fun `luma-only exit fires on a dimly lit legacy sensor`() {
        val start = 8_000_000L
        CameraLightMeter.reportLuma(20f, start, clearAe = true)
        CameraLightMeter.decide(90, start)
        CameraLightMeter.reportLuma(20f, start + 15_000)
        assertTrue(CameraLightMeter.decide(90, start + 15_000) == true)

        // 55 is below the exit threshold and must not flap night mode off.
        CameraLightMeter.reportLuma(55f, start + 30_000)
        CameraLightMeter.reportLuma(55f, start + 90_000)
        assertTrue(CameraLightMeter.decide(90, start + 90_000) == true)

        // A genuinely lit frame (legacy sensors often top out around 65) exits after the dwell.
        CameraLightMeter.reportLuma(65f, start + 100_000)
        assertTrue(CameraLightMeter.decide(90, start + 100_000) == true)
        CameraLightMeter.reportLuma(65f, start + 159_999)
        assertTrue(CameraLightMeter.decide(90, start + 159_999) == true)
        CameraLightMeter.reportLuma(65f, start + 160_000)
        assertFalse(CameraLightMeter.decide(90, start + 160_000) == true)
    }

    @Test
    fun `stale luma cannot keep night mode latched on`() {
        val start = 9_000_000L
        CameraLightMeter.reportLuma(20f, start, clearAe = true)
        CameraLightMeter.decide(90, start)
        CameraLightMeter.reportLuma(20f, start + 15_000)
        assertTrue(CameraLightMeter.decide(90, start + 15_000) == true)

        // No new stills arrive (capture timers out); the last luma must not be reused forever.
        assertNull(CameraLightMeter.decide(90, start + 26_000))
    }

    @Test
    fun `dark frame luma enters night even when ae is not at its ceiling`() {
        val start = 5_000_000L
        CameraLightMeter.reportAe(200, 6400, 30_000_000, 33_000_000, start)
        CameraLightMeter.reportLuma(20f, start)
        assertFalse(CameraLightMeter.decide(90, start) == true)

        CameraLightMeter.reportAe(200, 6400, 30_000_000, 33_000_000, start + 15_000)
        CameraLightMeter.reportLuma(20f, start + 15_000)
        assertTrue(CameraLightMeter.decide(90, start + 15_000) == true)
    }

    @Test
    fun `dark luma keeps night mode on even when ae values are low`() {
        val start = 6_000_000L
        dark(start)
        CameraLightMeter.decide(90, start)
        dark(start + 15_000)
        assertTrue(CameraLightMeter.decide(90, start + 15_000) == true)

        val after = start + 20_000
        CameraLightMeter.reportAe(200, 6400, 30_000_000, 33_000_000, after)
        CameraLightMeter.reportLuma(20f, after)
        assertTrue(CameraLightMeter.decide(90, after) == true)
        CameraLightMeter.reportAe(200, 6400, 30_000_000, 33_000_000, after + 60_000)
        CameraLightMeter.reportLuma(20f, after + 60_000)
        assertTrue(CameraLightMeter.decide(90, after + 60_000) == true)
    }

    @Test
    fun `almost white frame exits night mode even when ae still looks dark`() {
        val start = 7_000_000L
        dark(start)
        CameraLightMeter.decide(90, start)
        dark(start + 15_000)
        assertTrue(CameraLightMeter.decide(90, start + 15_000) == true)

        val whiteStart = start + 20_000
        fun whiteFrame(at: Long) {
            CameraLightMeter.reportAe(6300, 6400, 1_000_000_000, 1_000_000_000, at)
            CameraLightMeter.reportLuma(255f, at)
        }
        whiteFrame(whiteStart)
        assertTrue(CameraLightMeter.decide(90, whiteStart) == true)
        whiteFrame(whiteStart + 9_999)
        assertTrue(CameraLightMeter.decide(90, whiteStart + 9_999) == true)
        whiteFrame(whiteStart + 10_000)
        assertFalse(CameraLightMeter.decide(90, whiteStart + 10_000) == true)
    }

    @Test
    fun `session settle holds the settled night decision`() {
        val start = 10_000_000L
        dark(start)
        CameraLightMeter.decide(90, start)
        dark(start + 15_000)
        assertTrue(CameraLightMeter.decide(90, start + 15_000) == true)

        CameraLightMeter.holdDecision(start + 15_000, durationMs = 5_000)
        // Bright AE arrives while the new preview/analysis session settles. It must not exit.
        CameraLightMeter.reportAe(1_000, 6400, 10_000_000, 33_333_333, start + 16_000)
        assertTrue(CameraLightMeter.decide(90, start + 16_000) == true)
        assertTrue(CameraLightMeter.decide(90, start + 19_999) == true)

        // After the hold the normal 60 s exit dwell applies.
        assertTrue(CameraLightMeter.decide(90, start + 20_000) == true)
        CameraLightMeter.reportAe(1_000, 6400, 10_000_000, 33_333_333, start + 79_000)
        assertTrue(CameraLightMeter.decide(90, start + 79_000) == true)
        CameraLightMeter.reportAe(1_000, 6400, 10_000_000, 33_333_333, start + 80_000)
        assertFalse(CameraLightMeter.decide(90, start + 80_000) == true)
    }

    @Test
    fun `latched decision ignores bright night stills until the session ends`() {
        val start = 11_000_000L
        dark(start)
        CameraLightMeter.decide(90, start)
        dark(start + 15_000)
        assertTrue(CameraLightMeter.decide(90, start + 15_000) == true)

        CameraLightMeter.latchDecision()
        CameraLightMeter.reportLuma(255f, start + 16_000, clearAe = true)
        assertTrue(CameraLightMeter.decide(90, start + 16_000) == true)
        assertTrue(CameraLightMeter.decide(90, start + 200_000) == true)

        CameraLightMeter.unlatchDecision(start + 200_000)
        CameraLightMeter.reportLuma(90f, start + 200_000, clearAe = true)
        assertTrue(CameraLightMeter.decide(90, start + 200_000) == true)
        CameraLightMeter.reportLuma(90f, start + 260_000, clearAe = true)
        assertFalse(CameraLightMeter.decide(90, start + 260_000) == true)
    }

    @Test
    fun `stale telemetry produces no decision`() {
        val start = 4_000_000L
        dark(start)
        assertNull(CameraLightMeter.decide(95, start + 16_000))
    }

    @Test
    fun `lowering the day exit luma lets a dim indoor scene leave night mode`() {
        val start = 12_000_000L
        dark(start)
        assertFalse(CameraLightMeter.decide(90, start) == true)
        dark(start + 15_000)
        assertTrue(CameraLightMeter.decide(90, start + 15_000) == true)

        // Indoor lighting: AE looks bright but the frame luma only reaches ~51.5.
        fun dim(at: Long) {
            CameraLightMeter.reportAe(1_000, 6_400, 10_000_000, 33_333_333, at)
            CameraLightMeter.reportLuma(51.5f, at)
        }

        var at = start + 20_000
        while (at <= start + 200_000) {
            dim(at)
            assertTrue(
                "default exit should hold night at ${at - start}ms",
                CameraLightMeter.decide(90, at) == true,
            )
            at += 20_000
        }

        // Lowering the exit luma to 50 starts the normal 60 s day-exit dwell.
        val lowered = start + 200_000
        dim(lowered)
        assertTrue(CameraLightMeter.decide(90, lowered, exitLuma = 50) == true)
        dim(lowered + 59_999)
        assertTrue(CameraLightMeter.decide(90, lowered + 59_999, exitLuma = 50) == true)
        dim(lowered + 60_000)
        assertFalse(CameraLightMeter.decide(90, lowered + 60_000, exitLuma = 50) == true)
    }

    @Test
    fun `manual low-light exposure counts as dark however bright the video is`() {
        val start = 9_000_000L
        CameraLightMeter.reportManualLowLight(true)
        for (second in 0..120L) {
            val now = start + second * 1_000
            // The longer exposure needs little gain and lifts the video above the day-exit luma.
            CameraLightMeter.reportAe(iso = 400, isoMax = 1600, exposureNs = 250_000_000, frameDurationNs = 250_000_000, nowMs = now)
            CameraLightMeter.reportLuma(250f, now)
            assertEquals(second >= 15, CameraLightMeter.decide(90, now))
        }
        assertTrue(CameraLightMeter.isManualLowLight())
        CameraLightMeter.reset()
        assertFalse(CameraLightMeter.isManualLowLight())
    }
}
