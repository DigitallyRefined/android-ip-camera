package com.github.digitallyrefined.androidipcamera.helpers

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KeepAwakeTest {
    @Test
    fun `warns when enabled without the battery exemption`() {
        assertTrue(KeepAwake.needsBatteryExemption(enabled = true, ignoringBatteryOptimizations = false))
    }

    @Test
    fun `does not warn when enabled and exempt`() {
        assertFalse(KeepAwake.needsBatteryExemption(enabled = true, ignoringBatteryOptimizations = true))
    }

    @Test
    fun `does not warn while disabled`() {
        assertFalse(KeepAwake.needsBatteryExemption(enabled = false, ignoringBatteryOptimizations = false))
    }
}
