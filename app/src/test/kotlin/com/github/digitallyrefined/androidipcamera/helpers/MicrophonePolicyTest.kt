package com.github.digitallyrefined.androidipcamera.helpers

import android.media.AudioDeviceInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@Suppress("InlinedApi")
class MicrophonePolicyTest {

    private fun device(
        id: String,
        label: String,
        builtIn: Boolean = false,
        type: Int = AudioDeviceInfo.TYPE_USB_DEVICE,
    ) = MicrophoneDevice(id = id, label = label, builtIn = builtIn, type = type)

    @Test
    fun `external microphone input types are recognised`() {
        assertTrue(MicrophonePolicy.isMicrophoneType(AudioDeviceInfo.TYPE_BUILTIN_MIC, sdkInt = 24))
        assertTrue(MicrophonePolicy.isMicrophoneType(AudioDeviceInfo.TYPE_USB_DEVICE, sdkInt = 24))
        assertTrue(MicrophonePolicy.isMicrophoneType(AudioDeviceInfo.TYPE_USB_HEADSET, sdkInt = 24))
        assertTrue(MicrophonePolicy.isMicrophoneType(AudioDeviceInfo.TYPE_WIRED_HEADSET, sdkInt = 24))
        assertTrue(MicrophonePolicy.isMicrophoneType(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, sdkInt = 24))
        assertFalse(MicrophonePolicy.isMicrophoneType(AudioDeviceInfo.TYPE_TELEPHONY, sdkInt = 24))
        assertFalse(MicrophonePolicy.isMicrophoneType(AudioDeviceInfo.TYPE_FM_TUNER, sdkInt = 24))
    }

    @Test
    fun `ble headset microphone is only recognised on newer APIs`() {
        assertFalse(MicrophonePolicy.isMicrophoneType(AudioDeviceInfo.TYPE_BLE_HEADSET, sdkInt = 30))
        assertTrue(MicrophonePolicy.isMicrophoneType(AudioDeviceInfo.TYPE_BLE_HEADSET, sdkInt = 31))
    }

    @Test
    fun `bluetooth sco and ble inputs use the bluetooth audio route`() {
        assertTrue(MicrophonePolicy.isBluetoothType(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, sdkInt = 24))
        assertFalse(MicrophonePolicy.isBluetoothType(AudioDeviceInfo.TYPE_USB_DEVICE, sdkInt = 31))
        assertFalse(MicrophonePolicy.isBluetoothType(AudioDeviceInfo.TYPE_BLE_HEADSET, sdkInt = 30))
        assertTrue(MicrophonePolicy.isBluetoothType(AudioDeviceInfo.TYPE_BLE_HEADSET, sdkInt = 31))
    }

    @Test
    fun `device id prefers the stable audio route over the runtime id`() {
        assertEquals(
            "${AudioDeviceInfo.TYPE_USB_DEVICE}:card=1;device=0",
            MicrophonePolicy.deviceId(AudioDeviceInfo.TYPE_USB_DEVICE, "card=1;device=0", "USB Mic"),
        )
        assertEquals(
            "${AudioDeviceInfo.TYPE_BUILTIN_MIC}:Built-in Mic",
            MicrophonePolicy.deviceId(AudioDeviceInfo.TYPE_BUILTIN_MIC, "", "Built-in Mic"),
        )
        assertEquals(
            "${AudioDeviceInfo.TYPE_BUILTIN_MIC}:builtin",
            MicrophonePolicy.deviceId(AudioDeviceInfo.TYPE_BUILTIN_MIC, "  ", " "),
        )
        assertEquals(
            "${AudioDeviceInfo.TYPE_USB_DEVICE}:default",
            MicrophonePolicy.deviceId(AudioDeviceInfo.TYPE_USB_DEVICE, "", ""),
        )
    }

    @Test
    fun `missing saved microphone falls back to built in`() {
        val builtIn = device("builtin", "Built-in microphone", builtIn = true, type = AudioDeviceInfo.TYPE_BUILTIN_MIC)
        val usb = device("usb", "USB microphone")
        val options = MicrophonePolicy.sort(listOf(usb, builtIn))

        assertEquals(listOf(builtIn, usb), options)
        assertEquals(usb, MicrophonePolicy.resolve("usb", options))
        assertEquals(builtIn, MicrophonePolicy.resolve("removed-usb", options))
        assertEquals(builtIn, MicrophonePolicy.resolve(null, options))
        assertNull(MicrophonePolicy.resolve("usb", emptyList()))
    }

    @Test
    fun `without a built in input the first available microphone is selected`() {
        val usb = device("usb-a", "USB A")
        val other = device("usb-b", "USB B")
        assertEquals(usb, MicrophonePolicy.resolve("gone", listOf(usb, other)))
    }
}
