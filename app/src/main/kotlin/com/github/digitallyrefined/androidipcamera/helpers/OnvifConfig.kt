package com.github.digitallyrefined.androidipcamera.helpers

import android.content.Context
import androidx.preference.PreferenceManager

/**
 * Shared source of truth for whether ONVIF should be running.
 *
 * ONVIF needs a stream to point at, so it runs only when RTSP is enabled or an always-on
 * recording mode is selected, and only when the dedicated switch has been turned on.
 */
object OnvifConfig {
    const val PREF_ENABLED = "onvif_enabled"
    const val DEFAULT_ENABLED = false

    fun isEnabled(context: Context): Boolean {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        return isEnabled(
            switchOn = prefs.getBoolean(PREF_ENABLED, DEFAULT_ENABLED),
            rtspEnabled = prefs.getBoolean(RtspServer.PREF_ENABLED, false),
            cameraAlwaysOn = MotionMonitor.isEnabled(context),
        )
    }

    /** Pure form of [isEnabled] for callers and tests that already know the inputs. */
    fun isEnabled(switchOn: Boolean, rtspEnabled: Boolean, cameraAlwaysOn: Boolean): Boolean =
        switchOn && (rtspEnabled || cameraAlwaysOn)
}
