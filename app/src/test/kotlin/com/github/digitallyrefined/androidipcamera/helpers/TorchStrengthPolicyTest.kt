package com.github.digitallyrefined.androidipcamera.helpers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TorchStrengthPolicyTest {

    @Test
    fun `below api 33 never uses the strength api`() {
        assertNull(TorchStrengthPolicy.effectiveLevel(4, 8, 32))
    }

    @Test
    fun `api 33 supports a multi level flash`() {
        assertEquals(4, TorchStrengthPolicy.effectiveLevel(4, 8, 33))
        assertEquals(4, TorchStrengthPolicy.effectiveLevel(4, 8, 34))
    }

    @Test
    fun `default request and unknown max fall back to the binary torch`() {
        assertNull(TorchStrengthPolicy.effectiveLevel(null, 8, 33))
        assertNull(TorchStrengthPolicy.effectiveLevel(0, 8, 33))
        assertNull(TorchStrengthPolicy.effectiveLevel(4, null, 33))
        assertNull(TorchStrengthPolicy.effectiveLevel(4, 1, 33))
        assertNull(TorchStrengthPolicy.effectiveLevel(4, 0, 33))
    }

    @Test
    fun `request is clamped to the device maximum`() {
        assertEquals(3, TorchStrengthPolicy.effectiveLevel(8, 3, 33))
        assertNull(TorchStrengthPolicy.effectiveLevel(-2, 8, 33))
    }

    @Test
    fun `sanitize bounds persisted values`() {
        assertEquals(0, TorchStrengthPolicy.sanitize(null))
        assertEquals(0, TorchStrengthPolicy.sanitize(-4))
        assertEquals(8, TorchStrengthPolicy.sanitize(99))
        assertEquals(4, TorchStrengthPolicy.sanitize(4))
    }
}
