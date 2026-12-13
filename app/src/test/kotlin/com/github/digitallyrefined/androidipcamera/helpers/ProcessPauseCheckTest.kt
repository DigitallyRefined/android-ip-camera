package com.github.digitallyrefined.androidipcamera.helpers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProcessPauseCheckTest {
    private val startReading = ClockReading(elapsedRealtimeMs = 1_000_000, uptimeMs = 400_000)

    /** The reading [elapsedGapMs] and [uptimeGapMs] after [startReading]. */
    private fun readingAfter(elapsedGapMs: Long, uptimeGapMs: Long) =
        ClockReading(startReading.elapsedRealtimeMs + elapsedGapMs, startReading.uptimeMs + uptimeGapMs)

    @Test
    fun `on-time tick reports nothing`() {
        assertNull(ProcessPauseCheck.reportablePause(startReading, readingAfter(5_010, 5_010)))
    }

    @Test
    fun `scheduling jitter below the threshold reports nothing`() {
        assertNull(ProcessPauseCheck.reportablePause(startReading, readingAfter(6_999, 6_999)))
    }

    @Test
    fun `awake gap reports a process pause`() {
        val pause = ProcessPauseCheck.reportablePause(startReading, readingAfter(35_000, 35_000))!!
        assertEquals(35_000, pause.gapMs)
        assertEquals(30_000, pause.awakeStallMs)
        assertEquals(0, pause.deepSleepMs)
        assertTrue(pause.isAwakeStall)
    }

    @Test
    fun `deep sleep is reported as sleep, not as a pause`() {
        val pause = ProcessPauseCheck.reportablePause(startReading, readingAfter(305_000, 5_000))!!
        assertEquals(300_000, pause.deepSleepMs)
        assertEquals(0, pause.awakeStallMs)
        assertFalse(pause.isAwakeStall)
    }

    @Test
    fun `short deep sleep reports nothing`() {
        assertNull(ProcessPauseCheck.reportablePause(startReading, readingAfter(64_000, 5_000)))
    }

    @Test
    fun `pause and sleep in one gap are both reported`() {
        val pause = ProcessPauseCheck.reportablePause(startReading, readingAfter(100_000, 40_000))!!
        assertEquals(60_000, pause.deepSleepMs)
        assertEquals(35_000, pause.awakeStallMs)
        assertTrue(pause.isAwakeStall)
    }

    @Test
    fun `clocks that go backwards report nothing`() {
        assertNull(ProcessPauseCheck.reportablePause(startReading, readingAfter(-1, 5_000)))
        assertNull(ProcessPauseCheck.reportablePause(startReading, readingAfter(90_000, -1)))
    }

    @Test
    fun `stall line states the stall length, the last run time and any sleep`() {
        assertEquals(
            "Process did not run for 2 min 40 s while the device was awake (frozen or starved by the system); " +
                "last ran at 14:02:01; the device also slept 32.0 s",
            ProcessPauseCheck.logLine(ProcessPause(gapMs = 197_000, deepSleepMs = 32_000, awakeStallMs = 160_000), "14:02:01")
        )
        // Sleep below a second is left out of a stall line.
        assertEquals(
            "Process did not run for 30.0 s while the device was awake (frozen or starved by the system); " +
                "last ran at 14:02:01",
            ProcessPauseCheck.logLine(ProcessPause(gapMs = 35_500, deepSleepMs = 500, awakeStallMs = 30_000), "14:02:01")
        )
    }

    @Test
    fun `sleep line states the sleep length and the last run time`() {
        assertEquals(
            "Device was in deep sleep for 5 min 00 s; last ran at 14:02:01",
            ProcessPauseCheck.logLine(ProcessPause(gapMs = 305_000, deepSleepMs = 300_000, awakeStallMs = 0), "14:02:01")
        )
    }

    @Test
    fun `durations read as milliseconds, seconds, minutes and hours`() {
        assertEquals("850 ms", ProcessPauseCheck.durationText(850))
        assertEquals("4.2 s", ProcessPauseCheck.durationText(4_200))
        assertEquals("3 min 12 s", ProcessPauseCheck.durationText(192_000))
        assertEquals("4 min 05 s", ProcessPauseCheck.durationText(245_000))
        assertEquals("1 h 05 min", ProcessPauseCheck.durationText(3_900_000))
    }
}
