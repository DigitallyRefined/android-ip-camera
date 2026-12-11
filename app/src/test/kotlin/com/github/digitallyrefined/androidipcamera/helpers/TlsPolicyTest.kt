package com.github.digitallyrefined.androidipcamera.helpers

import org.junit.Assert.assertTrue
import org.junit.Test

class TlsPolicyTest {
    @Test
    fun `camera listeners always require tls`() {
        assertTrue(TlsHelper.isEnabled())
    }
}
