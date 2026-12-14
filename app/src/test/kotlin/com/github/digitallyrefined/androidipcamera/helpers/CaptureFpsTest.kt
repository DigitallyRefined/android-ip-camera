package com.github.digitallyrefined.androidipcamera.helpers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CaptureFpsTest {
    private fun range(lower: Int, upper: Int) = FpsRange(lower, upper)

    @Test
    fun `an exact fixed range wins over a wider containing range`() {
        val ranges = listOf(range(7, 30), range(15, 30), range(30, 30))
        assertEquals(range(30, 30), CaptureFps.select(ranges, 30))
    }

    @Test
    fun `widest range is never preferred`() {
        // The old CameraX choice picked [15,60] (and Camera1 picked [7,30]), letting AE fall far
        // below the requested rate.
        val ranges = listOf(range(15, 60), range(15, 30), range(30, 30), range(60, 60))
        assertEquals(range(30, 30), CaptureFps.select(ranges, 30))
        assertEquals(range(60, 60), CaptureFps.select(ranges, 60))
    }

    @Test
    fun `the narrowest containing range is chosen when no fixed range exists`() {
        val ranges = listOf(range(15, 30), range(24, 30), range(15, 60))
        assertEquals(range(24, 30), CaptureFps.select(ranges, 30))
    }

    @Test
    fun `an unsupported target falls back below before above`() {
        val ranges = listOf(range(15, 25), range(50, 60))
        assertEquals(range(15, 25), CaptureFps.select(ranges, 30))
    }

    @Test
    fun `a target below every range uses the lowest range`() {
        val ranges = listOf(range(15, 30), range(30, 30))
        assertEquals(range(15, 30), CaptureFps.select(ranges, 10))
    }

    @Test
    fun `a target above every range uses the highest range`() {
        val ranges = listOf(range(15, 30), range(24, 30))
        assertEquals(range(24, 30), CaptureFps.select(ranges, 60))
    }

    @Test
    fun `selection does not depend on advertisement order`() {
        val ranges = listOf(range(30, 30), range(15, 60), range(15, 30), range(7, 30))
        for (permutation in listOf(
            ranges,
            ranges.reversed(),
            listOf(ranges[1], ranges[3], ranges[0], ranges[2]),
        )) {
            assertEquals(range(30, 30), CaptureFps.select(permutation, 30))
        }
    }

    @Test
    fun `invalid ranges are ignored`() {
        val ranges = listOf(range(0, 0), range(30, 15), range(30, 30))
        assertEquals(range(30, 30), CaptureFps.select(ranges, 30))
    }

    @Test
    fun `a non-positive target or no valid ranges selects nothing`() {
        assertNull(CaptureFps.select(listOf(range(30, 30)), 0))
        assertNull(CaptureFps.select(emptyList(), 30))
        assertNull(CaptureFps.select(listOf(range(0, 0), range(30, 15)), 30))
    }

    // ---- Low-light floor (minFps) ----

    @Test
    fun `a floor at or above the target keeps the fixed rate`() {
        val ranges = listOf(range(7, 30), range(15, 30), range(30, 30))
        // The default floor follows the frame rate, which must behave exactly like before.
        assertEquals(range(30, 30), CaptureFps.select(ranges, 30, 30))
        assertEquals(range(30, 30), CaptureFps.select(ranges, 30, 60))
        assertEquals(range(30, 30), CaptureFps.select(ranges, 30, 0))
        assertEquals(range(30, 30), CaptureFps.select(ranges, 30, -5))
    }

    @Test
    fun `a lower floor picks the slowest advertised range that still respects it`() {
        val ranges = listOf(range(5, 30), range(7, 30), range(15, 30), range(30, 30))
        // A floor below 5 still picks the slowest advertised range: the rate may not go lower.
        assertEquals(range(5, 30), CaptureFps.select(ranges, 30, 5))
        assertEquals(range(7, 30), CaptureFps.select(ranges, 30, 6))
        assertEquals(range(15, 30), CaptureFps.select(ranges, 30, 10))
        assertEquals(range(30, 30), CaptureFps.select(ranges, 30, 20))
    }

    @Test
    fun `only advertised ranges are used and the ceiling is preserved`() {
        val ranges = listOf(range(5, 60), range(10, 25))
        // A range is never invented or narrowed: [5,60] is the only one that can reach 30, and it
        // keeps its advertised ceiling even though a [x,30] range would have been preferred.
        assertEquals(range(5, 60), CaptureFps.select(ranges, 30, 5))
    }

    @Test
    fun `without an exact ceiling the least floor violation wins`() {
        // No [*,30] range exists: the old comparator picked [5,60] (the lowest floor), which is
        // the worst violation. The highest floor is the closest to the requested one.
        val ranges = listOf(range(5, 60), range(15, 60))
        assertEquals(range(15, 60), CaptureFps.select(ranges, 30, 10))
        // Order must not matter.
        assertEquals(range(15, 60), CaptureFps.select(ranges.reversed(), 30, 10))
    }

    @Test
    fun `a floor with no advertised range containing the target falls back to the tight choice`() {
        val ranges = listOf(range(15, 25), range(50, 60))
        assertEquals(range(15, 25), CaptureFps.select(ranges, 30, 5))
        // An unsupported target does not gain a floor-based range either.
        assertEquals(range(15, 25), CaptureFps.select(ranges, 40, 5))
        assertEquals(range(15, 25), CaptureFps.select(ranges, 40, 10))
    }

    @Test
    fun `a floor at the target ceiling is still chosen over an unrelated range`() {
        val ranges = listOf(range(5, 15), range(30, 30))
        assertEquals(range(30, 30), CaptureFps.select(ranges, 30, 10))
    }
}
