package com.github.digitallyrefined.androidipcamera.helpers

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.preference.PreferenceManager

/**
 * Prompt policy for the battery-optimization exemption that keeps the background camera alive.
 *
 * Android can kill the foreground streaming service after several days of phone inactivity even
 * when the device is charging, unless the app is exempt from battery optimization.
 */
object BatteryOptimization {
    const val PREF_DONT_ASK_AGAIN = "battery_optimization_dont_ask_again"

    // Hidden Settings action served by AOSP's AdvancedPowerUsageDetailActivity. It opens the
    // app-specific battery usage page (Unrestricted / Optimized / Restricted), unlike
    // ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS which opens the list of all installed apps.
    private const val ACTION_VIEW_ADVANCED_POWER_USAGE_DETAIL =
        "android.settings.VIEW_ADVANCED_POWER_USAGE_DETAIL"
    private const val EXTRA_REQUEST_IGNORE_BACKGROUND_RESTRICTION =
        "request_ignore_background_restriction"

    fun isIgnoringBatteryOptimizations(context: Context): Boolean =
        context.getSystemService(PowerManager::class.java)
            ?.isIgnoringBatteryOptimizations(context.packageName) == true

    /** Pure form of [isBatteryOptimizationEnabled] for callers and tests that know the input. */
    fun isBatteryOptimizationEnabled(ignoringBatteryOptimizations: Boolean): Boolean =
        !ignoringBatteryOptimizations

    /** True while Android is applying battery optimization to this app (it is not exempt). */
    fun isBatteryOptimizationEnabled(context: Context): Boolean =
        isBatteryOptimizationEnabled(isIgnoringBatteryOptimizations(context))

    /** Pure form of [shouldPrompt] for callers and tests that already know the inputs. */
    fun shouldPrompt(ignoringBatteryOptimizations: Boolean, dontAskAgain: Boolean): Boolean =
        !ignoringBatteryOptimizations && !dontAskAgain

    fun shouldPrompt(context: Context): Boolean =
        shouldPrompt(
            ignoringBatteryOptimizations = isIgnoringBatteryOptimizations(context),
            dontAskAgain = PreferenceManager.getDefaultSharedPreferences(context)
                .getBoolean(PREF_DONT_ASK_AGAIN, false),
        )

    fun markDontAskAgain(context: Context) {
        PreferenceManager.getDefaultSharedPreferences(context).edit {
            putBoolean(PREF_DONT_ASK_AGAIN, true)
        }
    }

    /** App-specific battery usage page where background usage can be set to unrestricted. */
    fun appBatteryUsageIntent(context: Context): Intent =
        Intent(
            ACTION_VIEW_ADVANCED_POWER_USAGE_DETAIL,
            "package:${context.packageName}".toUri(),
        ).apply {
            putExtra(EXTRA_REQUEST_IGNORE_BACKGROUND_RESTRICTION, true)
        }

    /** Fallback: this app's details page, whose Battery entry opens the app's battery usage. */
    fun appDetailsIntent(context: Context): Intent =
        Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            "package:${context.packageName}".toUri(),
        )

    /** Last-resort fallback: the system list of apps that can ignore battery optimizations. */
    fun settingsIntent(): Intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)

    /**
     * System prompt to allow unrestricted background battery usage. Requires
     * `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` in the manifest, and grants the exemption directly
     * instead of opening a settings page the user has to navigate.
     */
    @SuppressLint("BatteryLife") // This is a 24/7 camera app; the exemption is its core use case.
    fun requestExemptionIntent(context: Context): Intent =
        Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            "package:${context.packageName}".toUri(),
        )

    /** Open the most specific battery settings page this device offers. [context] must be an Activity. */
    fun openSettings(context: Context) {
        val intents = listOf(
            requestExemptionIntent(context),
            appBatteryUsageIntent(context),
            appDetailsIntent(context),
            settingsIntent(),
        )
        for ((index, intent) in intents.withIndex()) {
            try {
                context.startActivity(intent)
                return
            } catch (e: Exception) {
                Log.w(TAG, "Could not open battery settings fallback ${index + 1}", e)
            }
        }
    }

    private const val TAG = "BatteryOptimization"
}
