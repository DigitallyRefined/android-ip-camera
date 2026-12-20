package com.github.digitallyrefined.androidipcamera.helpers

import org.junit.Assert.assertEquals
import org.junit.Test

class H264HardwareEncoderTest {
    @Test
    fun `quarter turns match the clockwise Bitmap and GL rotation`() {
        // Source 2x1: top-left A at (0,0), top-right B at (1,0).
        // 90° CW puts A on top and B below; new top-left samples old top-left (0,0).
        assertEquals(0 to 0, H264HardwareEncoder.rotatedSourceCoords(0, 0, 2, 1, 90, false))
        assertEquals(1 to 0, H264HardwareEncoder.rotatedSourceCoords(0, 1, 2, 1, 90, false))
        // 270° CW puts B on top and A below; new top-left samples old top-right (1,0).
        assertEquals(1 to 0, H264HardwareEncoder.rotatedSourceCoords(0, 0, 2, 1, 270, false))
        assertEquals(0 to 0, H264HardwareEncoder.rotatedSourceCoords(0, 1, 2, 1, 270, false))
    }

    @Test
    fun `mirror is applied before rotation`() {
        // For 90° CW, destination (0,0) rotates back to source (0,0), then mirrors to (sw-1, 0).
        assertEquals(1 to 0, H264HardwareEncoder.rotatedSourceCoords(0, 0, 2, 1, 90, true))
        // Negative angles normalize the same way.
        assertEquals(
            H264HardwareEncoder.rotatedSourceCoords(0, 0, 2, 1, 270, false),
            H264HardwareEncoder.rotatedSourceCoords(0, 0, 2, 1, -90, false),
        )
    }
}
