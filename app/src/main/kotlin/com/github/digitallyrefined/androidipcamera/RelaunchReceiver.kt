package com.github.digitallyrefined.androidipcamera

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import com.github.digitallyrefined.androidipcamera.activities.MainActivity
import com.github.digitallyrefined.androidipcamera.helpers.LocaleFallback

/**
 * Restarts the streaming server after an external updater (for example
 * Obtainium) replaces the package, but only when the app was running before
 * the update.
 *
 * Android 14+ blocks direct background activity starts from MY_PACKAGE_REPLACED
 * (BAL_BLOCK), so this receiver:
 * 1. Starts [StreamingService] with [StreamingService.ACTION_START_SERVER] —
 *    MY_PACKAGE_REPLACED is an explicit foreground-service start exemption,
 *    and the service falls back to the `connectedDevice` foreground type so
 *    the HTTP/RTSP/ONVIF servers come right back up immediately.
 * 2. Posts a high-priority notification that wakes [MainActivity] when
 *    Android blocks the direct activity launch, so the service can promote
 *    back to the `camera|microphone` foreground types. When the user has
 *    granted full-screen notifications this launches over the lock screen;
 *    otherwise it is the tap-to-resume fallback and carries an action to
 *    grant that permission.
 */
class RelaunchReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        if (!AppRunState.wasRunning(context)) {
            Log.d(TAG, "Package replaced while the app was not running; not relaunching")
            return
        }

        Log.i(TAG, "Package replaced while running; restarting the streaming service")
        val serviceIntent = Intent(context, StreamingService::class.java).apply {
            action = StreamingService.ACTION_START_SERVER
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(serviceIntent)
            } else {
                context.startService(serviceIntent)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not restart the streaming service after the update", e)
        }

        val launch = Intent(context, MainActivity::class.java).apply {
            putExtra(EXTRA_RELAUNCH_AFTER_UPDATE, true)
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            )
        }
        try {
            context.startActivity(launch)
        } catch (e: Exception) {
            Log.w(TAG, "Could not directly relaunch MainActivity after the update", e)
        }

        postRelaunchNotification(context)
    }

    companion object {
        private const val TAG = "RelaunchReceiver"
        private const val CHANNEL_ID = "relaunch_after_update_channel"
        private const val NOTIFICATION_ID = 5

        /** Marks the MainActivity launch as the post-update relaunch (over the keyguard). */
        const val EXTRA_RELAUNCH_AFTER_UPDATE =
            "com.github.digitallyrefined.androidipcamera.RELAUNCH_AFTER_UPDATE"

        /**
         * Whether this install may use full-screen intents. Android 14+ denies
         * this by default for most non-calling apps (the Pixel test device
         * reports `FSI_REQUESTED_BUT_DENIED`), in which case the relaunch
         * notification degrades to a tap-to-resume heads-up.
         */
        fun canUseFullScreenIntent(context: Context): Boolean =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE ||
                NotificationManagerCompat.from(context).canUseFullScreenIntent()

        /** System screen where the user grants full-screen notifications for this app. */
        @SuppressLint("InlinedApi") // ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT is API 34+.
        fun fullScreenIntentPermissionIntent(context: Context): Intent {
            val action = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT
            } else {
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS
            }
            return Intent(action, "package:${context.packageName}".toUri()).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }

        fun postRelaunchNotification(context: Context) {
            val localized = LocaleFallback.wrap(context)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                return
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    localized.getString(R.string.notification_relaunch_channel),
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = localized.getString(R.string.notification_relaunch_channel_description)
                }
                context.getSystemService(NotificationManager::class.java)
                    .createNotificationChannel(channel)
            }

            val pendingIntent = PendingIntent.getActivity(
                context,
                NOTIFICATION_ID,
                Intent(context, MainActivity::class.java).apply {
                    putExtra(EXTRA_RELAUNCH_AFTER_UPDATE, true)
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                },
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )

            val builder = NotificationCompat.Builder(localized, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(localized.getString(R.string.notification_relaunch_title))
                .setContentText(localized.getString(R.string.notification_relaunch_text))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_ALARM)
                .setAutoCancel(true)
                .setContentIntent(pendingIntent)
                .setFullScreenIntent(pendingIntent, true)
            if (!canUseFullScreenIntent(context)) {
                val permissionIntent = PendingIntent.getActivity(
                    context,
                    NOTIFICATION_ID + 1,
                    fullScreenIntentPermissionIntent(context),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
                builder.addAction(
                    android.R.drawable.ic_dialog_alert,
                    localized.getString(R.string.notification_relaunch_allow_full_screen),
                    permissionIntent,
                )
            }
            val notification = builder.build()

            try {
                NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification)
            } catch (e: Exception) {
                Log.w(TAG, "Could not post relaunch notification", e)
            }
        }

        fun cancelRelaunchNotification(context: Context) {
            try {
                NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID)
            } catch (_: Exception) {
            }
        }
    }
}
