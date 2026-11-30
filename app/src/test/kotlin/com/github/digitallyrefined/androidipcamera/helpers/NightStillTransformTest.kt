package com.github.digitallyrefined.androidipcamera.helpers

import org.junit.Assert.assertEquals
import org.junit.Test

class NightStillTransformTest {
    @Test
    fun `landscape pixel JPEG keeps the landscape stream orientation`() {
        // Regression: rotationDegrees=90 means "rotate for display", not "pixels are rotated".
        // Applying its inverse made the reported 1920x1088 night stills 1088x1920 portrait.
        assertEquals(0, NightStillTransform.correctionDegrees(90, 1920, 1088, 1920, 1080))
        assertEquals(0, NightStillTransform.correctionDegrees(270, 1920, 1088, 1920, 1080))
        assertEquals(0, NightStillTransform.correctionDegrees(0, 1920, 1088, 1920, 1080))
    }

    @Test
    fun `portrait pixels are turned to match a landscape stream`() {
        assertEquals(90, NightStillTransform.correctionDegrees(90, 1088, 1920, 1920, 1080))
        assertEquals(270, NightStillTransform.correctionDegrees(270, 1088, 1920, 1920, 1080))
        // A missing direction still swaps the shape rather than leaving a portrait still in a
        // landscape stream.
        assertEquals(90, NightStillTransform.correctionDegrees(0, 1088, 1920, 1920, 1080))
    }

    @Test
    fun `landscape pixels are turned to match a portrait stream`() {
        assertEquals(90, NightStillTransform.correctionDegrees(90, 1920, 1088, 1080, 1920))
        assertEquals(270, NightStillTransform.correctionDegrees(270, 1920, 1088, 1080, 1920))
    }

    @Test
    fun `unknown target keeps the still orientation`() {
        assertEquals(0, NightStillTransform.correctionDegrees(90, 1920, 1088, 0, 0))
        assertEquals(0, NightStillTransform.correctionDegrees(90, 0, 0, 1920, 1080))
    }
}
