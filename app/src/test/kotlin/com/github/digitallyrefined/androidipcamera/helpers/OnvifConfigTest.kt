package com.github.digitallyrefined.androidipcamera.helpers

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OnvifConfigTest {
    @Test
    fun `onvif runs only when switched on and a stream is available`() {
        assertTrue(OnvifConfig.isEnabled(switchOn = true, rtspEnabled = true, cameraAlwaysOn = false))
        assertTrue(OnvifConfig.isEnabled(switchOn = true, rtspEnabled = false, cameraAlwaysOn = true))
        assertTrue(OnvifConfig.isEnabled(switchOn = true, rtspEnabled = true, cameraAlwaysOn = true))

        assertFalse(OnvifConfig.isEnabled(switchOn = false, rtspEnabled = true, cameraAlwaysOn = true))
        assertFalse(OnvifConfig.isEnabled(switchOn = true, rtspEnabled = false, cameraAlwaysOn = false))
    }

    @Test
    fun `the switch stays on by default for existing installs`() {
        assertTrue(OnvifConfig.DEFAULT_ENABLED)
    }
}
