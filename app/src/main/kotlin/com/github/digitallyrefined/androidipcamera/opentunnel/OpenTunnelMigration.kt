package com.github.digitallyrefined.androidipcamera.opentunnel

import android.content.Context
import androidx.core.content.edit
import androidx.preference.PreferenceManager

/**
 * Temporary migration for installs registered before configurable tunnel names existed.
 *
 * Those tunnels always used the root route ("@"). Pin the preference to "@" once so their
 * existing public URL keeps working instead of adopting the new default name.
 *
 * Remove this file and its calls in [com.github.digitallyrefined.androidipcamera.StreamingService]
 * and [com.github.digitallyrefined.androidipcamera.activities.SettingsActivity] once existing
 * installs have had time to upgrade.
 */
object OpenTunnelMigration {
    fun preserveRootRouteForExistingTunnels(context: Context) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        if (prefs.contains(OpenTunnelConfig.PREF_TUNNEL_NAME)) return
        if (!OpenTunnelController.status(context).registered) return
        prefs.edit {
            putString(OpenTunnelConfig.PREF_TUNNEL_NAME, OpenTunnelConfig.ROOT_TUNNEL_NAME)
        }
    }
}
