package com.github.digitallyrefined.androidipcamera.helpers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Exposure compensation is requested as a step index, and the EV shift depends on the step size
 * the sensor reports (usually 1/3 EV). An index outside the advertised range is rejected by the
 * driver, so it is clamped here instead of silently doing nothing.
 */
class ExposureCompensationTest {
    // A typical phone: ±12 steps of 1/3 EV, i.e. ±4 EV.
    private val third = ExposureCompensation.of(minIndex = -12, maxIndex = 12, stepNumerator = 1, stepDenominator = 3)!!

    @Test
    fun `a range without a usable step has no compensation`() {
        assertNull(ExposureCompensation.of(0, 0, 1, 3))
        assertNull(ExposureCompensation.of(0, 0, 0, 1))
        assertNull(ExposureCompensation.of(-5, 5, 0, 1))
        assertNull(ExposureCompensation.of(-5, 5, 1, 0))
    }

    @Test
    fun `an inverted range is rejected`() {
        assertNull(ExposureCompensation.of(minIndex = 6, maxIndex = -6, stepNumerator = 1, stepDenominator = 3))
    }

    @Test
    fun `indices are clamped to the advertised range`() {
        assertEquals(12, third.clamp(40))
        assertEquals(-12, third.clamp(-40))
        assertEquals(4, third.clamp(4))
        // The clamped index is what actually reaches the camera.
        assertEquals(12, third.clamp(Int.MAX_VALUE))
        assertEquals(-12, third.clamp(Int.MIN_VALUE))
    }

    @Test
    fun `a step index converts to its EV shift`() {
        assertEquals(2.0f, third.ev(6), 0.001f)
        assertEquals(-1.0f, third.ev(-3), 0.001f)
        assertEquals(0.0f, third.ev(0), 0.001f)
        // Out-of-range requests report the shift of the index that is really applied.
        assertEquals(4.0f, third.ev(99), 0.001f)
    }

    @Test
    fun `a whole-EV sensor reports whole steps`() {
        val whole = ExposureCompensation.of(minIndex = -2, maxIndex = 2, stepNumerator = 1, stepDenominator = 1)!!
        assertEquals(2.0f, whole.ev(2), 0.001f)
        assertEquals(-2.0f, whole.ev(-9), 0.001f)
        assertNotNull(whole.range)
        assertEquals(-2..2, whole.range)
    }

    @Test
    fun `a one-sided range keeps its bound`() {
        // Brightness-only compensation, as some front cameras report.
        val brightenOnly = ExposureCompensation.of(minIndex = 0, maxIndex = 6, stepNumerator = 1, stepDenominator = 2)!!
        assertEquals(0, brightenOnly.clamp(-3))
        assertEquals(3.0f, brightenOnly.ev(6), 0.001f)
    }
}
