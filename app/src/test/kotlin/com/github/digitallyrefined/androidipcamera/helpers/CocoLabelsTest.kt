package com.github.digitallyrefined.androidipcamera.helpers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CocoLabelsTest {

    @Test
    fun `model output indices map to coco labels`() {
        assertEquals("person", CocoLabels.labelFor(0))
        assertEquals("bicycle", CocoLabels.labelFor(1))
        assertEquals("car", CocoLabels.labelFor(2))
        assertEquals("dog", CocoLabels.labelFor(17))
        assertEquals("truck", CocoLabels.labelFor(7))
        assertEquals("toothbrush", CocoLabels.labelFor(89))
    }

    @Test
    fun `unused and out of range indices have no label`() {
        assertNull(CocoLabels.labelFor(11))
        assertNull(CocoLabels.labelFor(25))
        assertNull(CocoLabels.labelFor(-1))
        assertNull(CocoLabels.labelFor(90))
    }
}
