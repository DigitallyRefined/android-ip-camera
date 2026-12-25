package com.github.digitallyrefined.androidipcamera.helpers

import android.content.Context
import androidx.preference.PreferenceManager

/**
 * "Keep device awake" setting, similar to termux-wake-lock: while the streaming service runs it
 * holds a partial wake lock and a high-performance Wi-Fi lock even with no viewer connected, so
 * the phone does not sleep and the servers stay reachable. Off by default because it keeps the
 * CPU and Wi-Fi radio out of power saving and raises idle battery drain.
 */
object KeepAwake {
    const val PREF_ENABLED = "keep_device_awake"

    fun isEnabled(context: Context): Boolean =
        PreferenceManager.getDefaultSharedPreferences(context).getBoolean(PREF_ENABLED, false)

    /**
     * Doze ignores wake locks of apps that are not exempt from battery optimization, so the
     * setting only fully works with the exemption.
     */
    fun needsBatteryExemption(enabled: Boolean, ignoringBatteryOptimizations: Boolean): Boolean =
        enabled && !ignoringBatteryOptimizations
}
