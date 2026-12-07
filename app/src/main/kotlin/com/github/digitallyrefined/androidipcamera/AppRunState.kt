package com.github.digitallyrefined.androidipcamera

import android.content.Context
import androidx.core.content.edit

/**
 * Remembers whether the app was running when the package is replaced by an
 * external updater such as Obtainium. The process is killed during an update,
 * so a persisted marker is the only way the post-update receiver can tell
 * whether the user had the camera service up.
 */
object AppRunState {
    private const val PREFS_NAME = "app_run_state"
    private const val KEY_RUNNING = "running"

    fun markRunning(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_RUNNING, false)) {
            prefs.edit { putBoolean(KEY_RUNNING, true) }
        }
    }

    fun markStopped(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit { putBoolean(KEY_RUNNING, false) }
    }

    fun wasRunning(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_RUNNING, false)
}
