package com.github.digitallyrefined.androidipcamera.helpers

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScheduledRecordingPolicyTest {

    @Test
    fun `window wraps midnight`() {
        assertTrue(ScheduledRecordingPolicy.isActive(22 * 60, 6 * 60, 127, 23 * 60, 0))
        assertTrue(ScheduledRecordingPolicy.isActive(22 * 60, 6 * 60, 127, 2 * 60, 1))
        assertFalse(ScheduledRecordingPolicy.isActive(22 * 60, 6 * 60, 127, 12 * 60, 1))
    }

    @Test
    fun `day mask disarms the window`() {
        assertFalse(ScheduledRecordingPolicy.isActive(22 * 60, 6 * 60, 126, 23 * 60, 0))
        assertTrue(ScheduledRecordingPolicy.isActive(22 * 60, 6 * 60, 126, 23 * 60, 1))
    }

    @Test
    fun `equal start and end records all day`() {
        assertTrue(ScheduledRecordingPolicy.isActive(0, 0, 127, 0, 0))
        assertTrue(ScheduledRecordingPolicy.isActive(0, 0, 127, 12 * 60, 3))
    }
}
