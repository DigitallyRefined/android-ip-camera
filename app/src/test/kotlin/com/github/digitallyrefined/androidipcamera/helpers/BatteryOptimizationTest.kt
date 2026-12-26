package com.github.digitallyrefined.androidipcamera.helpers

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BatteryOptimizationTest {
    @Test
    fun `prompts when battery optimization is enabled and not dismissed`() {
        assertTrue(BatteryOptimization.shouldPrompt(ignoringBatteryOptimizations = false, dontAskAgain = false))
    }

    @Test
    fun `does not prompt when battery optimization is already disabled`() {
        assertFalse(BatteryOptimization.shouldPrompt(ignoringBatteryOptimizations = true, dontAskAgain = false))
    }

    @Test
    fun `does not prompt after don't ask me again was pressed`() {
        assertFalse(BatteryOptimization.shouldPrompt(ignoringBatteryOptimizations = false, dontAskAgain = true))
    }

    @Test
    fun `reports battery optimization as enabled unless the app is exempt`() {
        assertTrue(BatteryOptimization.isBatteryOptimizationEnabled(ignoringBatteryOptimizations = false))
        assertFalse(BatteryOptimization.isBatteryOptimizationEnabled(ignoringBatteryOptimizations = true))
    }
}
