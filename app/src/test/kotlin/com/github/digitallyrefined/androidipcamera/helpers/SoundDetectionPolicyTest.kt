package com.github.digitallyrefined.androidipcamera.helpers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SoundDetectionPolicyTest {

    @Test
    fun `rms of silence is zero and full scale is about one hundred`() {
        assertEquals(0.0, SoundDetectionPolicy.rmsPercent(ByteArray(200), 200), 0.0001)
        val full = ByteArray(200) { index -> if (index % 2 == 0) 0xFF.toByte() else 0x7F.toByte() }
        assertEquals(100.0, SoundDetectionPolicy.rmsPercent(full, full.size), 1.0)
    }

    @Test
    fun `threshold and cooldown gate the event`() {
        val below = SoundDetectionPolicy.evaluate(20.0, 30.0, 100_000, 0, 60_000)
        assertFalse(below.fire)
        val fire = SoundDetectionPolicy.evaluate(40.0, 30.0, 100_000, 0, 60_000)
        assertTrue(fire.fire)
        val cooling = SoundDetectionPolicy.evaluate(40.0, 30.0, 101_000, 100_000, 60_000)
        assertFalse(cooling.fire)
        val after = SoundDetectionPolicy.evaluate(40.0, 30.0, 161_000, 100_000, 60_000)
        assertTrue(after.fire)
        val disabled = SoundDetectionPolicy.evaluate(100.0, 0.0, 100_000, 0, 60_000)
        assertFalse(disabled.fire)
    }

    @Test
    fun `adaptive floor raises the effective threshold`() {
        assertEquals(30.0, SoundDetectionPolicy.effectiveThreshold(30.0, null), 0.0001)
        assertEquals(38.0, SoundDetectionPolicy.effectiveThreshold(30.0, 30.0), 0.0001)
        assertEquals(45.0, SoundDetectionPolicy.effectiveThreshold(45.0, 30.0), 0.0001)
    }

    @Test
    fun `adaptive noise floor anchors then rises and falls`() {
        val floor = AdaptiveNoiseFloor()
        assertEquals(10.0, floor.update(10.0), 0.0001)
        val risen = floor.update(50.0)
        assertTrue(risen > 10.0 && risen < 50.0)
        val fallen = floor.update(0.0)
        assertTrue(fallen < risen)
    }

    @Test
    fun `resampler produces the requested number of floats`() {
        val input = ByteArray(44_100 * 2) // one second of PCM16 at 44.1 kHz
        val out = SoundClassificationEngine.toMonoFloat16k(input, 44_100)
        assertEquals(SoundClassificationEngine.WINDOW_SAMPLES, out.size)
    }
}
