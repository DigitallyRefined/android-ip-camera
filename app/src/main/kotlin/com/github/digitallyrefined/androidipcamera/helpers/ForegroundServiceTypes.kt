package com.github.digitallyrefined.androidipcamera.helpers

import android.content.pm.ServiceInfo

/**
 * Builds the foreground service types from the runtime permissions the app actually holds.
 *
 * Android 14+ rejects startForeground() when a type is requested without its runtime permission.
 * The microphone is optional in this app, so claiming FOREGROUND_SERVICE_TYPE_MICROPHONE while
 * RECORD_AUDIO is denied made the whole call fail. Streaming then fell back to a type-less
 * foreground service, which lost camera access as soon as the activity went to the background
 * (screen off, home screen, another app).
 */
object ForegroundServiceTypes {

    // The type constants are inlined compile-time bit masks, so reading them is safe below their
    // API level; callers only use the result on API 30+. Suppress the InlinedApi warning like the
    // other inlined Camera2 constants in this project.
    @Suppress("InlinedApi")
    fun forPermissions(camera: Boolean, microphone: Boolean, location: Boolean): Int {
        // 0 is FOREGROUND_SERVICE_TYPE_NONE; the constant itself is deprecated on newer SDKs.
        var types = 0
        if (camera) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        if (microphone) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        if (location) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        return types
    }
}
