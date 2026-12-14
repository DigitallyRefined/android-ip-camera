package com.github.digitallyrefined.androidipcamera.helpers

import android.os.BatteryManager
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceStatusTest {
    @Test
    fun chargingAndFullCountAsCharging() {
        assertTrue(DeviceStatus.isChargingStatus(BatteryManager.BATTERY_STATUS_CHARGING))
        assertTrue(DeviceStatus.isChargingStatus(BatteryManager.BATTERY_STATUS_FULL))
    }

    @Test
    fun otherStatusesAreNotCharging() {
        assertFalse(DeviceStatus.isChargingStatus(BatteryManager.BATTERY_STATUS_DISCHARGING))
        assertFalse(DeviceStatus.isChargingStatus(BatteryManager.BATTERY_STATUS_NOT_CHARGING))
        assertFalse(DeviceStatus.isChargingStatus(BatteryManager.BATTERY_STATUS_UNKNOWN))
        assertFalse(DeviceStatus.isChargingStatus(-1))
    }
}
