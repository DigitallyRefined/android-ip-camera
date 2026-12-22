package com.github.digitallyrefined.androidipcamera.helpers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScheduledStreamingPolicyTest {

    @Test
    fun `window wraps midnight`() {
        assertTrue(ScheduledStreamingPolicy.isActive(22 * 60, 6 * 60, 127, 23 * 60, 0))
        assertTrue(ScheduledStreamingPolicy.isActive(22 * 60, 6 * 60, 127, 2 * 60, 1))
        assertFalse(ScheduledStreamingPolicy.isActive(22 * 60, 6 * 60, 127, 12 * 60, 1))
    }

    @Test
    fun `day mask disarms the window`() {
        assertFalse(ScheduledStreamingPolicy.isActive(8 * 60, 18 * 60, 126, 9 * 60, 0))
        assertTrue(ScheduledStreamingPolicy.isActive(8 * 60, 18 * 60, 126, 9 * 60, 1))
    }

    @Test
    fun `daytime window includes start and excludes end`() {
        assertTrue(ScheduledStreamingPolicy.isActive(8 * 60, 18 * 60, 127, 8 * 60, 2))
        assertTrue(ScheduledStreamingPolicy.isActive(8 * 60, 18 * 60, 127, 17 * 60 + 59, 2))
        assertFalse(ScheduledStreamingPolicy.isActive(8 * 60, 18 * 60, 127, 18 * 60, 2))
        assertFalse(ScheduledStreamingPolicy.isActive(8 * 60, 18 * 60, 127, 7 * 60 + 59, 2))
    }

    @Test
    fun `equal start and end streams all day`() {
        assertTrue(ScheduledStreamingPolicy.isActive(0, 0, 127, 0, 0))
        assertTrue(ScheduledStreamingPolicy.isActive(0, 0, 127, 12 * 60, 3))
    }

    @Test
    fun `defaults are a daytime window every day and off`() {
        assertEquals("08:00", ScheduledStreamingPolicy.DEFAULT_START)
        assertEquals("18:00", ScheduledStreamingPolicy.DEFAULT_END)
        assertEquals(127, ScheduledStreamingPolicy.DEFAULT_DAYS)
    }
}
