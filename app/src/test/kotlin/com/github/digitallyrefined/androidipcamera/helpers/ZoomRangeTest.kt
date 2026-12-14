package com.github.digitallyrefined.androidipcamera.helpers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ZoomRangeTest {
    @Test
    fun `keeps a supported ultra-wide zoom ratio`() {
        val range = ZoomRange.from(0.7f, 5f)!!

        assertEquals(0.7f, range.clamp(0.7f))
        assertEquals(0.9f, range.clamp(0.9f))
    }

    @Test
    fun `clamps values to both camera bounds`() {
        val range = ZoomRange.from(0.7f, 5f)!!

        assertEquals(0.7f, range.clamp(0.1f))
        assertEquals(0.7f, range.clamp(-1f))
        assertEquals(5f, range.clamp(8f))
    }

    @Test
    fun `maps non-finite input to a usable bound`() {
        val range = ZoomRange.from(0.7f, 5f)!!

        assertEquals(0.7f, range.clamp(Float.NaN))
        assertEquals(5f, range.clamp(Float.POSITIVE_INFINITY))
        assertEquals(0.7f, range.clamp(Float.NEGATIVE_INFINITY))
    }

    @Test
    fun `accepts a degenerate one-value range`() {
        val range = ZoomRange.from(1f, 1f)!!

        assertEquals(1f, range.clamp(4f))
        assertEquals(1f, range.clamp(0.5f))
    }

    @Test
    fun `rejects unusable camera metadata`() {
        assertNull(ZoomRange.from(0f, 5f))
        assertNull(ZoomRange.from(-1f, 5f))
        assertNull(ZoomRange.from(2f, 1f))
        assertNull(ZoomRange.from(Float.NaN, 5f))
        assertNull(ZoomRange.from(1f, Float.NaN))
        assertNull(ZoomRange.from(Float.NEGATIVE_INFINITY, 5f))
        assertNull(ZoomRange.from(1f, Float.POSITIVE_INFINITY))
    }
}
