package com.github.digitallyrefined.androidipcamera.helpers

import android.content.pm.ServiceInfo
import org.junit.Assert.assertEquals
import org.junit.Test

class ForegroundServiceTypesTest {

    @Test
    fun `microphone is not requested when RECORD_AUDIO is denied`() {
        // The regression: requesting microphone without RECORD_AUDIO makes startForeground() throw
        // on Android 14+, which drops the camera type and stops streaming in the background.
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA,
            ForegroundServiceTypes.forPermissions(camera = true, microphone = false, location = false),
        )
    }

    @Test
    fun `microphone is requested when RECORD_AUDIO is granted`() {
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
            ForegroundServiceTypes.forPermissions(camera = true, microphone = true, location = false),
        )
    }

    @Test
    fun `location is only requested when it is available`() {
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA,
            ForegroundServiceTypes.forPermissions(camera = true, microphone = false, location = false),
        )
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION,
            ForegroundServiceTypes.forPermissions(camera = true, microphone = false, location = true),
        )
    }

    @Test
    fun `all granted permissions are combined`() {
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION,
            ForegroundServiceTypes.forPermissions(camera = true, microphone = true, location = true),
        )
    }

    @Test
    fun `no permissions produces no service type`() {
        assertEquals(
            0, // FOREGROUND_SERVICE_TYPE_NONE
            ForegroundServiceTypes.forPermissions(camera = false, microphone = false, location = false),
        )
    }
}
