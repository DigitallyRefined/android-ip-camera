package com.github.digitallyrefined.androidipcamera.helpers

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import androidx.camera.core.ImageProxy
import androidx.core.content.edit
import androidx.preference.PreferenceManager
import java.util.Locale

/**
 * Runs frame-difference motion detection on the frames the streaming service already receives.
 *
 * This is deliberately not an encoder: it produces no video and is independent of the H.264
 * pipeline. The camera is kept open whenever a recording mode other than "off" is selected (see
 * StreamingService.hasActiveClients()), so motion can be detected with no viewer connected. The
 * resulting motion state is published to the ONVIF server as motion events, used for motion
 * notifications and used to start/stop motion-triggered recordings.
 *
 * Notifications are independent from recording. "Notify on motion" enables the detector when no
 * recording mode needs it; Motion clips always enables it, while Continuous recording can run with
 * notifications (and therefore motion detection) switched off.
 */
class MotionMonitor(
    private val context: Context,
    private val onMotion: (Boolean) -> Unit,
    /** Session-level ON/OFF: one call pair per visit, after the schedule and cooldown. */
    private val onSession: (Boolean) -> Unit = {},
) {
    companion object {
        const val PREF_ENABLED = "motion_detection_enabled"
        const val PREF_SENSITIVITY = "motion_sensitivity"
        const val PREF_STOP_DELAY = "motion_record_stop_delay"
        const val PREF_MOTION_COOLDOWN = "motion_cooldown_seconds"
        const val PREF_ARM_ENABLED = "motion_arm_schedule_enabled"
        const val PREF_ARM_START = "motion_arm_start"
        const val PREF_ARM_END = "motion_arm_end"
        const val PREF_ARM_DAYS = "motion_arm_days"

        /** Recording mode: camera behaviour with no viewer connected. */
        const val PREF_MODE = "recording_mode"

        /** Independent "Notify on motion" switch. Forced on by [MODE_MOTION] and off by [MODE_OFF]. */
        const val PREF_NOTIFY = "notify_on_motion"
        const val PREF_SEGMENT_MINUTES = "recording_segment_minutes"
        const val PREF_STORAGE_LIMIT_PERCENT = "recording_storage_limit_percent"

        const val MODE_OFF = "off"
        const val MODE_ALWAYS_ON = "always_on"

        /** Legacy mode name: old clients used it to mean always-on plus notifications. */
        const val MODE_NOTIFY = "notify"
        const val MODE_MOTION = "motion"
        const val MODE_CONTINUOUS = "continuous"
        const val MODE_SCHEDULED = "scheduled"
        const val DEFAULT_MODE = MODE_OFF

        const val DEFAULT_SENSITIVITY = 5
        const val DEFAULT_STOP_DELAY = 10
        const val MAX_STOP_DELAY = 300

        const val DEFAULT_SEGMENT_MINUTES = 5
        const val MIN_SEGMENT_MINUTES = 1
        const val MAX_SEGMENT_MINUTES = 120

        const val DEFAULT_MOTION_COOLDOWN = 60
        const val MAX_MOTION_COOLDOWN = 3600
        const val DEFAULT_ARM_START = "00:00"
        const val DEFAULT_ARM_END = "00:00"
        const val DEFAULT_ARM_DAYS = MotionArmingPolicy.ALL_DAYS_MASK

        const val DEFAULT_STORAGE_LIMIT_PERCENT = 90
        const val MIN_STORAGE_LIMIT_PERCENT = 50
        const val MAX_STORAGE_LIMIT_PERCENT = 99

        private const val TAG = "MotionMonitor"
        private const val SAMPLE_INTERVAL_MS = 200L
        private const val ML_FRAME_INTERVAL_MS = 750L
        private const val JPEG_ANALYSIS_INTERVAL_MS = 2_000L

        /** Returns the canonical mode name, or null when [raw] is not a known mode. */
        fun normalizeMode(raw: String?): String? = when (raw?.trim()?.lowercase(Locale.US)) {
            MODE_OFF, "on_demand", "ondemand", "demand", "false", "0", "off_camera" -> MODE_OFF
            MODE_ALWAYS_ON, "always", "always-on", "camera_always_on", "camera-always-on",
            "nvr", "stream_only" -> MODE_ALWAYS_ON
            // Legacy "Notify only" was always-on with notifications and no automatic recording.
            MODE_NOTIFY, "notification", "notify_only", "notify-only", "true", "1", "on" -> MODE_ALWAYS_ON
            MODE_MOTION, "record_on_motion", "motion_clips", "motion_clip" -> MODE_MOTION
            MODE_CONTINUOUS, "continuous_recording", "always_record", "record" -> MODE_CONTINUOUS
            MODE_SCHEDULED, "schedule", "recording_schedule", "scheduled_recording" -> MODE_SCHEDULED
            else -> null
        }

        /** True for the old composite mode values that meant "always on with notifications". */
        fun isLegacyNotifyMode(raw: String?): Boolean = when (raw?.trim()?.lowercase(Locale.US)) {
            MODE_NOTIFY, "notification", "notify_only", "notify-only", "true", "1", "on" -> true
            else -> false
        }

        /** True when the camera must stay on with no viewer (every mode except [MODE_OFF]). */
        fun isCameraAlwaysOn(mode: String): Boolean = mode != MODE_OFF

        /**
         * True when the mode needs frame-difference detection. Motion clips always needs it; the
         * other always-on modes only run it when Notify on motion is enabled. [MODE_OFF] never runs.
         */
        fun isMotionDetection(mode: String, notify: Boolean): Boolean =
            mode != MODE_OFF && (mode == MODE_MOTION || notify)

        /**
         * True when detection runs now. Scheduled recording only detects inside its window; the
         * camera still behaves like On demand outside it.
         */
        fun isMotionDetection(mode: String, notify: Boolean, scheduleActive: Boolean): Boolean =
            isMotionDetection(mode, notify) && (mode != MODE_SCHEDULED || scheduleActive)

        /** True when the scheduled recording window allows detection right now. */
        fun scheduleAllowsDetection(context: Context): Boolean =
            modeFor(context) != MODE_SCHEDULED || ScheduledRecordingPolicy.isActive(context)

        /**
         * Legacy notification default used before [PREF_NOTIFY] existed. The old "notify", motion
         * clips and continuous modes all implied notifications; Camera always on did not.
         */
        fun legacyNotifyDefault(rawMode: String?, mode: String): Boolean =
            isLegacyNotifyMode(rawMode) || mode == MODE_MOTION || mode == MODE_CONTINUOUS

        /**
         * Stores a recording-mode change shared by the web UI and the Android settings window.
         * Motion clips forces notifications on, On demand forces them off, and the other modes
         * keep whatever the independent Notify on motion switch says. Returns the canonical mode,
         * or null when [raw] is not a known mode.
         */
        fun saveMode(context: Context, raw: String?): String? {
            val mode = normalizeMode(raw) ?: return null
            val prefs = PreferenceManager.getDefaultSharedPreferences(context)
            val storedNotify = if (prefs.contains(PREF_NOTIFY)) {
                prefs.getBoolean(PREF_NOTIFY, false)
            } else {
                legacyNotifyDefault(prefs.getString(PREF_MODE, null), mode)
            }
            val notify = when {
                mode == MODE_OFF -> false
                mode == MODE_MOTION -> true
                isLegacyNotifyMode(raw) -> true
                else -> storedNotify
            }
            prefs.edit {
                putString(PREF_MODE, mode)
                putBoolean(PREF_ENABLED, mode != MODE_OFF)
                putBoolean(PREF_NOTIFY, notify)
                // Notifications are delivered over ONVIF, matching the web control panel.
                if (notify) putBoolean(OnvifConfig.PREF_ENABLED, true)
            }
            return mode
        }

        /**
         * The stored mode, with a one-time migration from the old Record on Motion checkbox:
         * motion detection on meant motion-triggered clips, off meant the camera slept until a
         * viewer connected.
         */
        fun modeFor(context: Context): String {
            val prefs = PreferenceManager.getDefaultSharedPreferences(context)
            normalizeMode(prefs.getString(PREF_MODE, null))?.let { return it }
            return if (prefs.getBoolean(PREF_ENABLED, false)) MODE_MOTION else DEFAULT_MODE
        }

        /**
         * The effective Notify on motion state. On demand forces it off; the other modes use the
         * stored switch. Notifications are delivered through ONVIF, so they are never effective
         * while its switch is off.
         */
        fun notifyEnabled(context: Context): Boolean {
            val mode = modeFor(context)
            if (mode == MODE_OFF) return false
            return notifyEnabled(mode, storedNotifyEnabled(context), OnvifConfig.isEnabled(context))
        }

        /**
         * The stored Notify on motion state without the ONVIF delivery gate. Motion detection for
         * recording and the motion torch must keep working even when ONVIF is switched off.
         */
        fun storedNotifyEnabled(context: Context): Boolean {
            val mode = modeFor(context)
            if (mode == MODE_OFF) return false
            val prefs = PreferenceManager.getDefaultSharedPreferences(context)
            return if (prefs.contains(PREF_NOTIFY)) {
                prefs.getBoolean(PREF_NOTIFY, false)
            } else {
                legacyNotifyDefault(prefs.getString(PREF_MODE, null), mode)
            }
        }

        /** Pure form of [notifyEnabled] for callers and tests that already know the inputs. */
        fun notifyEnabled(mode: String, storedNotify: Boolean, onvifEnabled: Boolean): Boolean =
            onvifEnabled && mode != MODE_OFF && storedNotify

        /** True when the camera must stay on with no viewer (every mode except [MODE_OFF]). */
        fun isEnabled(context: Context): Boolean = when (val mode = modeFor(context)) {
            MODE_OFF -> false
            MODE_SCHEDULED -> ScheduledRecordingPolicy.isActive(context)
            else -> isCameraAlwaysOn(mode)
        }

        /** True when the selected mode and notification switch run motion detection. */
        fun motionDetectionEnabled(context: Context): Boolean {
            val mode = modeFor(context)
            return isMotionDetection(
                mode,
                storedNotifyEnabled(context),
                mode != MODE_SCHEDULED || ScheduledRecordingPolicy.isActive(context),
            )
        }

        /**
         * The configured motion-detection state, ignoring the scheduled window. Torch profiles
         * that depend on motion must stay selected outside the window so they resume inside it.
         */
        fun motionDetectionConfigured(context: Context): Boolean =
            isMotionDetection(modeFor(context), storedNotifyEnabled(context))
    }

    private val prefs get() = PreferenceManager.getDefaultSharedPreferences(context)
    val detector = MotionDetectorCore(
        sensitivity = { prefs.getString(PREF_SENSITIVITY, "5")?.toIntOrNull() ?: DEFAULT_SENSITIVITY },
        onMotion = { active -> handleRawMotion(active) },
    )
    @Volatile private var lastSampleMs = 0L
    /** Newest frame kept for the optional ML gate. */
    @Volatile private var latestFrame: AnalysisFrame? = null
    @Volatile private var latestFrameAtMs = 0L
    private val sessionTracker = MotionSessionTracker()
    private val sessionTicker = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "MotionSession").apply { isDaemon = true }
    }
    @Volatile private var reportedMotion = false
    /** True when either the alert gate or a record-on-event video class needs colour frames. */
    @Volatile private var analysisFramesEnabled = analysisFramesNeeded()

    private fun analysisFramesNeeded(): Boolean =
        (MlDetectionSettings.needsObjectDetection(context) && notifyEnabled(context) && motionDetection) ||
            RecordingEventConfig.read(context).needsObjectDetection()

    init {
        refreshZoneMask()
        sessionTicker.scheduleWithFixedDelay({
            try {
                if (sessionTracker.tick(System.currentTimeMillis(), cooldownSeconds * 1000L)) {
                    MotionSessionState.active = false
                    onSession(false)
                }
            } catch (_: Exception) {
            }
        }, 500, 500, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    val mode get() = modeFor(context)

    val cooldownSeconds: Int
        get() = (prefs.getString(PREF_MOTION_COOLDOWN, DEFAULT_MOTION_COOLDOWN.toString())
            ?.toIntOrNull() ?: DEFAULT_MOTION_COOLDOWN).coerceIn(0, MAX_MOTION_COOLDOWN)

    val armScheduleEnabled: Boolean
        get() = prefs.getBoolean(PREF_ARM_ENABLED, false)

    val armStart: String
        get() = MotionArmingPolicy.formatClock(
            MotionArmingPolicy.parseClock(
                prefs.getString(PREF_ARM_START, DEFAULT_ARM_START),
                MotionArmingPolicy.parseClock(DEFAULT_ARM_START, 0),
            ),
        )

    val armEnd: String
        get() = MotionArmingPolicy.formatClock(
            MotionArmingPolicy.parseClock(
                prefs.getString(PREF_ARM_END, DEFAULT_ARM_END),
                MotionArmingPolicy.parseClock(DEFAULT_ARM_END, 0),
            ),
        )

    val armDays: Int
        get() = prefs.getInt(PREF_ARM_DAYS, DEFAULT_ARM_DAYS).let { mask ->
            if (mask == 0) DEFAULT_ARM_DAYS else mask and 0x7f
        }

    val sessionActive: Boolean get() = sessionTracker.active

    /** Timestamp of the last frame counted as motion, used to age out the ONVIF motion state. */
    val lastMotionAtMs: Long get() = detector.lastMotionAtMs

    /** The newest colour frame, for the ML gate; null until one is captured. */
    fun latestFrame(): AnalysisFrame? = latestFrame

    fun stop() {
        sessionTicker.shutdownNow()
        MotionSessionState.active = false
    }

    private fun isArmedNow(): Boolean {
        val (minute, isoDay) = MotionArmingPolicy.nowMinuteAndDay()
        return MotionArmingPolicy.isArmed(
            detectionEnabled = motionDetection,
            scheduleEnabled = armScheduleEnabled,
            startMinute = MotionArmingPolicy.parseClock(armStart, 0),
            endMinute = MotionArmingPolicy.parseClock(armEnd, 0),
            minuteOfDay = minute,
            daysMask = armDays,
            isoDayIndex = isoDay,
        )
    }

    private fun handleRawMotion(active: Boolean) {
        val now = System.currentTimeMillis()
        if (active) {
            if (!isArmedNow()) return
            val opened = sessionTracker.onMotion(now)
            if (opened) {
                MotionSessionState.active = true
                onSession(true)
            }
            // Every armed episode refreshes the recording stop-delay, even when the alert session
            // is already open.
            reportedMotion = true
            onMotion(true)
        } else {
            sessionTracker.onMotionEnd(now)
            if (reportedMotion) {
                reportedMotion = false
                onMotion(false)
            }
        }
    }

    /** Recompute the sensor-space zone mask after a settings or camera change. */
    fun refreshZoneMask() {
        val camId = prefs.getString("camera_id", null)
        val phys = camId?.substringAfter(':', camId)
        val rotation = when {
            camId != null && prefs.contains("camera_rotate_$camId") -> prefs.getInt("camera_rotate_$camId", 0)
            phys != null && prefs.contains("camera_rotate_$phys") -> prefs.getInt("camera_rotate_$phys", 0)
            else -> 0
        }
        val mirror = when {
            camId != null && prefs.contains("mirror_$camId") -> prefs.getString("mirror_$camId", null)?.toBoolean() ?: false
            phys != null && prefs.contains("mirror_$phys") -> prefs.getString("mirror_$phys", null)?.toBoolean() ?: false
            else -> false
        }
        val crop = CropRegion.read(prefs, camId)
        val zones = MotionZoneSettings.zones(prefs).filter { it.enabled }
        val rects = zones.map { MotionZoneMapper.toSensorRect(it, rotation, mirror, crop) }
        detector.setZoneMask(
            MotionZoneMapper.cellMask(rects, MotionDetectorCore.GRID_W, MotionDetectorCore.GRID_H),
        )
    }

    /** Camera stays on with no viewer (every mode except [MODE_OFF], including stream-only). */
    val cameraAlwaysOn get() = when (mode) {
        MODE_OFF -> false
        MODE_SCHEDULED -> ScheduledRecordingPolicy.isActive(context)
        else -> true
    }

    /** Frame-difference motion detection is active for recording or notifications. */
    val motionDetection get() = isMotionDetection(
        mode,
        storedNotifyEnabled(context),
        mode != MODE_SCHEDULED || ScheduledRecordingPolicy.isActive(context),
    )

    /** The configured motion-detection state, ignoring the scheduled window. */
    val motionDetectionConfigured get() = isMotionDetection(mode, storedNotifyEnabled(context))

    /** Motion starts a clip (the "Motion clips" mode). */
    val recordingOnMotion get() = mode == MODE_MOTION

    /** Continuous segmented recording is active. */
    val continuousRecording get() = mode == MODE_CONTINUOUS

    /** Scheduled segmented recording is active inside its armed window. */
    val scheduledRecording get() = mode == MODE_SCHEDULED && ScheduledRecordingPolicy.isActive(context)

    /** Public motion events and notifications are enabled (and detection is therefore running). */
    val notifyOnMotion get() = notifyEnabled(context) && motionDetection

    /** Seconds to keep recording after motion has cleared (0 = stop immediately). */
    val stopDelaySeconds: Int
        get() = (prefs.getString(PREF_STOP_DELAY, DEFAULT_STOP_DELAY.toString())?.toIntOrNull()
            ?: DEFAULT_STOP_DELAY).coerceIn(0, MAX_STOP_DELAY)

    /** Length of one continuous-recording clip, in minutes. */
    val segmentMinutes: Int
        get() = (prefs.getString(PREF_SEGMENT_MINUTES, DEFAULT_SEGMENT_MINUTES.toString())?.toIntOrNull()
            ?: DEFAULT_SEGMENT_MINUTES).coerceIn(MIN_SEGMENT_MINUTES, MAX_SEGMENT_MINUTES)

    /** Delete the oldest recordings once the drive reaches this usage percentage. */
    val storageLimitPercent: Int
        get() = (prefs.getString(PREF_STORAGE_LIMIT_PERCENT, DEFAULT_STORAGE_LIMIT_PERCENT.toString())?.toIntOrNull()
            ?: DEFAULT_STORAGE_LIMIT_PERCENT).coerceIn(MIN_STORAGE_LIMIT_PERCENT, MAX_STORAGE_LIMIT_PERCENT)

    @Synchronized
    fun processFrame(image: ImageProxy) {
        // Keep a colour frame for the ML gate at a low rate; motion detection itself only needs luma.
        if (analysisFramesEnabled) {
            val now = System.currentTimeMillis()
            if (now - latestFrameAtMs >= ML_FRAME_INTERVAL_MS) {
                try {
                    val crop = image.cropRect
                    val nv21 = convertYUV420toNV21(image)
                    latestFrame = AnalysisFrame(nv21, crop.width(), crop.height())
                    latestFrameAtMs = now
                } catch (_: Exception) {
                }
            }
        }
        if (!motionDetection) return
        // Never let motion analysis take the camera pipeline down with it.
        try {
            val now = System.currentTimeMillis()
            if (now - lastSampleMs < SAMPLE_INTERVAL_MS) return
            lastSampleMs = now
            val plane = image.planes[0]
            // Absolute reads: the encoders may already have moved the buffer's position this frame.
            val buf = plane.buffer
            val limit = buf.limit()
            val crop = image.cropRect
            val offset = crop.top * plane.rowStride + crop.left * plane.pixelStride
            detector.process(
                { i -> val idx = offset + i; if (idx < limit) buf.get(idx).toInt() and 0xFF else 0 },
                crop.width(), crop.height(), plane.rowStride, plane.pixelStride, now
            )
        } catch (e: Exception) {
            Log.w(TAG, "motion frame skipped: ${e.message}")
        }
    }

    /** Camera1 path: NV21 preview frames (luma is the first width*height bytes). */
    @Synchronized
    fun processNv21Frame(nv21: ByteArray, width: Int, height: Int) {
        if (analysisFramesEnabled) {
            val now = System.currentTimeMillis()
            if (now - latestFrameAtMs >= ML_FRAME_INTERVAL_MS) {
                latestFrame = AnalysisFrame(nv21.copyOf(), width, height)
                latestFrameAtMs = now
            }
        }
        if (!motionDetection) return
        try {
            val now = System.currentTimeMillis()
            if (now - lastSampleMs < SAMPLE_INTERVAL_MS) return
            lastSampleMs = now
            detector.process({ i -> nv21[i].toInt() and 0xFF }, width, height, width, 1, now)
        } catch (e: Exception) {
            Log.w(TAG, "motion frame skipped: ${e.message}")
        }
    }

    /**
     * Night mode streams still JPEGs instead of video frames. Decode a small copy and feed its
     * luma into the same detector, so motion-triggered recordings and flash keep working while
     * night mode owns the camera.
     *
     * [reportLuma] must stay false for night stills: they are post-processed and brightened, so
     * their luma is not a valid Camera AE day/night signal.
     */
    @Synchronized
    fun processJpegFrame(jpeg: ByteArray, reportLuma: Boolean = true) {
        val cameraAe = reportLuma && AutoNightMode.modeIncludesCameraAe(AutoNightMode.mode(context))
        if (!motionDetection && !cameraAe) return
        try {
            val now = System.currentTimeMillis()
            if (now - lastSampleMs < SAMPLE_INTERVAL_MS) return
            lastSampleMs = now

            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
            if (analysisFramesEnabled && now - latestFrameAtMs >= JPEG_ANALYSIS_INTERVAL_MS &&
                bounds.outWidth > 0 && bounds.outHeight > 0) {
                latestFrame = AnalysisFrame(
                    width = bounds.outWidth,
                    height = bounds.outHeight,
                    jpeg = jpeg,
                )
                latestFrameAtMs = now
            }
            var sample = 1
            while (bounds.outWidth / sample > 320 || bounds.outHeight / sample > 180) sample *= 2
            val options = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, options) ?: return
            try {
                val width = bitmap.width
                val height = bitmap.height
                if (width < MotionDetectorCore.GRID_W || height < MotionDetectorCore.GRID_H) return
                val pixels = IntArray(width * height)
                bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
                val luma = ByteArray(pixels.size)
                for (i in pixels.indices) {
                    val p = pixels[i]
                    val r = (p shr 16) and 0xFF
                    val g = (p shr 8) and 0xFF
                    val b = p and 0xFF
                    luma[i] = ((r * 77 + g * 150 + b * 29) shr 8).toByte()
                }
                if (cameraAe) {
                    var sum = 0L
                    var count = 0
                    var i = 0
                    val step = 4
                    while (i < luma.size) {
                        sum += luma[i].toInt() and 0xFF
                        count++
                        i += step
                    }
                    if (count > 0) CameraLightMeter.reportLuma(sum.toFloat() / count)
                }
                if (motionDetection) {
                    detector.process({ i -> luma[i].toInt() and 0xFF }, width, height, width, 1, now)
                }
            } finally {
                bitmap.recycle()
            }
        } catch (e: Exception) {
            Log.w(TAG, "motion JPEG frame skipped: ${e.message}")
        }
    }

    /** Clears the background and ends an active motion event (e.g. motion turned off). */
    @Synchronized
    fun reset() {
        lastSampleMs = 0L
        detector.reset()
    }

    /** Recompute whether colour frames should be retained for detection. */
    fun refreshAnalysisFrames() {
        analysisFramesEnabled = analysisFramesNeeded()
    }

    /** Apply a live setting change: re-seed after a mode switch and end an active event when off. */
    fun onSettingsChanged() {
        analysisFramesEnabled = analysisFramesNeeded()
        refreshZoneMask()
        if (!motionDetection) {
            if (sessionTracker.close()) {
                MotionSessionState.active = false
                onSession(false)
            }
            if (reportedMotion) {
                reportedMotion = false
                onMotion(false)
            }
        }
        reset()
    }
}
