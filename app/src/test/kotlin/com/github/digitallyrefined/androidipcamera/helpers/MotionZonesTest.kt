package com.github.digitallyrefined.androidipcamera.helpers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MotionZonesTest {

    @Test
    fun `zone normalization clamps and keeps the rectangle inside`() {
        val z = MotionZone.normalized(MotionZone(x = -1f, y = 2f, width = 9f, height = -1f))
        assertEquals(0f, z.x, 0.0001f)
        assertEquals(1f - MotionZone.SIZE_MIN, z.y, 0.0001f)
        assertEquals(1f, z.width, 0.0001f)
        assertEquals(MotionZone.SIZE_MIN, z.height, 0.0001f)
    }

    @Test
    fun `zone json round trips and caps the list`() {
        val zones = (0 until 12).map { MotionZone(id = "m$it", label = "zone $it", x = 0.1f, y = 0.2f) }
        val decoded = MotionZoneSettings.parseZones(MotionZoneSettings.toJson(zones))
        assertEquals(MotionZone.MAX_ZONES, decoded.size)
        assertEquals("m0", decoded[0].id)
    }

    @Test
    fun `arm schedule wraps midnight and honours the day mask`() {
        // Monday 23:30, armed 22:00-06:00.
        assertTrue(MotionArmingPolicy.isArmed(true, true, 22 * 60, 6 * 60, 23 * 60 + 30, 127, 0))
        // Tuesday 02:00 is still inside the wrapped window.
        assertTrue(MotionArmingPolicy.isArmed(true, true, 22 * 60, 6 * 60, 2 * 60, 127, 1))
        // Tuesday 12:00 is outside.
        assertFalse(MotionArmingPolicy.isArmed(true, true, 22 * 60, 6 * 60, 12 * 60, 127, 1))
        // Monday is disarmed.
        assertFalse(MotionArmingPolicy.isArmed(true, true, 22 * 60, 6 * 60, 23 * 60, 126, 0))
        // No schedule always arms an enabled detector.
        assertTrue(MotionArmingPolicy.isArmed(true, false, 0, 0, 5, 0, 3))
        // Detection disabled is never armed.
        assertFalse(MotionArmingPolicy.isArmed(false, false, 0, 0, 5, 127, 3))
    }

    @Test
    fun `consecutive motion is one session until the quiet time lapses`() {
        val tracker = MotionSessionTracker()
        assertTrue(tracker.onMotion(1_000))
        assertFalse(tracker.onMotion(2_000))
        assertFalse(tracker.tick(3_000, 60_000))
        assertTrue(tracker.active)
        assertTrue(tracker.tick(62_000, 60_000))
        assertFalse(tracker.active)
        assertTrue(tracker.onMotion(63_000))
    }

    @Test
    fun `mapper is identity without rotation mirror or crop`() {
        val rect = MotionZoneMapper.toSensorRect(
            MotionZone(x = 0.1f, y = 0.2f, width = 0.3f, height = 0.4f),
            0, false, null,
        )
        assertEquals(0.1f, rect.left, 0.0001f)
        assertEquals(0.2f, rect.top, 0.0001f)
        assertEquals(0.4f, rect.right, 0.0001f)
        assertEquals(0.6f, rect.bottom, 0.0001f)
    }

    @Test
    fun `mapper inverts a quarter turn`() {
        // Display top-left quarter under a 90 degree clockwise rotation is sensor bottom-left.
        val rect = MotionZoneMapper.toSensorRect(
            MotionZone(x = 0f, y = 0f, width = 0.5f, height = 0.5f),
            90, false, null,
        )
        assertEquals(0f, rect.left, 0.0001f)
        assertEquals(0.5f, rect.top, 0.0001f)
        assertEquals(0.5f, rect.right, 0.0001f)
        assertEquals(1f, rect.bottom, 0.0001f)
    }

    @Test
    fun `mapper mirrors horizontally`() {
        val rect = MotionZoneMapper.toSensorRect(
            MotionZone(x = 0f, y = 0f, width = 0.25f, height = 1f),
            0, true, null,
        )
        assertEquals(0.75f, rect.left, 0.0001f)
        assertEquals(1f, rect.right, 0.0001f)
    }

    @Test
    fun `cell mask selects only cells inside the zones`() {
        val mask = MotionZoneMapper.cellMask(
            listOf(MotionZoneMapper.NormRect(0f, 0f, 0.5f, 0.5f)),
            4, 4,
        )!!
        assertEquals(1, mask[0].toInt())
        assertEquals(1, mask[1].toInt())
        assertEquals(0, mask[3].toInt())
        assertEquals(0, mask[15].toInt())
    }
}
