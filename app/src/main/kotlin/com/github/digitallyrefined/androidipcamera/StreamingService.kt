package com.github.digitallyrefined.androidipcamera

import android.Manifest
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.usage.UsageStatsManager
import android.content.BroadcastReceiver
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.hardware.Camera
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.MediaCodecInfo
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.widget.Toast
import androidx.annotation.RequiresApi
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.graphics.scale
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import androidx.preference.PreferenceManager
import com.github.digitallyrefined.androidipcamera.helpers.*
import com.github.digitallyrefined.androidipcamera.opentunnel.LocalTlsBridge
import com.github.digitallyrefined.androidipcamera.opentunnel.OpenTunnelConfig
import com.github.digitallyrefined.androidipcamera.opentunnel.OpenTunnelController
import com.github.digitallyrefined.androidipcamera.opentunnel.OpenTunnelMigration
import com.github.digitallyrefined.androidipcamera.opentunnel.OpenTunnelStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.roundToInt

/** (success, httpStatusLine, jsonBody) */
private typealias RecordingResponse = Triple<Boolean, String, String>

/**
 * Two backends behind CaptureBackend, auto-picked by hardware level (override via api pref):
 *   CameraX (global default) — ImageAnalysis YUV -> encoder + ImageCapture full-res stills.
 *   Camera1 (LEGACY HALs)    — preview -> GL pipe -> surface encoder; true 1920×1080 + video snapshot.
 * Full-res still from the live camera is concurrent; the other camera is captured by switching and
 * back (single HAL → one camera open at a time). Resolution is user-selectable.
 */
@Suppress("DEPRECATION")
class StreamingService : LifecycleService() {
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleFallback.wrap(newBase))
    }


    private val binder = LocalBinder()
    var streamingServerHelper: StreamingServerHelper? = null
    /** Optional RTSP server (Settings > RTSP Stream) sharing the H.264 encoder with the HTTP server. */
    private var rtspServer: RtspServer? = null
    /** Optional ONVIF service (Settings > ONVIF) advertising the RTSP stream and motion events. */
    @Volatile private var onvifServer: OnvifServer? = null
    /** Guards the async ONVIF start so two settings changes cannot bind the same port twice. */
    @Volatile private var onvifStarting = false
    private var multicastLock: android.net.wifi.WifiManager.MulticastLock? = null
    /** Motion detection over the capture frames already delivered to the streaming pipeline. */
    private var motionMonitor: MotionMonitor? = null

    // Streaming encoders (initialized when server is created)
    private var h264StreamingEncoder: H264StreamingEncoder? = null
    private var mjpegStreamingEncoder: MjpegStreamingEncoder? = null
    private val encoders: List<StreamingEncoder>
        get() = listOfNotNull(h264StreamingEncoder, mjpegStreamingEncoder)

    /** A recording mode other than "off": the camera must keep delivering frames with no viewer. */
    private fun cameraAlwaysOn(): Boolean =
        !overheatPaused && motionMonitor?.cameraAlwaysOn == true

    /** Frame-difference motion detection is active in the selected recording mode. */
    private fun motionDetectionEnabled(): Boolean = motionMonitor?.motionDetection == true

    /** Motion detection is configured, even if the scheduled window is currently closed. */
    private fun motionDetectionConfigured(): Boolean =
        motionMonitor?.motionDetectionConfigured == true

    /**
     * Camera AE auto-night-mode is selected. Metering is passive: it samples whatever frames the
     * running session already produces and never starts the camera or keeps it open by itself.
     * On demand therefore releases the camera normally; Camera always on keeps it running for its
     * own reasons and Camera AE samples continuously.
     */
    private fun cameraAeSelected(): Boolean =
        AutoNightMode.modeIncludesCameraAe(AutoNightMode.mode(this))

    /** On demand releases the camera when the last consumer leaves. */
    private fun onDemandMode(): Boolean = MotionMonitor.modeFor(this) == MotionMonitor.MODE_OFF

    /**
     * An On demand camera still has a consumer, even if it is momentarily restarting. This keeps
     * the automatic torch alive across camera restarts and only drops it once the session is idle.
     */
    private fun onDemandCameraInUse(): Boolean =
        captureRunning || hasActiveClients() || currentSurfaceProvider != null ||
            snapshotInProgress || recordingNeeded

    /**
     * Camera AE and LUX read the scene the torch itself lights. While the automatic torch is on in
     * On demand, keep that session's darkness decision latched instead of letting the lit scene
     * immediately turn the torch back off.
     */
    private fun triggerLatchesTorch(mode: String): Boolean =
        AutoNightMode.modeIncludesCameraAe(mode) || AutoNightMode.modeIncludesLux(mode)

    /** Loopback TLS bridge used when the local web server speaks HTTPS and OpenTunnel forwards plain HTTP. */
    @Volatile private var openTunnelBridge: LocalTlsBridge? = null
    private val openTunnelLock = Any()

    @Volatile private var glPipe: CameraGlPipe? = null          // Camera1 H.264 GL pipe
    @Volatile private var cameraXGlPipe: CameraGlPipe? = null   // CameraX H.264 GL pipe
    @Volatile private var backend: CaptureBackend? = null   // CameraXCapture (default) or Camera1Capture (legacy)
    /** Backend whose stored controls (exposure/zoom/focus) have been applied; snapshots wait for it. */
    @Volatile private var storedControlsFor: CaptureBackend? = null
    @Volatile private var captureRunning = false
    /**
     * True while the camera is open *only* to keep the torch lit. The camera is otherwise opened on
     * demand, so without this the torch would die the moment the last viewer left — and a blanket
     * "don't release while the torch is on" guard would leak a camera session that nothing closes.
     */
    @Volatile private var cameraHeldForTorch = false
    /** True while the torch is lit through [setDeviceTorch] (CameraManager.setTorchMode) rather
     *  than the streaming camera's own session. Tracked so it can be released on shutdown — unlike
     *  session-bound torch, a setTorchMode torch survives process death. */
    @Volatile private var deviceTorchOn = false
    /** API 33+ maximum level of the flash unit, or null when unsupported/unknown. */
    @Volatile private var torchStrengthMaxLevel: Int? = null
    @Volatile private var localRecorder: LocalRecorder? = null
    /**
     * Stable encoder-to-recorder hop. It forwards to whichever recorder is current, so replacing
     * the H.264 encoder (night stills, camera restart, software fallback) cannot silently cut an
     * active continuous recording off from its frames.
     */
    private val recordFrameSink: (ByteArray, Boolean, Long) -> Unit = { bytes, isKey, pts ->
        localRecorder?.feedFrame(bytes, isKey, pts)
    }
    /**
     * Guards the [localRecorder] reference swap. [safeStopRecording] runs during camera restarts
     * without taking [recordingLock] (a start can be waiting for that restart), so assignment and
     * detach need their own short lock to avoid orphaning a freshly started recorder.
     */
    private val recorderStateLock = Any()
    /** One microphone capture shared by the RTSP audio track and local recordings. */
    private val microphoneAudio by lazy {
        MicrophoneAudio(this) { message ->
            Log.i(TAG, "Audio: $message")
            recordLog(AppLogSource.AUDIO, message)
        }
    }
    /** Shared OSD renderer, so MJPEG, the GL H.264 pipe and the CPU H.264 path agree. */
    private val osdRenderer by lazy {
        CameraOverlayRenderer(applicationContext) { currentOsdCameraName() }
    }
    /** Serializes manual and motion-triggered recording start/stop transitions. */
    private val recordingLock = Any()
    /** Pending auto-stop for a motion-triggered recording (cancelled when motion resumes). */
    @Volatile private var motionStopJob: kotlinx.coroutines.Job? = null
    /** Handoff lock between an ML result and a motion clip that is still starting. */
    private val motionTagLock = Any()
    /** Event filename tags waiting for the motion clip to start. Guarded by [motionTagLock]. */
    private var pendingEventTags: List<String> = emptyList()
    /** True while a selected video event is keeping the current event clip alive. */
    @Volatile private var eventVideoActive = false
    /** Wall-clock deadline for an audio-triggered event clip. 0 when no audio event is active. */
    @Volatile private var eventAudioUntilMs = 0L
    /** Wall-clock deadline for the last matched video class detection. */
    @Volatile private var eventVideoUntilMs = 0L
    /** Periodic video-event detector, independent of motion-session alerts. */
    private var eventDetectionJob: kotlinx.coroutines.Job? = null
    /** Ages the ONVIF motion state out on the same hold used by object events. */
    private var motionClearJob: kotlinx.coroutines.Job? = null
    private val eventInferenceBusy = AtomicBoolean(false)
    /** Software siren and its optional auto-stop timer. */
    private val siren = SirenPlayer()
    private var sirenStopJob: kotlinx.coroutines.Job? = null
    /** On-demand object-detection model and its single-flight inference worker. */
    private val objectModelStore by lazy {
        ModelStore(this, ModelStore.OBJECT_DETECTION) { MlDetectionState.objectModel = it }
    }
    private val objectDetector by lazy {
        ObjectDetectionEngine { objectModelStore.resolve() }
    }
    private val mlExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "MlObjectGate").apply { isDaemon = true }
    }
    @Volatile private var mlSessionPublished = false
    @Volatile private var mlGeneration = 0
    /** Eco idle state and its 5 s evaluator. */
    private var ecoIdleJob: kotlinx.coroutines.Job? = null
    private var ecoState = EcoIdlePolicy.State()
    /** Sound detection tap over the shared microphone and its on-demand YAMNet model. */
    private val soundModelStore by lazy {
        ModelStore(this, ModelStore.YAMNET) { MlDetectionState.soundModel = it }
    }
    private var soundMonitor: SoundMonitor? = null
    /** Segmented continuous-recording loop (null unless the continuous mode is active). */
    @Volatile private var continuousRecordingJob: kotlinx.coroutines.Job? = null
    /** Last failure surfaced by the continuous recorder, also reported by /record/status. */
    @Volatile private var lastRecordingError: String? = null
    /** Limits recording-failure notifications so a retry loop cannot spam the phone. */
    @Volatile private var lastRecordingErrorNotificationAt = 0L
    /** Re-evaluates the Scheduled recording window. */
    private var scheduledRecordingJob: kotlinx.coroutines.Job? = null
    /** Last evaluated state of the scheduled recording window. */
    @Volatile private var scheduledWindowActive = false
    /** Re-evaluates the Scheduled streaming window. */
    private var scheduledStreamingJob: kotlinx.coroutines.Job? = null
    /** Smaller encoder feeding the RTSP sub stream (/live/sub) while it has viewers. */
    @Volatile private var subEncoder: H264HardwareEncoder? = null
    /** Sub stream settings the running sub encoder was built with. */
    private var subEncoderSettings: List<Int>? = null

    /**
     * Keeps the CPU awake while a viewer is connected. Without it the device enters deep sleep
     * shortly after the screen turns off and the camera stops delivering frames.
     */
    private var streamingWakeLock: PowerManager.WakeLock? = null
    /**
     * Guards [streamingWakeLock]: viewers connect on network threads and leave on the main thread, so
     * the creation, the held check, the change and its log line must be one step for the log to match.
     */
    private val wakeLockStateLock = Any()
    /** "Keep device awake" locks, held for the whole service lifetime while the setting is on. */
    private var keepAwakeWakeLock: PowerManager.WakeLock? = null
    private var keepAwakeWifiLock: android.net.wifi.WifiManager.WifiLock? = null

    @Volatile private var frontFacing = false             // false = back camera (read across threads)
    @Volatile private var selectedCameraId: String? = null

    /**
     * True once the foreground service was started with the camera/microphone types. Android 14+
     * refuses those types when the service is started from the background, so the regular
     * foreground notification may be running without camera/microphone access until an activity
     * brings the app back to the foreground.
     */
    @Volatile private var whileInUseForegroundAllowed = false
    /** True once any foreground notification was successfully posted (with or without types). */
    @Volatile private var foregroundNotificationStarted = false

    private var currentSurfaceProvider: Preview.SurfaceProvider? = null

    /** True while a /video/snapshot request is running; lets startCamera() know frames are needed
     *  so a frame-less CameraX backend falls back to Camera1 before the capture attempt. */
    @Volatile private var snapshotInProgress = false

    /** True while /record/start is bringing the H.264 encoder up with no viewers connected. Makes
     *  startCamera() deliver frames and initialize the encoder so recording works without streaming.
     *  Cleared once localRecorder takes over (or the start fails), so the no-viewer baseline returns. */
    @Volatile private var recordingNeeded = false

    /**
     * Night mode replaces live video with a loop of night-sight stills pushed into the normal
     * MJPEG/H.264 streams. [nightModeSelected] is the persisted/automatic choice, while
     * [nightModeEnabled] is the state actually able to capture right now. A lit torch suspends the
     * selected mode without clearing it, then restores it when the flash turns off.
     */
    @Volatile private var nightModeSelected = false
    @Volatile private var nightModeEnabled = false
    @Volatile private var nightCapture: NightStillCapture? = null
    @Volatile private var nightCaptureReady = false
    @Volatile private var nightCaptureCamera: String? = null
    @Volatile private var nightCaptureSize: Size? = null
    @Volatile private var nightCaptureExposureMs: Long? = null
    @Volatile private var nightCaptureIso: Int? = null
    private var nightModeJob: kotlinx.coroutines.Job? = null
    private var nightModeGeneration = 0
    /**
     * Camera whose still-capture pipeline kept timing out. The night profile stays selected (so
     * grayscale and the camera-AE decision keep working) but frames come from the normal live
     * video session instead of a black/frozen still loop. Reset only by a process restart or a
     * different camera, so a broken still HAL is not retried on every night transition.
     */
    @Volatile private var nightVideoFallbackCamera: String? = null
    /**
     * Camera whose night profile deliberately runs on the live video stream because its CameraX
     * still path is unreliable with the Camera1 day backend. This is the normal state for
     * manual:false scene/low-light cameras on legacy hardware: the stills can be 180° off and
     * arrive at ~0.1 fps, which also starves motion detection. Cleared when the API or night
     * selection changes so a different path can be tried.
     */
    @Volatile private var nightProfileLiveVideoCamera: String? = null
    /** Polls the sun position for the auto-night-mode option; runs for the service lifetime. */
    private var autoNightModeJob: kotlinx.coroutines.Job? = null
    /** Battery-temperature safety guard; runs for the service lifetime. */
    private var overheatJob: kotlinx.coroutines.Job? = null
    /** Watches the running camera/encoder even when no viewer joins or leaves; runs for the service lifetime. */
    private var cameraWatchdogJob: kotlinx.coroutines.Job? = null
    /** Notices when the process did not run for a while; runs for the service lifetime. */
    private var processPauseJob: kotlinx.coroutines.Job? = null
    /** Last watchdog restart, so a HAL that keeps stalling cannot turn the check into a restart loop. */
    @Volatile private var lastCameraWatchdogRestartAt = 0L
    /** Last automatic-night-mode decision: true = schedule says night, null = unknown/disabled. */
    @Volatile private var autoNightScheduleOn: Boolean? = null

    /**
     * Motion-triggered flash cycle. While active the night stills and grayscale are paused, the
     * torch is held on, and the off timer runs once motion clears. When it ends, both are restored.
     */
    @Volatile private var autoFlashCycleActive = false
    private var autoFlashOffJob: kotlinx.coroutines.Job? = null
    private var autoFlashTorchJob: kotlinx.coroutines.Job? = null

    /** Continuous torch while the automatic night profile is active. */
    @Volatile private var alwaysTorchActive = false
    /** Overheat protection has paused streaming and must also hold the torch off. */
    @Volatile private var overheatPaused = false
    private var alwaysTorchJob: kotlinx.coroutines.Job? = null

    /** Latest good full-res capture per camera ("front"/"back"), with the time it was taken. */
    private data class CachedSnapshot(val jpeg: ByteArray, val atMs: Long)
    private val snapCache = ConcurrentHashMap<String, CachedSnapshot>()
    private val snapLock = Any()
    private val cameraMutex = Mutex()
    @Volatile private var pendingStartJob: kotlinx.coroutines.Job? = null
    /** The viewer check waiting to run, so a burst of viewer changes and a settings restart are decided once. */
    private var pendingViewerCheck: kotlinx.coroutines.Job? = null
    private var torchVerifyJob: kotlinx.coroutines.Job? = null
    @Volatile private var cameraCloseStartTime: Long = 0L
    /** What the running session was built for, so a viewer change restarts it only when needed. Null while stopped. */
    private var runningSession: CameraSession? = null
    /** Bumped by every settings restart request, so a start that read older settings is never reused. */
    private var settingsGeneration = 0
    @Volatile private var runningStartedAtMs = 0L
    /** Throttles Camera1 error-driven restarts so a failing HAL cannot cause a restart loop. */
    @Volatile private var lastCamera1ErrorRestartAt = 0L

    /** Serializes retention runs triggered by the hourly timer and preference changes. */
    private val retentionMutex = Mutex()

    // Held in a field: SharedPreferences only keeps a weak reference to listeners.
    private val retentionPrefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        // Covers both the web UI and the phone's settings screen, plus a new storage folder.
        if (key == RecordingsHelper.PREF_RETENTION_DAYS ||
            key == RecordingsHelper.PREF_RECORDING_STORAGE_URI) {
            lifecycleScope.launch(Dispatchers.IO) { purgeExpiredRecordings() }
        }
        if (key == KeepAwake.PREF_ENABLED) applyKeepAwake()
    }

    var onClientConnected: (() -> Unit)? = null
    var onClientDisconnected: (() -> Unit)? = null
    var onLog: ((String) -> Unit)? = null

    /** Claims the one-time MP4 finalization shared by shutdown and onDestroy(). */
    private val shutdownFinalizer = ShutdownFinalizer()

    /**
     * Power off and restart kill the process without destroying the service, which would leave
     * the open MP4 without its index. Android announces the shutdown first, so finish the clip
     * here. The saved recording mode is untouched, so recording resumes after the next boot.
     */
    private val shutdownReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != Intent.ACTION_SHUTDOWN) return
            if (shutdownFinalizer.isClaimed) return
            Log.i(TAG, "Phone is shutting down; saving the current recording")
            recordLog(AppLogSource.SERVICE, "Shutdown: saving the current recording")
            finalizeRecordingOnce()
        }
    }

    private val notificationChannelReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                intent?.action == NotificationManager.ACTION_NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED) {
                val channelId = intent.getStringExtra(NotificationManager.EXTRA_NOTIFICATION_CHANNEL_ID)
                if (channelId == CHANNEL_ID) {
                    val channel = getSystemService(NotificationManager::class.java).getNotificationChannel(CHANNEL_ID)
                    if (channel != null && channel.importance == NotificationManager.IMPORTANCE_NONE) handleStopService()
                }
            }
        }
    }

    companion object {
        private const val TAG = "StreamingService"
        private const val RETENTION_PURGE_INTERVAL_MS = 60 * 60 * 1000L
        private const val NOTIFICATION_ID = 1
        private const val CHANNEL_ID = "streaming_service_channel"
        /** Alerts when motion is seen in the always-on and motion-clip modes. */
        private const val MOTION_NOTIFICATION_ID = 2
        private const val MOTION_CHANNEL_ID = "motion_events_channel"
        private const val SOUND_NOTIFICATION_ID = 5
        /** Explains why continuous recording stopped instead of leaving the phone silently idle. */
        private const val RECORDING_NOTIFICATION_ID = 6
        private const val RECORDING_CHANNEL_ID = "recording_events_channel"
        /** At most one "recording stopped" alert in this window; the retry loop may fire often. */
        private const val RECORDING_ERROR_NOTIFY_INTERVAL_MS = 5 * 60_000L
        /** A clip receiving no encoded video for this long is stalled, even if the camera looks up. */
        private const val RECORDING_STALL_MS = 30_000L
        /** How often Record on event re-checks the newest frame for selected video classes. */
        private const val EVENT_DETECTION_INTERVAL_MS = 2_000L
        /** A matched class keeps an event clip alive for at least this long. */
        private const val EVENT_VIDEO_HOLD_MS = 5_000L
        /** Prompts for the location runtime permission when GPS night mode is selected. */
        private const val LOCATION_NOTIFICATION_ID = 4
        private const val LOCATION_CHANNEL_ID = "location_permission_channel"

        /** Removes the GPS location permission prompt after it is no longer needed. */
        fun cancelLocationPermissionNotification(context: Context) {
            try {
                context.getSystemService(NotificationManager::class.java)
                    .cancel(LOCATION_NOTIFICATION_ID)
            } catch (_: Exception) {
                // The notification service is unavailable; there is nothing to dismiss.
            }
        }
        private const val PREF_CAMERA_ID = "camera_id"
        private const val PREF_ONVIF_NAME = "onvif_name"
        private const val PREF_ONVIF_PORT = "onvif_port"
        /** "on"/"off". Already surfaced by /info.json, which until now reported a value nobody wrote. */
        private const val PREF_CAMERA_TORCH = "camera_torch"
        private const val PREF_SIREN_DURATION = "siren_duration_seconds"
        private const val PREF_TORCH_STRENGTH = "torch_strength"
        private const val PREF_ECO_IDLE = "eco_idle_enabled"
        /** Lowest FPS auto-exposure may drop to in low light ("stream_fps" stays the ceiling). */
        private const val PREF_STREAM_FPS_MIN = "stream_fps_min"
        /** Default low-light FPS floor: lets a dark scene stretch the exposure to 1/5 s. */
        private const val DEFAULT_STREAM_FPS_MIN = 5
        /** Hard cap for a single /video/snapshot pipeline run (switch + capture). */
        private const val SNAPSHOT_DEADLINE_MS = 12_000L
        /** A cached capture older than this is treated as stale and never served. */
        private const val SNAPSHOT_CACHE_MAX_AGE_MS = 5_000L
        /** "Match stream" only reuses a streamed frame that is at most this old. */
        private const val SNAPSHOT_STREAM_FRESH_MS = 3_000L
        /** CameraX grace period for its first analysis frame; if none arrives the session never
         *  configured and the service falls back to the Camera1 backend. */
        private const val CAMERAX_FRAME_GRACE_MS = 8_000L
        /** CameraX grace period for the first encoded frame from its H.264 GL surface. Some HALs
         *  release that surface shortly after providing it; if no frame arrives, an Auto start
         *  falls back to Camera1 instead of streaming from a dead surface. */
        private const val CAMERAX_SURFACE_GRACE_MS = 2_500L
        /** A viewer change waits this long, so a burst of connections or a reconnect is decided once. */
        private const val VIEWER_CHECK_DELAY_MS = 300L
        /** Grace period before an On demand camera is fully released after its last viewer leaves. */
        private const val ON_DEMAND_IDLE_RELEASE_DELAY_MS = 300L
        /** A running session with no camera frame or encoder output for this long counts as stalled. */
        private const val CAMERA_STALL_MS = 5_000L
        /** How often a running session is checked for a stall, even with no viewer churn. */
        private const val CAMERA_WATCHDOG_INTERVAL_MS = 2_000L
        /** Do not let a camera/encoder that keeps stalling turn the watchdog into a restart loop. */
        private const val CAMERA_WATCHDOG_RESTART_COOLDOWN_MS = 20_000L
        /** Longest a start waits for the previous Camera1 release (about 21 s seen) before opening anyway. */
        private const val CAMERA1_RELEASE_WAIT_MS = 30_000L
        /** A CameraX start without frames this soon after a slow Camera1 release is not counted as a miss. */
        private const val CAMERA1_SETTLE_MS = 30_000L
        /** Night stills are exposed for seconds, so restart immediately after each frame. */
        private const val NIGHT_MODE_FRAME_GAP_MS = 100L
        /** Fall back to live video after this many consecutive still-capture failures. */
        private const val NIGHT_MODE_MAX_FAILURES = 2
        /** Delay between failed night captures before retrying. */
        private const val NIGHT_MODE_RETRY_DELAY_MS = 2_000L
        /**
         * If night stills are being delivered but the H.264 encoder produces nothing for this
         * long, fall back to live video. Legacy scene-mode stills can take ~3 s each yet only
         * produce a stream frame every 10–12 s; waiting 25 s left viewers on a near-frozen feed.
         */
        private const val NIGHT_H264_STALL_MS = 10_000L
        /** CameraX scene/extensions stills below this output rate are not useful as video. */
        private const val NIGHT_CAMERA_X_MIN_FPS = 1.0
        private const val NIGHT_CAMERA_X_FPS_WINDOW_MS = 10_000L
        /** Minimum GPU denoise while the legacy live night profile is active. */
        private const val NIGHT_LIVE_DENOISE_STRENGTH = 0.65f
        /** How often to re-evaluate the sun position for automatic night mode. */
        private const val AUTO_NIGHT_POLL_MS = 30_000L
        /** Camera AE needs a faster poll to honour its 15 s entry dwell. */
        private const val AUTO_NIGHT_FAST_POLL_MS = 5_000L
        /** How often to check the optional battery-temperature streaming guard. */
        private const val OVERHEAT_POLL_MS = 30_000L
        const val ACTION_STOP_SERVICE = "com.github.digitallyrefined.androidipcamera.STOP_SERVICE"
        const val ACTION_RESTART_NOTIFICATION = "com.github.digitallyrefined.androidipcamera.RESTART_NOTIFICATION"
        const val ACTION_RESTART_SERVER = "com.github.digitallyrefined.androidipcamera.RESTART_SERVER"
        const val ACTION_START_SERVER = "com.github.digitallyrefined.androidipcamera.START_SERVER"
        const val ACTION_OPEN_TUNNEL_REGISTER = "com.github.digitallyrefined.androidipcamera.OPEN_TUNNEL_REGISTER"
        const val ACTION_OPEN_TUNNEL_CONNECT = "com.github.digitallyrefined.androidipcamera.OPEN_TUNNEL_CONNECT"
        const val ACTION_OPEN_TUNNEL_RECONNECT = "com.github.digitallyrefined.androidipcamera.OPEN_TUNNEL_RECONNECT"
        const val ACTION_OPEN_TUNNEL_DISCONNECT = "com.github.digitallyrefined.androidipcamera.OPEN_TUNNEL_DISCONNECT"
        const val ACTION_OPEN_TUNNEL_FORGET = "com.github.digitallyrefined.androidipcamera.OPEN_TUNNEL_FORGET"
    }

    inner class LocalBinder : Binder() { fun getService(): StreamingService = this@StreamingService }

    override fun onBind(intent: Intent): IBinder {
        super.onBind(intent)
        // Binding means an activity is coming to the foreground; retry the restricted FGS types
        // in case the service was restarted in the background.
        ensureForegroundTypes()
        return binder
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!foregroundNotificationStarted) return START_NOT_STICKY
        when (intent?.action) {
            ACTION_STOP_SERVICE -> { handleStopService(); return START_NOT_STICKY }
            ACTION_RESTART_NOTIFICATION ->
                if (!startForegroundService()) {
                    AppRunState.markStopped(this)
                    stopSelf()
                    return START_NOT_STICKY
                }
            ACTION_RESTART_SERVER -> if (ensureForegroundTypes()) restartServer()
            ACTION_OPEN_TUNNEL_REGISTER -> { registerOpenTunnel(); return START_STICKY }
            ACTION_OPEN_TUNNEL_CONNECT -> { connectOpenTunnel(); return START_STICKY }
            ACTION_OPEN_TUNNEL_RECONNECT -> { reconnectOpenTunnel(); return START_STICKY }
            ACTION_OPEN_TUNNEL_DISCONNECT -> { disconnectOpenTunnel(); return START_STICKY }
            ACTION_OPEN_TUNNEL_FORGET -> { forgetOpenTunnel(); return START_STICKY }
            // Cold start with no activity bound (e.g. from BootReceiver): the activity normally
            // calls startStreamingServer() after binding, so start it here instead.
            ACTION_START_SERVER -> startStreamingServer()
        }
        // A null intent means the system re-created this START_STICKY service after killing the
        // process. Nothing used to start the server in that path: onCreate() only posts the
        // notification, and no activity binds — so the service came back looking healthy
        // (foreground notification, camera available) with nothing listening on the port. The
        // HTTP listener itself needs no camera/microphone permission, so always bring it back.
        // Android 11+ may have rejected the camera/microphone types for this background restart;
        // the web UI still comes up, and ensureForegroundTypes() claims the types again when an
        // activity binds. startStreamingServer() is idempotent, so this is safe on every path.
        if (intent == null) {
            recordLog(AppLogSource.SERVICE, "Service restarted by Android after its process ended")
            startStreamingServer()
        }
        return super.onStartCommand(intent, flags, startId)
    }

    private fun handleStopService() {
        AppRunState.markStopped(this)
        sendBroadcast(Intent("com.github.digitallyrefined.androidipcamera.CLOSE_APP").setPackage(packageName))
        stopForeground(true); stopSelf()
    }

    private fun restartServer() {
        lifecycleScope.launch(Dispatchers.IO) {
            stopOpenTunnel()
            streamingServerHelper?.stopServer()
            rtspServer?.stop()
            stopOnvif()
            kotlinx.coroutines.delay(500)
            streamingServerHelper?.startStreamingServer()
            startRtspServerIfEnabled()
            startOnvifIfEnabled()
            autoConnectOpenTunnel()
        }
    }

    override fun onCreate() {
        super.onCreate()
        // Once per process: AppLog outlives a recreated service, so a second onCreate keeps the
        // history and writer it already has. The files live in the cache, so Android or the user
        // clearing the app cache also clears the saved log.
        if (!AppLog.isStarted) {
            AppLog.start(File(cacheDir, AppLog.DIRECTORY_NAME))
            recordLog(
                AppLogSource.APP,
                "App started: version ${appVersionName()}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), " +
                    "${Build.MANUFACTURER} ${Build.MODEL}, pid ${android.os.Process.myPid()}"
            )
            lifecycleScope.launch(Dispatchers.IO) { recordProcessStartDetails() }
        }
        if (!startForegroundService()) {
            Log.e(TAG, "Unable to start the foreground service; stopping")
            recordLog(AppLogSource.SERVICE, "Service could not start in the foreground; stopping")
            AppRunState.markStopped(this)
            stopSelf()
            return
        }
        AppRunState.markRunning(this)
        recordLog(
            AppLogSource.SERVICE,
            "Service started (camera and microphone foreground access: ${if (whileInUseForegroundAllowed) "allowed" else "refused"})"
        )
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        OpenTunnelMigration.preserveRootRouteForExistingTunnels(this)
        // Earlier versions kept "camera2_unusable" forever after one CameraX start without frames, which
        // pinned capable phones to Camera1. Drop it so the next frame-needing start tests CameraX again.
        if (prefs.contains(CameraXFallback.LEGACY_PREF)) prefs.edit { remove(CameraXFallback.LEGACY_PREF) }
        // Existing always-on or scheduled camera installations get the eco frame rate once, unless
        // the user already chose a value for it. This lowers the encoder load that overheats phones.
        val savedMode = MotionMonitor.modeFor(this)
        if ((savedMode == MotionMonitor.MODE_ALWAYS_ON ||
                savedMode == MotionMonitor.MODE_MOTION ||
                savedMode == MotionMonitor.MODE_CONTINUOUS ||
                savedMode == MotionMonitor.MODE_SCHEDULED) &&
            !prefs.contains(PREF_ECO_IDLE)
        ) {
            prefs.edit { putBoolean(PREF_ECO_IDLE, true) }
            recordLog(
                AppLogSource.RECORDING,
                "Camera mode enabled eco frame rate by default to reduce overheating",
            )
        }
        val savedCameraId = prefs.getString(PREF_CAMERA_ID, null)
        if (savedCameraId != null) {
            // resolveCamera maps "1:3" → the openable camera ID (e.g. "3") and correct facing
            val resolved = resolveCamera(savedCameraId)
            if (resolved != null) {
                frontFacing = resolved.first
                selectedCameraId = resolved.second
            } else {
                frontFacing = cameraIdMatchesFacing(savedCameraId, true) == true
                selectedCameraId = savedCameraId.takeIf { cameraIdMatchesFacing(it, frontFacing) == true }
            }
        } else {
            frontFacing = false
            selectedCameraId = null
        }
        nightModeSelected = NightMode.isEnabled(this)
        if (nightModeSelected && !NightMode.supports(this, camId())) {
            nightModeSelected = false
            NightMode.setEnabled(this, false)
        }
        // On demand starts every camera session in day video and lets Camera AE re-detect. Clear a
        // night state left behind by an automatic switch before the last session ended.
        if (MotionMonitor.modeFor(this) == MotionMonitor.MODE_OFF &&
            AutoNightMode.modeIncludesCameraAe(AutoNightMode.mode(this)) &&
            nightModeSelected
        ) {
            Log.i(TAG, "On demand Camera AE starts in day mode; clearing the previous night state")
            nightModeSelected = false
            NightMode.setEnabled(this, false)
        }
        if (AutoNightMode.mode(this) == AutoNightMode.MODE_CAMERA_AE &&
            NightMode.torchMode(this) == NightMode.TORCH_MODE_ALWAYS && !onDemandMode()
        ) {
            Log.w(TAG, "Camera AE and always-on torch are incompatible in always-on modes; disabling the torch")
            NightMode.setTorchMode(this, NightMode.TORCH_MODE_OFF)
        }
        CameraLightMeter.reset()
        refreshTorchStrengthMaxLevel()
        refreshFlashSuppression()
        nightModeEnabled = NightMode.isActive(this)
        PrivacyMaskState.refresh(this)
        MlDetectionState.objectModel = objectModelStore.currentState
        MlDetectionState.soundModel = soundModelStore.currentState
        ensureRecordingEventModels()
        ensureNotificationModels()
        applyGrayscaleState()
        // Retry an unknown or expired GPS position right away when the app process starts instead
        // of inheriting the previous run's backoff. A fresh 24-hour fix is kept.
        AutoNightMode.onAppLaunch(this)
        startAutoNightModeLoop()
        AutoNightMode.syncLuxMonitor(this)
        startOverheatMonitor()
        startCameraWatchdog()
        startProcessPauseCheck()
        startEcoIdleLoop()
        // ACTION_SHUTDOWN is a protected system broadcast, so no permission is needed and
        // NOT_EXPORTED keeps other apps from sending it to this receiver.
        ContextCompat.registerReceiver(this, shutdownReceiver,
            IntentFilter(Intent.ACTION_SHUTDOWN), ContextCompat.RECEIVER_NOT_EXPORTED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            registerReceiver(notificationChannelReceiver,
                IntentFilter(NotificationManager.ACTION_NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED))
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startNotificationChannelCheckFallback()
        }
        startRecordingRetention()
        applyKeepAwake()
    }

    // ---------------- recording retention (auto-purge) ----------------

    /** Purges old recordings now and then every hour while the service runs. */
    private fun startRecordingRetention() {
        PreferenceManager.getDefaultSharedPreferences(this)
            .registerOnSharedPreferenceChangeListener(retentionPrefListener)
        lifecycleScope.launch(Dispatchers.IO) {
            while (isActive) {
                purgeExpiredRecordings()
                delay(RETENTION_PURGE_INTERVAL_MS)
            }
        }
    }

    private suspend fun purgeExpiredRecordings() = retentionMutex.withLock {
        try {
            RecordingsHelper.purgeExpired(
                this,
                keepPath = { localRecorder?.currentRelativePath() },
                isPendingUpload = { path -> FtpUploadScheduler.hasPendingUpload(this, path) },
            )
        } catch (e: Exception) {
            Log.w(TAG, "Recording retention purge failed: ${e.message}")
        }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun startNotificationChannelCheckFallback() {
        lifecycleScope.launch(Dispatchers.Main) {
            while (isActive) {
                val channel = getSystemService(NotificationManager::class.java).getNotificationChannel(CHANNEL_ID)
                if (channel != null && channel.importance == NotificationManager.IMPORTANCE_NONE) { handleStopService(); break }
                kotlinx.coroutines.delay(5000)
            }
        }
    }

    /**
     * Release caches before Android kills the process. The service can run for days, so the
     * snapshot cache and the overlay/H.264 frame queues should not survive a memory warning.
     */
    @Suppress("DEPRECATION") // The RUNNING_* trim levels still arrive on older devices (< API 34).
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        DeviceMemoryHelper.updateMemoryPressure(level)
        if (level < ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) return
        snapCache.clear()
        osdRenderer.trim()
        mjpegStreamingEncoder?.onMemoryPressure(
            severe = level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL,
        )
        h264StreamingEncoder?.onMemoryPressure()
    }

    override fun onDestroy() {
        super.onDestroy()
        recordLog(AppLogSource.SERVICE, "Service destroyed")
        try { unregisterReceiver(shutdownReceiver) } catch (_: Exception) {}
        PreferenceManager.getDefaultSharedPreferences(this)
            .unregisterOnSharedPreferenceChangeListener(retentionPrefListener)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P)
            try { unregisterReceiver(notificationChannelReceiver) } catch (_: Exception) {}
        // Same claim as the shutdown broadcast: whichever path runs first closes the clip, the
        // other one only finds the recorder already detached.
        finalizeRecordingOnce()
        // The service is going away, so the torch has nothing left to keep the camera open for;
        // clearing this first stops the guard in stopCamera() from leaking the session.
        cameraHeldForTorch = false
        stopCamera()
        // A setTorchMode torch outlives the process — release it explicitly or the LED burns
        // forever after the service is stopped.
        if (deviceTorchOn) setDeviceTorch(false)
        // Plain thread: the lifecycle scope is already cancelled once the service is destroyed.
        rtspServer?.let { server -> Thread { server.stop() }.start() }
        motionMonitor?.detector?.reset()
        motionMonitor?.stop()
        soundMonitor?.stop()
        AutoNightMode.stopLuxMonitor()
        AutoNightMode.setCurrentDark(null)
        NightMode.clearGrayscaleOverride()
        NightMode.clearNightSightOverride()
        NightMode.setFlashSuppressed(false)
        setSiren(false)
        stopOnvif()
        stopOpenTunnel()
        releaseStreamingWakeLock()
        releaseKeepAwake()
        // Closing the listener here must be synchronous: lifecycleScope is already cancelled by
        // the time onDestroy() returns, so launching into it never ran. Leaving the accept loop
        // alive also kept the port bound in a process that Android may keep around after the
        // service is destroyed, which then made the next service instance fail to bind.
        streamingServerHelper?.stopServer()
    }

    /**
     * Starts (or updates) the foreground notification with camera/microphone access.
     *
     * Returns true when any foreground notification was posted. If Android rejects the claimed
     * types because the service was started in the background, a notification without those types
     * is posted instead so the process does not crash; the types are retried by
     * [ensureForegroundTypes] once an activity brings the app to the foreground. Types whose
     * runtime permission is missing are omitted by [foregroundServiceTypes], so a denied
     * microphone does not take camera access down with it.
     */
    private fun startForegroundService(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java)
                .createNotificationChannel(NotificationChannel(CHANNEL_ID, getString(R.string.notification_channel_streaming), NotificationManager.IMPORTANCE_LOW))
        }
        // The camera/microphone type constants (and the ability to claim them) arrived in API 30;
        // API 29 only has the plain two-argument startForeground().
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                startForeground(
                    NOTIFICATION_ID,
                    buildForegroundNotification(cameraActive = true),
                    foregroundServiceTypes()
                )
                markForegroundStarted(whileInUseAllowed = true)
                return true
            } catch (e: SecurityException) {
                // Expected after a background start (boot, START_STICKY restart): camera and
                // microphone are while-in-use permissions and cannot be claimed from the background.
                // It also happens when a type is requested without its runtime permission (the
                // microphone is optional in this app).
                Log.w(TAG, "Camera/microphone foreground service not allowed (${foregroundPermissions()})", e)
                recordLog(
                    AppLogSource.SERVICE,
                    "Android refused camera and microphone foreground access for this start (${foregroundPermissions()}): ${e.message}"
                )
                whileInUseForegroundAllowed = false
                return try {
                    // Android 14+ (targetSdk 34+) forbids FOREGROUND_SERVICE_TYPE_NONE and
                    // background starts of camera/microphone/location types. connectedDevice
                    // requires no while-in-use visibility (only CHANGE_WIFI_MULTICAST_STATE,
                    // which the app already holds) and keeps the HTTP/RTSP/ONVIF servers alive.
                    val fallbackType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                    } else {
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_NONE
                    }
                    startForeground(
                        NOTIFICATION_ID,
                        buildForegroundNotification(cameraActive = false),
                        fallbackType
                    )
                    markForegroundStarted(whileInUseAllowed = false)
                    true
                } catch (fallback: Exception) {
                    Log.e(TAG, "Unable to start the foreground service", fallback)
                    foregroundNotificationStarted = false
                    false
                }
            }
        }
        startForeground(NOTIFICATION_ID, buildForegroundNotification(cameraActive = true))
        markForegroundStarted(whileInUseAllowed = true)
        return true
    }

        private fun markForegroundStarted(whileInUseAllowed: Boolean) {
            whileInUseForegroundAllowed = whileInUseAllowed
            foregroundNotificationStarted = true
            // The service notification supersedes the "tap to start" prompt posted after boot,
            // and once while-in-use types are active any full-screen relaunch prompt is done.
            try { BootReceiver.cancelStartNotification(this) } catch (_: Exception) {}
            if (whileInUseAllowed) {
                try { RelaunchReceiver.cancelRelaunchNotification(this) } catch (_: Exception) {}
            }
        }

    /**
     * Retries the camera/microphone foreground service types. Safe to call repeatedly; only
     * startForeground() with the real types is attempted while the app is in the foreground.
     * [force] re-applies the types even when they are already claimed, so a location permission
     * granted later can be added without restarting the service.
     */
    fun ensureForegroundTypes(force: Boolean = false): Boolean {
        if (whileInUseForegroundAllowed && !force) return true
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            whileInUseForegroundAllowed = true
            return true
        }
        return try {
            startForeground(
                NOTIFICATION_ID,
                buildForegroundNotification(cameraActive = true),
                foregroundServiceTypes()
            )
            markForegroundStarted(whileInUseAllowed = true)
            Log.i(TAG, "Foreground service types applied: ${foregroundServiceTypes()} (${foregroundPermissions()})")
            true
        } catch (e: SecurityException) {
            Log.w(TAG, "Still not allowed to use camera/microphone in a foreground service (${foregroundPermissions()})", e)
            recordLog(
                AppLogSource.SERVICE,
                "Camera and microphone foreground access still refused (${foregroundPermissions()}): ${e.message}"
            )
            false
        }
    }

    /**
     * Re-evaluates the selected automatic night mode trigger. Called after a runtime permission
     * was granted so GPS mode can start without waiting for the next polling tick.
     */
    fun recheckAutoNightMode() {
        lifecycleScope.launch(Dispatchers.IO) { evaluateAutoNightMode() }
    }

    /**
     * The foreground types to claim. Each type is only included when the app holds its runtime
     * permission; otherwise startForeground() rejects the whole call and streaming falls back to
     * a type-less service that loses camera access in the background. Location also keeps
     * automatic night mode working while the app is in the background.
     */
    @RequiresApi(Build.VERSION_CODES.R)
    private fun foregroundServiceTypes(): Int =
        ForegroundServiceTypes.forPermissions(
            camera = allPermissionsGranted(),
            microphone = hasAudioPermission(),
            location = AutoNightMode.hasLocationPermission(this),
        )

    /** Permission state for foreground-service failure logs. */
    private fun foregroundPermissions(): String =
        "camera=${allPermissionsGranted()}, microphone=${hasAudioPermission()}, " +
            "location=${AutoNightMode.hasLocationPermission(this)}"

    private fun buildForegroundNotification(cameraActive: Boolean): Notification {
        val contentPI = PendingIntent.getActivity(this, 0,
            Intent(this, com.github.digitallyrefined.androidipcamera.activities.MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stopPI = PendingIntent.getService(this, 1,
            Intent(this, StreamingService::class.java).setAction(ACTION_STOP_SERVICE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val restartPI = PendingIntent.getService(this, 2,
            Intent(this, StreamingService::class.java).setAction(ACTION_RESTART_NOTIFICATION),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(if (cameraActive) getString(R.string.notification_camera_streaming) else getString(R.string.notification_app_name))
            .setContentText(if (cameraActive) getString(R.string.notification_camera_running) else getString(R.string.notification_tap_to_start))
            .setSmallIcon(R.drawable.ic_notification)
            .setLargeIcon(BitmapFactory.decodeResource(resources, R.mipmap.ic_launcher))
            .setContentIntent(contentPI)
            .addAction(R.drawable.ic_notification, getString(R.string.exit_app), stopPI)
            .setDeleteIntent(restartPI)
            .setOngoing(true)
            .build()
    }

    /**
     * Asks the user to grant location when GPS night mode is selected but the runtime permission
     * is missing. A service cannot show a permission dialog itself, so the notification opens
     * [com.github.digitallyrefined.androidipcamera.activities.MainActivity] with an extra that
     * requests it there. Uses its own channel so it can be hidden independently.
     */
    private fun postLocationPermissionNotification() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                getSystemService(NotificationManager::class.java).createNotificationChannel(
                    NotificationChannel(
                        LOCATION_CHANNEL_ID,
                        getString(R.string.notification_location_channel),
                        NotificationManager.IMPORTANCE_DEFAULT
                    ).apply {
                        description = getString(R.string.notification_location_description)
                    }
                )
            } catch (e: Exception) {
                Log.w(TAG, "Location permission notification channel: ${e.message}")
            }
        }
        val contentPI = PendingIntent.getActivity(this, 4,
            Intent(this, com.github.digitallyrefined.androidipcamera.activities.MainActivity::class.java).apply {
                putExtra(
                    com.github.digitallyrefined.androidipcamera.activities.MainActivity
                        .EXTRA_REQUEST_LOCATION_PERMISSION,
                    true
                )
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notification = NotificationCompat.Builder(this, LOCATION_CHANNEL_ID)
            .setContentTitle(getString(R.string.notification_location_title))
            .setContentText(getString(R.string.notification_location_text))
            .setSmallIcon(R.drawable.ic_notification)
            .setLargeIcon(BitmapFactory.decodeResource(resources, R.mipmap.ic_launcher))
            .setContentIntent(contentPI)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_RECOMMENDATION)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()
        try {
            getSystemService(NotificationManager::class.java)
                .notify(LOCATION_NOTIFICATION_ID, notification)
        } catch (e: Exception) {
            Log.w(TAG, "Location permission notification: ${e.message}")
        }
    }

    /** Start or stop the software siren, with an optional auto-stop timer. */
    private fun setSiren(on: Boolean) {
        if (on) {
            siren.start()
        } else {
            sirenStopJob?.cancel()
            sirenStopJob = null
            siren.stop()
        }
    }

    private fun armSirenAutoStop(seconds: Int) {
        sirenStopJob?.cancel()
        sirenStopJob = lifecycleScope.launch(Dispatchers.Main) {
            delay(seconds.coerceAtLeast(1) * 1000L)
            if (siren.isRunning()) setSiren(false)
        }
    }

    /**
     * Runs the detection switches for a motion session. "Notify on motion" publishes the raw
     * motion alert immediately; the People/Animals/Vehicles switches classify the newest frame and
     * alert only for the selected classes. Event-recording classes are evaluated independently of
     * the notification switches.
     */
    private fun handleDetectionSession(active: Boolean) {
        if (!active) {
            mlGeneration++
            synchronized(motionTagLock) { pendingEventTags = emptyList() }
            if (mlSessionPublished) {
                mlSessionPublished = false
                onvifServer?.setMotion(false)
            }
            return
        }
        synchronized(motionTagLock) { pendingEventTags = emptyList() }
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val eventConfig = RecordingEventConfig.read(prefs)
        val notifications = MlDetectionSettings.notifications(prefs)
        val masterEnabled = motionMonitor?.notifyOnMotion == true

        // "Notify on motion" is the raw-motion switch: it never waits for object detection.
        if (notifications.motion && masterEnabled) publishMotion()

        val eventNeeded = eventConfig.needsObjectDetection()
        val classNeeded = masterEnabled && notifications.classNotifications
        if (!eventNeeded && !classNeeded) return

        val frame = motionMonitor?.latestFrame()
        if (frame == null) {
            // No colour frame to verify. Raw motion has already notified if its switch is on;
            // without a frame there is no class to report for the per-type switches.
            return
        }
        val generation = ++mlGeneration
        objectModelStore // ensure the model store is initialised
        mlExecutor.execute {
            val result = objectDetector.classify(frame)
            if (generation != mlGeneration) return@execute
            val detections = when (result) {
                is ObjectDetectionEngine.Classification.Success -> result.detections
                ObjectDetectionEngine.Classification.Unavailable -> null
            }
            if (detections == null) return@execute

            if (eventNeeded) {
                val eventLabels = DetectionClassPolicy.filter(
                    detections,
                    MlDetectionSettings.confidence(prefs),
                    DetectionClassPolicy.classesFor(eventConfig.categories()),
                )
                handleVideoEvent(eventLabels.mapNotNull(DetectionClassPolicy::categoryFor).distinct())
            }

            if (!classNeeded) return@execute
            val labels = notifications.classLabels(
                detections,
                MlDetectionSettings.confidence(prefs),
            )
            if (labels.isEmpty()) return@execute
            MlDetectionState.lastLabels = labels
            publishDetection(labels, prefs)
        }
    }

    /**
     * Starts or tags an event clip when the selected video classes were detected. If a clip is
     * still starting, the tags wait under [motionTagLock] until [startRecording] has created it.
     */
    private fun handleVideoEvent(categories: List<RecordingEventCategory>) {
        if (categories.isEmpty()) return
        if (motionMonitor?.recordingOnMotion != true) return
        val config = RecordingEventConfig.read(this)
        if (!config.video) return
        val selected = categories.filter { config.categorySelected(it) }
        if (selected.isEmpty()) return
        val tags = selected.map { "video-${it.tag}" }
        Log.i(TAG, "Record on event: video ${selected.joinToString(",")}")
        eventVideoUntilMs = System.currentTimeMillis() + EVENT_VIDEO_HOLD_MS
        eventVideoActive = config.any && motionMonitor?.detector?.active == true
        requestEventRecording(tags)
        scheduleEventRecordingStop()
    }

    /** Starts a motion-triggered clip, or adds the tags to the clip already being recorded. */
    private fun requestEventRecording(tags: List<String>) {
        synchronized(motionTagLock) {
            val recorder = localRecorder
            if (recorder?.isRecording == true) {
                if (tags.isNotEmpty() && recorder.trigger == LocalRecorder.Trigger.MOTION) {
                    recorder.addDetectionTags(tags)
                }
                return
            }
            if (tags.isNotEmpty()) {
                pendingEventTags = (pendingEventTags + tags).distinct()
            }
        }
        lifecycleScope.launch(Dispatchers.IO) { startMotionRecordingIfNeeded() }
    }

    /** True when the scheduled window permits detection and notification output right now. */
    private fun notificationsAllowedNow(): Boolean =
        MotionMonitor.modeFor(this) != MotionMonitor.MODE_SCHEDULED ||
            ScheduledRecordingPolicy.isActive(this)

    /** Publishes raw motion state and sends the generic motion notification. */
    private fun publishMotion() {
        mlSessionPublished = true
        onvifServer?.setMotion(true)
        if (motionMonitor?.notifyOnMotion == true) notifyMotion()
    }

    /** Publishes the detected classes and sends a notification naming them. */
    private fun publishDetection(labels: List<String>, prefs: android.content.SharedPreferences) {
        onvifServer?.publishObject(labels, MlDetectionSettings.confidence(prefs))
        if (motionMonitor?.notifyOnMotion == true) notifyMotion(labels)
    }

    private fun handleSoundEvent(rms: Double, label: String?, confidence: Float) {
        // Scheduled recording pauses every notification, including sound, outside its window.
        if (!notificationsAllowedNow()) return
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val (minute, isoDay) = MotionArmingPolicy.nowMinuteAndDay()
        val armed = MotionArmingPolicy.isArmed(
            detectionEnabled = SoundDetectionSettings.enabled(prefs),
            scheduleEnabled = prefs.getBoolean(MotionMonitor.PREF_ARM_ENABLED, false),
            startMinute = MotionArmingPolicy.parseClock(
                prefs.getString(MotionMonitor.PREF_ARM_START, MotionMonitor.DEFAULT_ARM_START),
                0,
            ),
            endMinute = MotionArmingPolicy.parseClock(
                prefs.getString(MotionMonitor.PREF_ARM_END, MotionMonitor.DEFAULT_ARM_END),
                0,
            ),
            minuteOfDay = minute,
            daysMask = prefs.getInt(MotionMonitor.PREF_ARM_DAYS, MotionMonitor.DEFAULT_ARM_DAYS),
            isoDayIndex = isoDay,
        )
        if (!armed) return
        MlDetectionState.lastSoundLabel = label
        SoundDetectionState.lastLabel = label
        onvifServer?.publishSound(label, confidence.toInt(), rms.toInt())
        notifySound(label)
        handleAudioEvent(label)
    }

    /** Starts or extends a record-on-event clip for the selected audio classes. */
    private fun handleAudioEvent(label: String?) {
        if (motionMonitor?.recordingOnMotion != true) return
        val config = RecordingEventConfig.read(this)
        if (!config.audio) return
        val category = SoundEventClassPolicy.categoryFor(label)
        val tags = when {
            category != null -> {
                if (!config.any && !config.categorySelected(category)) return
                listOf("audio-${category.tag}")
            }
            config.any -> listOf("audio-sound")
            else -> return
        }
        val stopDelay = motionMonitor?.stopDelaySeconds ?: MotionMonitor.DEFAULT_STOP_DELAY
        Log.i(TAG, "Record on event: audio ${tags.joinToString(",")}")
        eventAudioUntilMs = System.currentTimeMillis() + stopDelay.coerceAtLeast(0) * 1000L
        requestEventRecording(tags)
        scheduleEventRecordingStop()
    }

    private fun notifySound(label: String?) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                getSystemService(NotificationManager::class.java).createNotificationChannel(
                    NotificationChannel(
                        MOTION_CHANNEL_ID,
                        getString(R.string.notification_motion_channel),
                        NotificationManager.IMPORTANCE_DEFAULT,
                    ),
                )
            } catch (e: Exception) {
                Log.w(TAG, "Sound notification channel: ${e.message}")
            }
        }
        val contentText = if (!label.isNullOrBlank()) {
            getString(R.string.notification_sound_labels, label)
        } else {
            getString(R.string.notification_sound_text)
        }
        val contentPI = PendingIntent.getActivity(this, 5,
            Intent(this, com.github.digitallyrefined.androidipcamera.activities.MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notification = NotificationCompat.Builder(this, MOTION_CHANNEL_ID)
            .setContentTitle(getString(R.string.notification_sound_title))
            .setContentText(contentText)
            .setSmallIcon(R.drawable.ic_notification)
            .setLargeIcon(BitmapFactory.decodeResource(resources, R.mipmap.ic_launcher))
            .setContentIntent(contentPI)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_EVENT)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()
        try {
            getSystemService(NotificationManager::class.java).notify(SOUND_NOTIFICATION_ID, notification)
        } catch (e: Exception) {
            Log.w(TAG, "Sound notification: ${e.message}")
        }
    }

    /**
     * Posts the motion alert used by the always-on and motion-clip modes. Uses its own channel so
     * it can make a sound while the ongoing streaming notification stays quiet. Skipped when the
     * user denied the notification permission.
     */
    private fun notifyMotion(labels: List<String> = emptyList()) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                getSystemService(NotificationManager::class.java).createNotificationChannel(
                    NotificationChannel(
                        MOTION_CHANNEL_ID,
                        getString(R.string.notification_motion_channel),
                        NotificationManager.IMPORTANCE_DEFAULT
                    )
                )
            } catch (e: Exception) {
                Log.w(TAG, "Motion notification channel: ${e.message}")
            }
        }
        val contentPI = PendingIntent.getActivity(this, 3,
            Intent(this, com.github.digitallyrefined.androidipcamera.activities.MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val contentText = if (labels.isNotEmpty()) {
            getString(R.string.notification_motion_labels, labels.joinToString(", "))
        } else {
            getString(R.string.notification_motion_text)
        }
        val notification = NotificationCompat.Builder(this, MOTION_CHANNEL_ID)
            .setContentTitle(getString(R.string.notification_motion_title))
            .setContentText(contentText)
            .setSmallIcon(R.drawable.ic_notification)
            .setLargeIcon(BitmapFactory.decodeResource(resources, R.mipmap.ic_launcher))
            .setContentIntent(contentPI)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_EVENT)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()
        try {
            getSystemService(NotificationManager::class.java).notify(MOTION_NOTIFICATION_ID, notification)
        } catch (e: Exception) {
            Log.w(TAG, "Motion notification: ${e.message}")
        }
    }

    // MainActivity attaches PreviewView here; camera restarts when a surface is set while streaming.
    fun setPreviewSurface(surfaceProvider: Preview.SurfaceProvider?) {
        currentSurfaceProvider = surfaceProvider
        // Recording owns the camera session: stopping or restarting the camera now would tear
        // down the encoder and finalize the file, so leave the pipeline alone until it stops.
        if (localRecorder?.isRecording == true) return
        val shouldRun = encoders.any { it.hasClients() } || currentSurfaceProvider != null || cameraAlwaysOn()
        if (shouldRun) {
            debouncedStartCamera()
        } else {
            launchMain {
                stopCameraWhenIdle()
                bridgeTorchAcrossIdle()
            }
        }
    }
    fun isCameraRunning() = captureRunning
    fun hasActiveClients() = encoders.any { it.hasClients() } || localRecorder?.isRecording == true || cameraAlwaysOn()

    /** Current camera's saved focus-lock state, for the on-phone lock button. */
    fun isFocusLocked(): Boolean {
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val id = prefs.getString(PREF_CAMERA_ID, null) ?: camId()
        val phys = id.substringAfter(':', id)
        return when {
            prefs.contains("focus_lock_$id") -> prefs.getString("focus_lock_$id", "false") == "true"
            prefs.contains("focus_lock_$phys") -> prefs.getString("focus_lock_$phys", "false") == "true"
            else -> false
        }
    }

    /**
     * On-phone focus lock toggle. It uses the same control path as the web UI, so the saved lock
     * and the current backend state stay in sync, and a snapshot or stream restart can restore it.
     */
    fun setFocusLock(enabled: Boolean) {
        handleRemoteControl("focus_lock", if (enabled) "true" else "false")
    }

    /** Returns `(currentZoom, minZoom, maxZoom)` for the active camera. */
    fun getZoomState(): Triple<Float, Float, Float> {
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val id = prefs.getString(PREF_CAMERA_ID, null) ?: camId()
        val physicalId = id.substringAfter(':', id)
        val (minZoom, maxZoom) = queryZoomRange(physicalId)
        val stored = (prefs.getString("zoom_$id", null) ?: prefs.getString("zoom_$physicalId", null))
            ?.toFloatOrNull()
        val current = (stored ?: minZoom).coerceIn(minZoom, maxZoom)
        return Triple(current, minZoom, maxZoom)
    }

    /** Updates camera zoom from the phone preview; pass [persist]=true when the gesture ends. */
    fun setZoomFromPreview(ratio: Float, persist: Boolean = true): Float {
        val (_, minZoom, maxZoom) = getZoomState()
        val clamped = if (persist) {
            (kotlin.math.round(ratio.coerceIn(minZoom, maxZoom) * 10f) / 10f).coerceIn(minZoom, maxZoom)
        } else {
            ratio.coerceIn(minZoom, maxZoom)
        }
        if (persist) {
            handleRemoteControl("zoom", String.format(Locale.US, "%.1f", clamped))
        } else {
            backend?.setZoom(clamped)
        }
        return clamped
    }

    private fun queryZoomRange(cameraId: String): Pair<Float, Float> {
        try {
            val cm = getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return 1.0f to 4.0f
            val targetId = if (cameraId in cm.cameraIdList) {
                cameraId
            } else {
                val wantFacing = if (frontFacing) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
                cm.cameraIdList.firstOrNull {
                    cm.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == wantFacing
                } ?: cm.cameraIdList.firstOrNull() ?: return 1.0f to 4.0f
            }
            val ch = cm.getCameraCharacteristics(targetId)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                ch.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.let { range ->
                    return range.lower to range.upper.coerceAtLeast(range.lower)
                }
            }
            val maxDigital = ch.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1.0f
            return 1.0f to maxDigital.coerceAtLeast(1.0f)
        } catch (_: Exception) {
            return 1.0f to 4.0f
        }
    }
    fun switchCamera() {
        selectCamera(!frontFacing, null)
        PreferenceManager.getDefaultSharedPreferences(this).edit {
            putString(PREF_CAMERA_ID, camId())
        }
        launchMain {
            awaitCameraSettled()
            if (captureRunning) debouncedStartCamera(force = true)
        }
    }

    /** Returns `(availableCameras, activeCameraId)` matching the web control panel's lens list. */
    fun getCameraOptions(): Pair<List<Pair<String, String>>, String> {
        val options = streamingServerHelper?.listCameraOptions().orEmpty()
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val activeId = prefs.getString(PREF_CAMERA_ID, null) ?: camId()
        return options to activeId
    }

    /** Switches to a specific camera lens while previewing (disabled while streaming). */
    fun selectCameraById(cameraId: String): Boolean {
        if (hasActiveClients()) return false
        handleRemoteControl("camera", cameraId)
        return true
    }

    fun getLocalIpAddress(): String {
        // A server limited to one interface should advertise that address, not whichever IPv4
        // address happens to be enumerated first.
        ListenInterface.specificIpv4(this)?.let { return it }
        try {
            NetworkInterface.getNetworkInterfaces().toList().forEach { ni ->
                ni.inetAddresses.toList().forEach { a ->
                    if (!a.isLoopbackAddress && a is Inet4Address) return a.hostAddress ?: "unknown"
                }
            }
        } catch (_: Exception) {}
        return "unknown"
    }

    // ---------------- server lifecycle (TLS cert + on-demand camera) ----------------

    fun startStreamingServer() {
        try {
            val secureStorage = SecureStorage(this)
            if (CertificateHelper.certificateExists(this)) {
                if (secureStorage.getSecureString(SecureStorage.KEY_CERT_PASSWORD, null).isNullOrEmpty()) {
                    File(filesDir, "personal_certificate.p12").let { if (it.exists()) it.delete() }
                    generateCertificateAndStart()
                } else initServer()
            } else generateCertificateAndStart()
        } catch (e: Exception) { Log.e(TAG, "start server: ${e.message}") }
    }

    private fun generateCertificateAndStart() {
        val pw = generateRandomPassword()
        lifecycleScope.launch(Dispatchers.IO) {
            val certFile = CertificateHelper.generateCertificate(this@StreamingService, pw)
            if (certFile != null) {
                if (!SecureStorage(this@StreamingService).putSecureString(SecureStorage.KEY_CERT_PASSWORD, pw)) {
                    recordLog(
                        AppLogSource.SERVICE,
                        "Secure storage unavailable: generated certificate password was not saved; server not started"
                    )
                    return@launch
                }
                PreferenceManager.getDefaultSharedPreferences(this@StreamingService).edit { remove("certificate_path") }
                kotlinx.coroutines.delay(100)
                initServer()
            } else launch(Dispatchers.Main) {
                Toast.makeText(this@StreamingService, "Failed to generate certificate", Toast.LENGTH_LONG).show()
            }
        }
    }

    // ---------------- OpenTunnel (public HTTPS URL) ----------------

    fun openTunnelStatus(): OpenTunnelStatus = OpenTunnelController.status(this)

    /** Create the tunnel identity if needed, then connect. */
    fun registerOpenTunnel() {
        lifecycleScope.launch(Dispatchers.IO) { startOpenTunnel(createIfNeeded = true) }
    }

    /** Connect an already registered identity. */
    fun connectOpenTunnel() {
        lifecycleScope.launch(Dispatchers.IO) { startOpenTunnel(createIfNeeded = false) }
    }

    /** Reconnect a live tunnel so a changed tunnel name/route takes effect immediately. */
    fun reconnectOpenTunnel() {
        lifecycleScope.launch(Dispatchers.IO) {
            if (!OpenTunnelConfig.isEnabled(this@StreamingService)) return@launch
            if (!OpenTunnelController.status(this@StreamingService).connected) return@launch
            stopOpenTunnel()
            startOpenTunnel(createIfNeeded = false)
        }
    }

    /** Drop an active tunnel while keeping the registration files and preferences. */
    fun disconnectOpenTunnel() {
        lifecycleScope.launch(Dispatchers.IO) { stopOpenTunnel() }
    }

    /** Disconnect and delete every saved OpenTunnel file (and the tunnel on the server). */
    fun forgetOpenTunnel() {
        lifecycleScope.launch(Dispatchers.IO) {
            synchronized(openTunnelLock) {
                openTunnelBridge?.stop()
                openTunnelBridge = null
            }
            OpenTunnelController.forget(this@StreamingService)
            toastOnMain("Disconnecting OpenTunnel and deleting its files…")
        }
    }

    private fun startOpenTunnel(createIfNeeded: Boolean) {
        if (!OpenTunnelConfig.isEnabled(this)) return
        val problem = OpenTunnelConfig.credentialsProblem(this)
        if (problem != null) {
            toastOnMain(problem)
            return
        }
        if (!OpenTunnelController.isAvailable) {
            toastOnMain(OpenTunnelController.unavailableReason ?: "OpenTunnel is unavailable on this build")
            return
        }

        val status = OpenTunnelController.status(this)
        if (!createIfNeeded && !status.registered) {
            toastOnMain("Register OpenTunnel first")
            return
        }
        // Already connected, or a registration/connection is already in progress.
        if (status.connected || status.busy) return

        val target = openTunnelTarget() ?: return
        if (!OpenTunnelController.start(this, target, OpenTunnelConfig.tunnelName(this))) {
            synchronized(openTunnelLock) {
                openTunnelBridge?.stop()
                openTunnelBridge = null
            }
            val failure = OpenTunnelController.status(this).error
            toastOnMain(failure ?: "Could not start OpenTunnel")
        }
    }

    /** Runs on a background dispatcher. Reconnects only when already registered. */
    private fun autoConnectOpenTunnel() {
        if (!OpenTunnelConfig.isEnabled(this)) return
        if (!OpenTunnelController.isAvailable) return
        if (OpenTunnelConfig.credentialsProblem(this) != null) return
        val status = OpenTunnelController.status(this)
        if (!status.registered || status.connected || status.busy) return
        startOpenTunnel(createIfNeeded = false)
    }

    /**
     * Builds the route target for the local web server. OpenTunnel terminates
     * the public TLS connection and forwards plain TCP, so an HTTPS local
     * server needs the loopback TLS bridge.
     */
    private fun openTunnelTarget(): String? {
        synchronized(openTunnelLock) {
            openTunnelBridge?.stop()
            openTunnelBridge = null

            val prefs = PreferenceManager.getDefaultSharedPreferences(this)
            val port = prefs.getString("server_port", null)?.toIntOrNull()?.takeIf { it in 1..65535 } ?: 4444
            val host = ListenInterface.specificIpv4(this) ?: "127.0.0.1"
            if (!TlsHelper.isEnabled(this)) return formatHostPort(host, port)

            return try {
                val bridge = LocalTlsBridge(host, port) { message ->
                    Log.i(TAG, "OpenTunnel: $message")
                }
                bridge.start()
                openTunnelBridge = bridge
                "127.0.0.1:${bridge.port}"
            } catch (e: Exception) {
                Log.e(TAG, "OpenTunnel local TLS bridge failed", e)
                toastOnMain("OpenTunnel could not reach the local HTTPS server: ${e.message}")
                null
            }
        }
    }

    private fun formatHostPort(host: String, port: Int): String =
        if (host.contains(':')) "[$host]:$port" else "$host:$port"

    private fun stopOpenTunnel() {
        OpenTunnelController.disconnect()
        synchronized(openTunnelLock) {
            openTunnelBridge?.stop()
            openTunnelBridge = null
        }
    }

    private fun toastOnMain(message: String) {
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        }
    }

    /** Keeps [message] in the app log served at /log, then passes it to the bound activity, if any. */
    private fun recordLog(source: String, message: String) {
        AppLog.record(source, message)
        onLog?.invoke(message)
    }

    private fun initServer() {
        if (streamingServerHelper == null) {
            streamingServerHelper = StreamingServerHelper(
                this,
                onLog = { Log.i(TAG, "Server: $it"); recordLog(AppLogSource.HTTP, it) },
                onClientConnected = { handleClientConnected() },
                onClientDisconnected = { handleClientDisconnected() },
                onControlCommand = { key, value, ts -> handleRemoteControl(key, value, ts) },
                onSnapshot = { id -> snapshot(id) },
                onRecordStart = { startRecording() },
                onRecordStop = { stopRecording() },
                onRecordStatus = { getRecordingStatusJson() },
                actualStreamSize = { actualStreamSize()?.let { it.width to it.height } },
                activeCaptureApi = {
                    when (val b = backend) {
                        is Camera1Capture -> "camera1"
                        is CameraXCapture -> "camerax"
                        else -> null
                    }
                },
                // Never let an /info.json request open Camera1 behind a running session: on a
                // single-HAL device that evicts the stream with Camera1 error 2. This also covers
                // always-on sessions and RTSP viewers, which the HTTP server cannot see.
                cameraBusy = { cameraMutex.isLocked || captureRunning },
                nightProfileLiveVideo = {
                    (nightModeSelected || nightModeEnabled) &&
                        (nightProfileLiveVideoCamera == camId() || nightVideoFallbackCamera == camId())
                },
                torchStrengthMaxLevel = { torchStrengthMaxLevel },
                runtimeFocus = { backend?.focusState() },
                // /control/stop must also drop RTSP viewers, which the HTTP server does not own.
                onStreamingEnabledChanged = { enabled -> if (!enabled) rtspServer?.disconnectAll() },
                liveStatus = {
                    LiveStatus(
                        cameraActive = captureRunning,
                        recording = localRecorder?.isRecording == true,
                        mode = MotionMonitor.modeFor(this),
                        rtspClients = rtspServer?.videoClientCount() ?: 0,
                    )
                }
            )
            // Initialize encoders with the streaming server helper
            h264StreamingEncoder = H264StreamingEncoder(this, streamingServerHelper!!) { Log.i(TAG, "H264: $it"); recordLog(AppLogSource.H264, it) }
                .also {
                    it.overlayRenderer = osdRenderer
                    it.setRecordFrameSink(recordFrameSink)
                }
            mjpegStreamingEncoder = MjpegStreamingEncoder(this, streamingServerHelper!!) { Log.i(TAG, "MJPEG: $it"); recordLog(AppLogSource.MJPEG, it) }
                .also { it.overlayRenderer = osdRenderer }
            motionMonitor = MotionMonitor(
                this,
                onMotion = { active ->
                    Log.i(TAG, "Motion ${if (active) "started" else "ended"}")
                    handleMotionRecording(active)
                    handleAutoFlashMotion(active)
                },
                onSession = { active ->
                    Log.i(TAG, "Motion session ${if (active) "opened" else "closed"}")
                    handleDetectionSession(active)
                },
            )
            soundMonitor = SoundMonitor(
                this,
                microphoneAudio,
                classifierFactory = { onLabel ->
                    if (SoundDetectionSettings.classification(this) ||
                        RecordingEventConfig.read(this).needsSoundClassification()) {
                        SoundClassificationEngine({ soundModelStore.resolve() }, onLabel)
                    } else {
                        null
                    }
                },
                onSound = { rms, label, confidence -> handleSoundEvent(rms, label, confidence) },
            ).also { it.start() }
            startEventDetectionLoop()
            startMotionClearLoop()
            // Drop a stored motion/always profile that the current camera mode cannot run.
            sanitizeTorchMode()
            rtspServer = RtspServer(
                AndroidRtspHost(
                    this,
                    microphoneAudio,
                    onLog = { Log.i(TAG, "RTSP: $it"); recordLog(AppLogSource.RTSP, it) },
                    clientConnected = { handleClientConnected() },
                    clientDisconnected = { handleClientDisconnected() },
                    keyFrameRequest = { stream ->
                        val sub = subEncoder
                        if (stream == RtspStream.SUB && sub != null) sub.requestKeyFrame()
                        else h264StreamingEncoder?.h264HardwareEncoder?.requestKeyFrame()
                    },
                    streamingEnabled = { streamingServerHelper?.isStreamingEnabled() != false }
                ),
                DeviceMemoryHelper.rtspSendQueueCapacity(this),
                // Same certificate as the web server; null when TLS is disabled.
                tls = { TlsHelper.serverConfig(this) }
            )
            h264StreamingEncoder?.rtspServer = rtspServer
        }
        streamingServerHelper?.startStreamingServer()
        startRtspServerIfEnabled()
        startOnvifIfEnabled()
        // An always-on recording mode keeps the camera running with no viewer, which also gives
        // Camera AE continuous telemetry. On demand starts the camera only for a real consumer.
        // Continuous mode also starts the segmented recorder; its first start brings the camera up itself.
        if (MotionMonitor.modeFor(this) == MotionMonitor.MODE_SCHEDULED) {
            startScheduledRecordingLoop()
            updateScheduledRecording()
        }
        if (ScheduledStreamingPolicy.isEnabled(this)) {
            updateScheduledStreaming()
            startScheduledStreamingLoop()
        }
        if (cameraAlwaysOn()) {
            acquireStreamingWakeLock()
            when {
                motionMonitor?.scheduledRecording == true ->
                    startContinuousRecording(LocalRecorder.Trigger.SCHEDULED)
                motionMonitor?.continuousRecording == true ->
                    startContinuousRecording()
                else -> launchMain { startCameraIfNeeded() }
            }
        }
        // Reconnect a registered tunnel whenever the app/server starts again.
        lifecycleScope.launch(Dispatchers.IO) { autoConnectOpenTunnel() }
    }

    /** Starts (or stops) the RTSP server to match the RTSP setting. ONVIF is started separately:
     *  it also runs while an always-on recording mode is selected. */
    private fun startRtspServerIfEnabled() {
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val enabled = prefs.getBoolean(RtspServer.PREF_ENABLED, false)
        if (enabled) rtspServer?.start() else rtspServer?.stop()
    }

    // ---------------- ONVIF ----------------

    private fun stopOnvif() {
        try { onvifServer?.stop() } catch (e: Exception) { Log.w(TAG, "onvif stop: ${e.message}") }
        onvifServer = null
        try { multicastLock?.takeIf { it.isHeld }?.release() } catch (_: Exception) {}
        multicastLock = null
    }

    /** ONVIF follows the shared switch plus the RTSP / always-on recording gate. */
    private fun onvifEnabled(): Boolean = OnvifConfig.isEnabled(this)

    /** Starts the ONVIF service when RTSP is enabled or an always-on recording mode needs it.
     *  It never keeps the camera open by itself: video viewers (RTSP/HTTP) and motion detection
     *  do that on demand. */
    private fun startOnvifIfEnabled() {
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        if (!onvifEnabled()) {
            stopOnvif()
            return
        }
        if (onvifServer != null || onvifStarting) return
        val rtspPort = prefPort(RtspServer.PREF_PORT, RtspServer.DEFAULT_PORT)
        val version = appVersionName()
        val onvif = OnvifServer(
            port = prefPort(PREF_ONVIF_PORT, 8000),
            host = { getLocalIpAddress() },
            info = {
                OnvifDeviceInfo(
                    manufacturer = Build.MANUFACTURER.replaceFirstChar { it.uppercase() },
                    model = Build.MODEL,
                    firmware = "AndroidIPCamera $version",
                    serial = deviceId(),
                    hardwareId = Build.DEVICE,
                    mac = pseudoMac(),
                    name = prefs.getString(PREF_ONVIF_NAME, null)?.takeIf { it.isNotBlank() } ?: Build.MODEL,
                )
            },
            stream = {
                // While streaming, report the negotiated frame size; before a viewer connects the
                // camera is idle, so fall back to the size the active capture path will request.
                val size = actualStreamSize() ?: desiredSize()
                val fps = (prefs.getString("stream_fps", "30")?.toIntOrNull() ?: 30).coerceIn(1, 60)
                val enc = StreamEncoding.encoderConfig(prefs, size.width, size.height, fps)
                val scheme = if (TlsHelper.isEnabled(this)) "rtsps" else "rtsp"
                OnvifStreamInfo(
                    rtspUrl = "$scheme://${getLocalIpAddress()}:$rtspPort${RtspServer.PATH}",
                    width = size.width, height = size.height, fps = fps,
                    bitrateKbps = enc.bitrateBps / 1000,
                    keyframeIntervalSec = enc.keyframeIntervalSec,
                    cbr = enc.bitrateMode == MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR,
                )
            },
            credentials = { onvifCredentials() },
            // Snapshots use the regular still-capture path, so they work whether or not a
            // stream is running (a snapshot opens the camera on demand and restores the stream).
            snapshot = { snapshot(camId()) },
            onLog = { Log.i(TAG, "ONVIF: $it"); recordLog(AppLogSource.ONVIF, it) },
            // Same certificate as the web server; null when TLS is disabled.
            tls = { TlsHelper.serverConfig(this) },
            bindAddress = ListenInterface.resolve(this)
        )
        try {
            multicastLock = (applicationContext.getSystemService(Context.WIFI_SERVICE) as android.net.wifi.WifiManager)
                .createMulticastLock("onvif-discovery").apply { setReferenceCounted(false); acquire() }
        } catch (e: Exception) { Log.w(TAG, "multicast lock: ${e.message}") }
        onvifStarting = true
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                onvif.start()
                // Settings may have changed while the service was binding.
                if (!onvifEnabled()) {
                    onvif.stop()
                    return@launch
                }
                onvifServer = onvif
                if (MotionSessionState.active) onvif.setMotion(true)
            } catch (e: Exception) {
                Log.e(TAG, "ONVIF start failed", e)
                recordLog(AppLogSource.ONVIF, "ONVIF failed to start: ${e.message}")
                try { multicastLock?.takeIf { it.isHeld }?.release() } catch (_: Exception) {}
                multicastLock = null
            } finally {
                onvifStarting = false
            }
        }
    }

    /**
     * ONVIF needs to tell "authentication is off" apart from "authentication is on but the stored
     * credentials are unusable": the first serves requests openly, the second must refuse them.
     */
    private fun onvifCredentials(): OnvifCredentials {
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        if (!prefs.getBoolean("enable_auth", true)) return OnvifCredentials.Disabled
        val (username, password) = streamCredentials() ?: return OnvifCredentials.NotConfigured
        return OnvifCredentials.Required(username, password)
    }

    private fun streamCredentials(): Pair<String, String>? {
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        if (!prefs.getBoolean("enable_auth", true)) return null
        val ss = SecureStorage(this)
        val u = InputValidator.validateAndSanitizeUsername(ss.getSecureString(SecureStorage.KEY_USERNAME, "") ?: "")
        val p = InputValidator.validatePassword(ss.getSecureString(SecureStorage.KEY_PASSWORD, "") ?: "")
        return if (u.isNullOrBlank() || p.isNullOrBlank()) null else u to p
    }

    private fun prefPort(key: String, def: Int): Int =
        PreferenceManager.getDefaultSharedPreferences(this).getString(key, null)?.toIntOrNull()?.takeIf { it in 1..65535 } ?: def

    private fun appVersionName(): String =
        try { packageManager.getPackageInfo(packageName, 0).versionName ?: "" } catch (_: Exception) { "" }

    /** Stable pseudo-MAC/serial from ANDROID_ID (Android hides the real Wi-Fi MAC from apps). */
    // A per-app stable ID is exactly what the ONVIF serial and the virtual MAC need; it never
    // leaves the device and is not used for advertising or analytics.
    @SuppressLint("HardwareIds")
    private fun deviceId(): String =
        android.provider.Settings.Secure.getString(contentResolver, android.provider.Settings.Secure.ANDROID_ID) ?: "0000000000000000"

    private fun pseudoMac(): String {
        val h = java.security.MessageDigest.getInstance("SHA-256").digest(deviceId().toByteArray())
        h[0] = ((h[0].toInt() and 0xFC) or 0x02).toByte()   // locally administered, unicast
        return (0 until 6).joinToString(":") { String.format(Locale.US, "%02x", h[it]) }
    }

    /** Keeps the CPU and camera pipeline running while a viewer is connected. */
    // The lock is intentionally held for the whole streaming session (not a fixed timeout):
    // releaseStreamingWakeLock() drops it when the last viewer leaves or the service stops.
    @SuppressLint("WakelockTimeout")
    private fun acquireStreamingWakeLock() {
        synchronized(wakeLockStateLock) {
            val lock = streamingWakeLock ?: run {
                val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
                powerManager.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "$packageName:streaming"
                ).apply { setReferenceCounted(false) }.also { streamingWakeLock = it }
            }
            if (!lock.isHeld) {
                lock.acquire()
                recordLog(AppLogSource.SERVICE, "Streaming wake lock acquired")
            }
        }
    }

    private fun releaseStreamingWakeLock() {
        synchronized(wakeLockStateLock) {
            streamingWakeLock?.let {
                if (it.isHeld) {
                    it.release()
                    // Without "Keep device awake" Android may freeze the app from here; a later
                    // Pause line shows whether it did. With it, its own lock keeps the CPU awake.
                    val message = if (keepAwakeWakeLock?.isHeld == true) {
                        "Streaming wake lock released; Keep device awake still holds the device awake"
                    } else {
                        "Streaming wake lock released; Android may now suspend or freeze the app"
                    }
                    recordLog(AppLogSource.SERVICE, message)
                }
            }
        }
    }

    /** Take or drop the "Keep device awake" locks to match the setting. Main thread. */
    private fun applyKeepAwake() {
        if (KeepAwake.isEnabled(this)) acquireKeepAwake() else releaseKeepAwake()
    }

    // Held until the setting is turned off or the service stops, like termux-wake-lock.
    @SuppressLint("WakelockTimeout")
    private fun acquireKeepAwake() {
        synchronized(wakeLockStateLock) {
            if (keepAwakeWakeLock?.isHeld != true) {
                try {
                    val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
                    keepAwakeWakeLock = powerManager
                        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:keep-awake")
                        .apply { setReferenceCounted(false); acquire() }
                } catch (e: Exception) {
                    Log.w(TAG, "keep-awake wake lock: ${e.message}")
                }
            }
            if (keepAwakeWifiLock?.isHeld != true) {
                try {
                    val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE)
                        as android.net.wifi.WifiManager
                    // FULL_LOW_LATENCY only applies while the screen is on and the app is in the
                    // foreground; a screen-off camera needs HIGH_PERF to keep Wi-Fi power save off.
                    @Suppress("DEPRECATION")
                    val mode = android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF
                    keepAwakeWifiLock = wifiManager.createWifiLock(mode, "$packageName:keep-awake")
                        .apply { setReferenceCounted(false); acquire() }
                } catch (e: Exception) {
                    Log.w(TAG, "keep-awake Wi-Fi lock: ${e.message}")
                }
            }
            val exempt = BatteryOptimization.isIgnoringBatteryOptimizations(this)
            recordLog(
                AppLogSource.SERVICE,
                "Keep device awake on: wake lock ${if (keepAwakeWakeLock?.isHeld == true) "held" else "missing"}, " +
                    "Wi-Fi lock ${if (keepAwakeWifiLock?.isHeld == true) "held" else "missing"}" +
                    if (exempt) "" else "; not exempt from battery optimization, so Doze may ignore it",
            )
        }
    }

    private fun releaseKeepAwake() {
        synchronized(wakeLockStateLock) {
            val wasHeld = keepAwakeWakeLock?.isHeld == true || keepAwakeWifiLock?.isHeld == true
            try { keepAwakeWakeLock?.takeIf { it.isHeld }?.release() } catch (_: Exception) {}
            try { keepAwakeWifiLock?.takeIf { it.isHeld }?.release() } catch (_: Exception) {}
            keepAwakeWakeLock = null
            keepAwakeWifiLock = null
            if (wasHeld) recordLog(AppLogSource.SERVICE, "Keep device awake off: wake and Wi-Fi locks released")
        }
    }

    /** A viewer (HTTP or RTSP) connected: make sure the camera runs in a configuration that serves it. */
    private fun handleClientConnected() {
        acquireStreamingWakeLock()
        // Let a GPS/LUX/Schedule dark decision start the torch as soon as a viewer arrives. Camera
        // AE still waits for its normal darkness dwell; the fast poll handles that.
        lifecycleScope.launch(Dispatchers.IO) { evaluateAutoNightMode() }
        launchMain {
            onClientConnected?.invoke()
            // While recording, the camera is already running and feeding the encoder; a
            // restart would finalize the recording, and new viewers pick up the existing
            // stream, so no reconfiguration is needed (the sub stream encoder needs no restart).
            if (localRecorder?.isRecording == true) {
                updateSubStream()
                return@launchMain
            }
            // Restart only when the running session cannot serve the new viewer. startCamera() decides under
            // the camera lock, so a viewer arriving during a start is checked once that start ends.
            if (captureRunning) {
                val next = cameraDemand()
                val session = runningSession
                // A second viewer of a kind already being served must not rebuild the encoder: adding it
                // to the existing broadcast is enough. This keeps other viewers from freezing for a second.
                val sameKindAlreadyServed = session != null &&
                    ((session.demand.h264Viewers && next.h264Viewers) ||
                        (session.demand.mjpegViewers && next.mjpegViewers))
                if (sameKindAlreadyServed && session.serves(next, streamFps(), camId())) {
                    Log.i(TAG, "client connected: running session already serves this viewer; no restart")
                    updateSubStream()
                    h264StreamingEncoder?.h264HardwareEncoder?.requestKeyFrame()
                    return@launchMain
                }
                scheduleViewerCheck()
            } else {
                startCamera(viewersChanged = true)
                // The camera is running now; apply a pending dark/torch decision without waiting
                // for the next poll.
                lifecycleScope.launch(Dispatchers.IO) { evaluateAutoNightMode() }
            }
        }
    }

    private fun handleClientDisconnected() {
        launchMain {
            onClientDisconnected?.invoke()
            // Recording owns the camera: stopping or restarting it now would finalize
            // the file, and remaining viewers keep their existing stream as-is.
            if (localRecorder?.isRecording == true) {
                updateSubStream()
                return@launchMain
            }
            if (!hasActiveClients()) {
                // No viewers left: the device may sleep again.
                releaseStreamingWakeLock()
                // Reload/idle: keep the LED lit across the session gap while the camera closes.
                bridgeTorchAcrossIdle()
                if (currentSurfaceProvider == null) {
                    // Let a quick reload reconnect first, then fully release the camera. Camera AE
                    // metering and automatic night mode are not consumers, so they must not keep
                    // an On demand camera warm after the last viewer leaves.
                    pendingStartJob?.cancel()
                    pendingStartJob = lifecycleScope.launch(Dispatchers.Main) {
                        kotlinx.coroutines.delay(ON_DEMAND_IDLE_RELEASE_DELAY_MS)
                        // Past its delay a start is not replaced any more: it may be opening or closing a Camera1 device
                        // on another thread. A newer request runs after it on cameraMutex instead.
                        if (pendingStartJob === coroutineContext[kotlinx.coroutines.Job]) pendingStartJob = null
                        // A viewer leaving during a Camera1 open releases the session that open ends with.
                        awaitCameraSettled()
                        stopCameraWhenIdle()
                    }
                } else {
                    debouncedStartCamera()
                }
            } else if (captureRunning) {
                scheduleViewerCheck()
            }
        }
    }

    private fun launchMain(block: suspend () -> Unit) { lifecycleScope.launch(Dispatchers.Main) { block() } }

    // ---------------- camera ----------------

    private fun allPermissionsGranted() =
        ContextCompat.checkSelfPermission(baseContext, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    /** The microphone is optional: the app streams without audio when this is denied. */
    private fun hasAudioPermission() =
        ContextCompat.checkSelfPermission(baseContext, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun camId(): String = selectedCameraId ?: if (frontFacing) "front" else "back"

    /**
     * Camera-name line in the OSD. A user-set name wins; otherwise use the selected lens
     * (e.g. "Back 3") so the burned-in text identifies the source without extra configuration.
     */
    private fun currentOsdCameraName(): String {
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val custom = CameraOsd.sanitizeName(prefs.getString(CameraOsd.PREF_CAMERA_NAME, "").orEmpty())
        if (custom.isNotEmpty()) return custom
        val facing = if (frontFacing) "Front" else "Back"
        val id = camId()
        val physical = id.substringAfter(':', "")
        return if (physical.isNotBlank()) "$facing $physical" else facing
    }

    private data class CameraToken(val logicalId: String, val physicalId: String?)

    private fun parseCameraToken(cameraId: String): CameraToken {
        val logicalId = cameraId.substringBefore(':')
        val physicalId = cameraId.substringAfter(':', "").takeIf { it.isNotBlank() }
        return CameraToken(logicalId, physicalId)
    }

    private fun cameraIdMatchesFacing(cameraId: String, front: Boolean): Boolean? = try {
        val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val token = parseCameraToken(cameraId)

        // If the logical ID is not in the camera list, it might be a physical ID
        // Try to find which logical camera it belongs to
        val actualLogicalId = if (cm.cameraIdList.contains(token.logicalId)) {
            token.logicalId
        } else {
            // Search for the logical camera that has this physical ID
            cm.cameraIdList.firstOrNull { logicalId ->
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        cm.getCameraCharacteristics(logicalId).physicalCameraIds.contains(token.logicalId)
                    } else false
                } catch (_: Throwable) { false }
            } ?: token.logicalId
        }

        if (!cm.cameraIdList.contains(actualLogicalId)) {
            null
        } else {
            val want = if (front) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
            val ch = cm.getCameraCharacteristics(actualLogicalId)
            val actualPhysicalId = if (token.physicalId != null) {
                token.physicalId
            } else if (actualLogicalId != token.logicalId) {
                // The original value was a physical ID, use it as the physical ID
                token.logicalId
            } else {
                null
            }
            // On older devices, physical IDs might be valid camera IDs themselves
            val hasPhysicalCameraIds = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                ch.physicalCameraIds.contains(actualPhysicalId)
            val physicalMatches = actualPhysicalId == null ||
                hasPhysicalCameraIds ||
                cm.cameraIdList.contains(actualPhysicalId)
            physicalMatches && ch.get(CameraCharacteristics.LENS_FACING) == want
        }
    } catch (_: Throwable) {
        null
    }

    private fun firstCameraIdForFacing(front: Boolean): String? = try {
        val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val want = if (front) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
        cm.cameraIdList.firstOrNull { cm.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == want }
    } catch (_: Exception) {
        null
    }

    private fun selectCamera(front: Boolean, cameraId: String?) {
        frontFacing = front
        selectedCameraId = cameraId
            ?.takeIf { cameraIdMatchesFacing(it, front) == true }
            ?: selectedCameraId?.takeIf { cameraIdMatchesFacing(it, front) == true }
            ?: firstCameraIdForFacing(front)
        // A fallback is per camera; switching away and back (or re-selecting night mode) should
        // test the still pipeline again instead of disabling night stills permanently.
        nightVideoFallbackCamera = null
        nightProfileLiveVideoCamera = null
    }

    private fun camera1IndexForFacing(front: Boolean): Int {
        val want = if (front) Camera.CameraInfo.CAMERA_FACING_FRONT else Camera.CameraInfo.CAMERA_FACING_BACK
        val info = Camera.CameraInfo()
        for (i in 0 until Camera.getNumberOfCameras()) { Camera.getCameraInfo(i, info); if (info.facing == want) return i }
        return 0
    }

    /** Reads the camera list from cameraserver, so it runs on the Camera1 thread. [selectedId] is read on main. */
    private fun camera1IndexForSelectedOrFacing(selectedId: String?, front: Boolean): Int {
        val selected = selectedId?.toIntOrNull()
        return if (selected != null && selected in 0 until Camera.getNumberOfCameras()) {
            selected
        } else {
            camera1IndexForFacing(front)
        }
    }

    /** Is the current camera a LEGACY Camera2 HAL? (CameraX caps low there → use Camera1 for 1080p.) */
    private fun isLegacy(): Boolean = try {
        val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val want = if (frontFacing) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
        val id = selectedCameraId
            ?.let { parseCameraToken(it).logicalId }
            ?.takeIf { it in cm.cameraIdList }
            ?: cm.cameraIdList.firstOrNull { cameraId ->
                try {
                    cm.getCameraCharacteristics(cameraId).get(CameraCharacteristics.LENS_FACING) == want
                } catch (_: Exception) {
                    false
                }
            }
            ?: cm.cameraIdList.first()
        cm.getCameraCharacteristics(id).get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL) ==
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY
    } catch (e: Exception) {
        Log.w(TAG, "isLegacy check failed, defaulting to false (camerax)", e)
        false
    }

    private fun cameraHardwareLevel(cameraId: String?): Int? = try {
        val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val want = if (frontFacing) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
        val id = cameraId
            ?.let { parseCameraToken(it).logicalId }
            ?.takeIf { it in cm.cameraIdList }
            ?: cm.cameraIdList.firstOrNull { cm.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == want }
            ?: cm.cameraIdList.firstOrNull()
        id?.let { cm.getCameraCharacteristics(it).get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL) }
    } catch (_: Exception) { null }

    /** Encoder frame for a surface path: [want] turned by the manual rotate= control, then cropped. */
    private fun surfaceEncoderSize(want: Size): Size {
        val (w, h) = CameraGlPipe.frameSize(want.width, want.height, quantizedRotation(readRotatePref()))
        val crop = readCropPref()
        if (crop != null) {
            val bounds = crop.outputSize(w, h)
            return Size(bounds.width, bounds.height)
        }
        return Size(w, h)
    }

    private fun supportsSurfaceEncoder(): Boolean {
        if (frontFacing) return false
        val level = cameraHardwareLevel(selectedCameraId) ?: return false
        return level == CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL ||
               level == CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3
    }

    /** auto | camerax | camera1. auto → Camera1 on LEGACY HALs (true 1080p), CameraX everywhere else. */
    private fun chooseApi(): String =
        when (val pref = PreferenceManager.getDefaultSharedPreferences(this).getString("capture_api", "auto") ?: "auto") {
            "camerax", "camera1" -> pref
            else -> if (isLegacy()) "camera1" else "camerax"
        }

    /** Desired stream size from the resolution pref; "auto" → preset target, otherwise the picked WxH. */
    private fun desiredSize(): Size {
        val caps = H264HardwareEncoder.caps()
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val streamRes = prefs.getString("stream_res", "auto") ?: "auto"
        val quality = prefs.getString("camera_resolution", "low") ?: "low"
        // Keep the selected aspect ratio when the encoder cannot take the full size; capping
        // width and height independently would turn e.g. 1080x1920 into a square frame.
        val (w, h) = StreamSizing.effectiveSize(streamRes, quality, caps)
        // A lens can list a size for one output path but not the one the stream actually uses.
        // Negotiate against the active path so e.g. a front camera that only exposes YUV up to
        // 720p does not silently run at 720p while the UI claims 1080p.
        val characteristics = selectedCameraCharacteristics()
        val path = CameraStreamSizing.outputPath(
            front = frontFacing,
            hardwareLevel = characteristics?.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL),
            captureApi = prefs.getString("capture_api", "auto"),
        )
        val supported = characteristics?.let { CameraStreamSizing.outputSizes(it, path) }
            ?.filter { it.first <= caps.maxW && it.second <= caps.maxH }
        val (sw, sh) = if (supported != null) StreamSizing.negotiateSize(w, h, supported) else w to h
        return Size(sw, sh)
    }

    /** The characteristics of the camera the stream is currently configured for, if it can be resolved. */
    private fun selectedCameraCharacteristics(): CameraCharacteristics? = try {
        val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val want = if (frontFacing) CameraCharacteristics.LENS_FACING_FRONT
        else CameraCharacteristics.LENS_FACING_BACK
        val id = selectedCameraId
            ?.let { parseCameraToken(it).logicalId }
            ?.takeIf { it in cm.cameraIdList }
            ?: cm.cameraIdList.firstOrNull { cameraId ->
                try {
                    cm.getCameraCharacteristics(cameraId).get(CameraCharacteristics.LENS_FACING) == want
                } catch (_: Exception) {
                    false
                }
            }
            ?: cm.cameraIdList.firstOrNull()
        id?.let { cm.getCameraCharacteristics(it) }
    } catch (_: Exception) {
        null
    }

    /**
     * The frame size the running encoder is actually producing, or null while the camera is idle.
     * Used by `/info.json` and ONVIF so status reflects the negotiated stream rather than only the
     * resolution that was requested.
     */
    private fun actualStreamSize(): Size? {
        val encoder = h264StreamingEncoder?.h264HardwareEncoder
        if (encoder != null && !encoder.isReleased) return Size(encoder.width, encoder.height)
        val runningBackend = backend
        if (!captureRunning || runningBackend == null) return null
        return Size(runningBackend.width, runningBackend.height)
    }

    private suspend fun startCameraIfNeeded() {
        awaitCameraSettled()
        if (!captureRunning) startCamera()
    }

    /**
     * Waits for a camera start or stop in flight. Camera1 opens off the main thread, so captureRunning
     * reads false until that start ends. Callers that act on captureRunning wait here, as they used to
     * wait behind the blocked main thread.
     */
    private suspend fun awaitCameraSettled() { cameraMutex.withLock {} }

    /**
     * Stops the camera if nothing needs it any more, checked again after any start in flight, so a viewer
     * that joined meanwhile keeps its stream. Returns once a Camera1 device is released too, so a device
     * torch lit next is not refused with CAMERA_IN_USE. True when the camera was stopped.
     */
    private suspend fun stopCameraWhenIdle(): Boolean {
        val stopped = cameraMutex.withLock {
            if (hasActiveClients() || currentSurfaceProvider != null ||
                snapshotInProgress || recordingNeeded || cameraHeldForTorch
            ) {
                false
            } else {
                stopCamera()
                true
            }
        }
        if (stopped) {
            Camera1Capture.awaitReleased(CAMERA1_RELEASE_WAIT_MS)
            resetOnDemandNightAutomation()
        }
        return stopped
    }

    /**
     * On demand releases the camera when the last consumer leaves. The automatic torch belongs to
     * that camera session, so turn it off here and forget a Camera AE decision; the next viewer
     * starts in day video and re-detects. Camera always on never calls this because its camera is
     * not released.
     */
    private fun resetOnDemandNightAutomation() {
        if (!onDemandMode()) return
        stopAlwaysTorch()
        val mode = AutoNightMode.mode(this)
        val cameraAe = AutoNightMode.modeIncludesCameraAe(mode)
        if (cameraAe) {
            CameraLightMeter.reset()
            autoNightScheduleOn = null
        }
        // Camera AE always re-detects on the next session. The dark torch also forces normal video,
        // so a stored night-still state must not delay the next viewer's torch-lit stream.
        val darkTorch = mode != AutoNightMode.MODE_OFF &&
            NightMode.torchMode(this) == NightMode.TORCH_MODE_ALWAYS
        if (cameraAe || darkTorch) {
            val hadOverride = NightMode.currentNightSightOverride(this) != null
            NightMode.clearNightSightOverride()
            if (nightModeSelected || hadOverride) {
                Log.i(TAG, "On demand camera released; night mode reset for the next day-mode start")
                setNightModeSelected(false)
            }
        }
    }

    /** What the viewers, recording, motion detection, a snapshot and the on-phone preview ask of the camera now. */
    private fun cameraDemand() = CameraDemand(
        h264Viewers = h264StreamingEncoder?.hasClients() == true,
        mjpegViewers = mjpegStreamingEncoder?.hasClients() == true,
        recording = recordingNeeded || localRecorder?.isRecording == true,
        motion = motionDetectionEnabled(),
        keepAlive = cameraAlwaysOn(),
        snapshot = snapshotInProgress,
        preview = currentSurfaceProvider != null,
        lightMeter = cameraAeSelected(),
    )

    /**
     * Night stills replace the video frames, so they are only captured while a viewer, local
     * recording, motion detection or a snapshot actually consumes frames. On demand with only the
     * on-phone preview attached, and Camera always on/Camera AE with no viewer, use the normal video
     * pipeline instead: the still loop would capture full-resolution photos that go nowhere.
     */
    private fun nightStillsNeeded(): Boolean =
        camId() != nightVideoFallbackCamera &&
            camId() != nightProfileLiveVideoCamera &&
            (encoders.any { it.hasClients() } ||
                localRecorder?.isRecording == true ||
                recordingNeeded ||
                motionDetectionEnabled() ||
                snapshotInProgress)

    /**
     * CameraX scene/low-light/extensions stills have no shared orientation with the Camera1
     * preview on legacy HALs. On the T8s they arrive 180° rotated and at ~0.1 fps, while the live
     * 10 fps Camera1 stream already gives good low-light sensitivity. Keep the night profile
     * (grayscale, Camera AE and torch) on that live stream instead of mixing the two pipelines.
     * Manual exposure stills use Camera2NightCapture, not CameraX, and remain enabled.
     */
    private fun nightUsesCameraXStillsOnCamera1(): Boolean {
        if (chooseApi() != "camera1") return false
        val mode = try {
            NightMode.captureMode(
                getSystemService(Context.CAMERA_SERVICE) as CameraManager,
                camId(),
            )
        } catch (_: Exception) {
            NightMode.CaptureMode.NONE
        }
        return mode == NightMode.CaptureMode.SCENE ||
            mode == NightMode.CaptureMode.LOW_LIGHT_BOOST ||
            mode == NightMode.CaptureMode.EXTENSION
    }

    /**
     * The night still loop must keep running while motion detection, recording, a snapshot or a
     * viewer needs frames. It used to check only encoders/preview, so it exited as soon as the
     * last viewer left even with motion detection on; motion events then stopped and a later
     * viewer got no frames because startCamera() reused the ready-but-idle still session.
     */
    private fun nightStillLoopNeeded(): Boolean =
        camId() != nightVideoFallbackCamera &&
            camId() != nightProfileLiveVideoCamera &&
            (nightStillsNeeded() || hasActiveClients() || currentSurfaceProvider != null)

    private fun streamFps(): Int =
        (PreferenceManager.getDefaultSharedPreferences(this).getString("stream_fps", "30")?.toIntOrNull() ?: 30).coerceIn(1, 60)

    /**
     * Lowest frame rate auto-exposure may fall to in low light. A floor equal to [streamFps] pins
     * the AE range to a single rate (the old behaviour, 1/30 s exposure cap); a lower floor lets
     * the driver trade frame rate for exposure time in a dark scene, which is what makes a dim
     * room readable instead of black. Kept at or below the main FPS so the range is always sane.
     */
    private fun streamFpsMin(): Int {
        val stored = PreferenceManager.getDefaultSharedPreferences(this)
            .getString(PREF_STREAM_FPS_MIN, DEFAULT_STREAM_FPS_MIN.toString())
            ?.toIntOrNull() ?: DEFAULT_STREAM_FPS_MIN
        return stored.coerceIn(1, streamFps())
    }

    /** Live exposure time for very dark scenes in ms, or 0 to leave exposure to the driver. */
    private fun lowLightExposureMs(): Int =
        PreferenceManager.getDefaultSharedPreferences(this).getString(LowLightExposure.PREF, null)
            ?.let(LowLightExposure::parse) ?: LowLightExposure.OFF

    private fun parseClockMinutes(value: String): Int? {
        val match = Regex("^(\\d{1,2}):(\\d{2})$").find(value.trim()) ?: return null
        val hour = match.groupValues[1].toIntOrNull() ?: return null
        val minute = match.groupValues[2].toIntOrNull() ?: return null
        if (hour !in 0..23 || minute !in 0..59) return null
        return hour * 60 + minute
    }

    /**
     * The running session drew a camera frame lately, or only just started. A viewer change restarts
     * one that stopped (camera taken by another app, cameraserver restarted), and so does
     * [startCameraWatchdog] when the stall happens without any viewer churn. That includes a session
     * whose H.264 encoder stopped while the camera kept running.
     */
    private fun cameraDelivering(): Boolean {
        val lastFrameAt = when (val b = backend) {
            is CameraXCapture -> b.lastFrameAtMs
            is Camera1Capture -> glPipe?.lastFrameAtMs ?: 0L
            else -> 0L
        }
        // A GL pipe draws every camera frame into a surface encoder, so one with no output lately has
        // stopped (codec reclaimed or failed, pipe gone). A byte-buffer encoder is fed only while H.264
        // is wanted, so for it only a failed drain counts.
        val enc = h264StreamingEncoder?.h264HardwareEncoder
        if (enc?.drainFailed == true) return false
        val encodedAt = enc?.takeIf { it.useSurface }?.lastOutputAtMs
        return CameraSession.delivering(SystemClock.elapsedRealtime(), runningStartedAtMs, CAMERA_STALL_MS, lastFrameAt, encodedAt)
    }

    /**
     * Watches a running session for a camera or encoder that stopped without any viewer churn.
     * Camera1 can stop driving its preview texture while the NV21 callback keeps feeding MJPEG and
     * snapshots; the GL pipe then waits forever and H.264 clients see no more frames. A viewer change
     * used to be the only thing that checked [cameraDelivering], so a stall with stable viewers never
     * recovered. Restart the session through the normal camera path, with a cooldown so a HAL that
     * keeps failing cannot turn this into a restart loop.
     */
    private fun startCameraWatchdog() {
        if (cameraWatchdogJob?.isActive == true) return
        cameraWatchdogJob = lifecycleScope.launch(Dispatchers.Main) {
            while (isActive) {
                kotlinx.coroutines.delay(CAMERA_WATCHDOG_INTERVAL_MS)
                try {
                    checkCameraHealth()
                } catch (e: Exception) {
                    Log.w(TAG, "Camera watchdog check failed: ${e.message}")
                }
            }
        }
    }

    /** Ticks every 5 s of awake time and logs each tick that ran late. No wake lock, no alarm: it never wakes the device. */
    private fun startProcessPauseCheck() {
        if (processPauseJob?.isActive == true) return
        // Default, not Main: a busy main thread is not a process pause.
        processPauseJob = lifecycleScope.launch(Dispatchers.Default) {
            var previousReading = currentClockReading()
            while (isActive) {
                delay(ProcessPauseCheck.TICK_INTERVAL_MS)
                val currentReading = currentClockReading()
                ProcessPauseCheck.reportablePause(previousReading, currentReading)?.let { pause ->
                    val lastRunAtText = SimpleDateFormat("HH:mm:ss", Locale.US)
                        .format(Date(System.currentTimeMillis() - pause.gapMs))
                    val line = ProcessPauseCheck.logLine(pause, lastRunAtText)
                    Log.w(TAG, line)
                    recordLog(AppLogSource.PAUSE, line)
                }
                previousReading = currentReading
            }
        }
    }

    private fun currentClockReading() = ClockReading(SystemClock.elapsedRealtime(), SystemClock.uptimeMillis())

    /**
     * Records how Android limits this process and why it ended the previous one, so a freeze or kill
     * shows up after a restart. Binder calls: run off the main thread.
     */
    private fun recordProcessStartDetails() {
        try {
            val isIgnoringBatteryOptimizations =
                getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(packageName) == true
            val backgroundRestrictedText = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                if (getSystemService(ActivityManager::class.java)?.isBackgroundRestricted == true) "yes" else "no"
            } else {
                "unknown"
            }
            val standbyBucketText = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                getSystemService(UsageStatsManager::class.java)?.appStandbyBucket?.toString() ?: "unknown"
            } else {
                "unknown"
            }
            recordLog(
                AppLogSource.APP,
                "Power: ignoring battery optimizations ${if (isIgnoringBatteryOptimizations) "yes" else "no"}, " +
                    "background restricted $backgroundRestrictedText, standby bucket $standbyBucketText"
            )
        } catch (e: Exception) {
            Log.w(TAG, "Power state unavailable: ${e.message}")
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) recordPreviousProcessExit()
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun recordPreviousProcessExit() {
        val exitInfo = try {
            getSystemService(ActivityManager::class.java)
                ?.getHistoricalProcessExitReasons(packageName, 0, 1)?.firstOrNull()
        } catch (_: Exception) {
            null
        } ?: return
        val endedAtText = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(exitInfo.timestamp))
        recordLog(
            AppLogSource.APP,
            ProcessExitReason.previousExitText(endedAtText, exitInfo.reason, exitInfo.importance, exitInfo.pid, exitInfo.description)
        )
    }

    /** Restart a running video session that stopped delivering, once the watchdog cooldown allows it. */
    private fun checkCameraHealth() {
        // Night stills own the camera without a video backend, and a torch-held session was opened
        // for nobody. Both have their own lifecycle; neither is a stalled video stream.
        if (!captureRunning || backend == null || runningSession == null) return
        if (cameraHeldForTorch || overheatPaused || snapshotInProgress) return
        if (cameraDelivering()) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastCameraWatchdogRestartAt < CAMERA_WATCHDOG_RESTART_COOLDOWN_MS) return
        lastCameraWatchdogRestartAt = now
        Log.w(
            TAG,
            "Camera watchdog: no camera frame or H.264 output for ${CAMERA_STALL_MS}ms; restarting the camera",
        )
        recordLog(AppLogSource.CAMERA, "Live stream stalled; restarting the camera")
        debouncedStartCamera(force = true)
    }

    /**
     * A viewer joined or left while the camera runs. After a short settle, which folds a burst of
     * connections into one decision, [startCamera] restarts it only if the running session cannot serve
     * the viewers then connected. A settings restart scheduled meanwhile replaces the check, since it
     * rebuilds the session for the viewers connected when it runs.
     */
    private fun scheduleViewerCheck() {
        pendingViewerCheck?.cancel()
        pendingViewerCheck = lifecycleScope.launch(Dispatchers.Main) {
            kotlinx.coroutines.delay(VIEWER_CHECK_DELAY_MS)
            val self = coroutineContext[kotlinx.coroutines.Job]
            startCamera(viewersChanged = true) { if (pendingViewerCheck === self) pendingViewerCheck = null }
        }
    }

    /**
     * Debounced camera restart. Coalesces rapid [startCamera] calls (e.g. when a settings
     * change fires both a resolution and a camera-restart broadcast) into a single restart
     * after [delayMs]. Immediate restarts (force=true) bypass the debounce.
     */
    private fun debouncedStartCamera(force: Boolean = false, delayMs: Long = 300) {
        // Remote controls call in from the server's IO threads. The pending jobs are only read and
        // replaced on main, so a start cannot be cancelled after it has claimed the camera lock.
        if (Looper.myLooper() !== Looper.getMainLooper()) {
            launchMain { debouncedStartCamera(force, delayMs) }
            return
        }
        // The running session no longer matches what was asked for. A viewer change before this start
        // runs, or after it is bypassed or replaced by the shed, rebuilds it instead of keeping it. A start
        // already running read the old settings, so it does not publish its session either.
        runningSession = null
        settingsGeneration++
        pendingViewerCheck?.cancel()
        pendingViewerCheck = null
        if (force) {
            pendingStartJob?.cancel()
            pendingStartJob = null
            launchMain { startCamera(force = true) }
            return
        }
        pendingStartJob?.cancel()
        pendingStartJob = lifecycleScope.launch(Dispatchers.Main) {
            kotlinx.coroutines.delay(delayMs)
            val self = coroutineContext[kotlinx.coroutines.Job]
            startCamera { if (pendingStartJob === self) pendingStartJob = null }
        }
    }

    /**
     * Restarts the camera for the current settings and consumers. [onLocked] runs first once the
     * camera lock is held: a delayed start clears its pending job there. Until then a newer request
     * replaces it, so settings changed during a slow start cost one restart. After that it may open or
     * close a Camera1 device on another thread, so a newer request runs after it instead.
     */
    private suspend fun startCamera(
        force: Boolean = false,
        viewersChanged: Boolean = false,
        onLocked: () -> Unit = {},
    ) = cameraMutex.withLock {
        onLocked()
        Log.i(TAG, "startCamera() called. force=$force, viewersChanged=$viewersChanged, selectedCameraId=$selectedCameraId, frontFacing=$frontFacing, currentSurfaceProvider=$currentSurfaceProvider, captureRunning=$captureRunning")
        if (!allPermissionsGranted()) {
            Log.w(TAG, "startCamera bypassed: permissions not granted")
            return@withLock
        }
        if (overheatPaused) {
            Log.i(TAG, "startCamera bypassed: overheat protection is pausing the camera")
            return@withLock
        }
        if (!whileInUseForegroundAllowed && !ensureForegroundTypes()) {
            // The service is running in connectedDevice fallback mode after a background restart
            // (e.g. MY_PACKAGE_REPLACED while the screen was locked/off). Wake the activity via
            // full-screen intent so the camera foreground type can be claimed.
            RelaunchReceiver.postRelaunchNotification(this)
        }
        if (!force && !hasActiveClients() && currentSurfaceProvider == null) {
            Log.i(TAG, "startCamera bypassed: no force, no clients, and preview surface is null")
            return@withLock
        }
        // Night mode is a still-photo loop, not a video session. It owns the camera only while
        // something actually consumes frames; a camera kept on for the on-phone preview or an
        // always-on recording mode stays on the normal video pipeline, which avoids full-resolution
        // stills that nobody receives and still provides Camera AE telemetry.
        if (nightModeEnabled) {
            if (!hasActiveClients() && currentSurfaceProvider == null) {
                stopCamera()
                resetOnDemandNightAutomation()
                return@withLock
            }
            if (nightUsesCameraXStillsOnCamera1()) {
                if (nightProfileLiveVideoCamera != camId()) {
                    nightProfileLiveVideoCamera = camId()
                    Log.i(
                        TAG,
                        "Night profile stays on live video: CameraX stills are unreliable with the Camera1 backend on ${camId()}",
                    )
                    recordLog(AppLogSource.CAMERA, "Night mode uses live video with grayscale on this device")
                }
            } else if (nightProfileLiveVideoCamera == camId()) {
                // The API or night mode changed; let a still-capable path be attempted again.
                nightProfileLiveVideoCamera = null
            }
            if (nightStillsNeeded()) {
                val wantedSize = desiredSize()
                val wantedCamera = camId()
                val wantedManual = NightMode.manualExposure(this, wantedCamera)
                val wantedExposure = wantedManual?.let { NightMode.currentExposureMs(this, wantedCamera, it) }
                val wantedIso = wantedManual?.let { NightMode.currentIso(this, wantedCamera, it) }
                if (nightCaptureReady && nightCapture != null &&
                    nightCaptureCamera == wantedCamera && nightCaptureSize == wantedSize &&
                    nightCaptureExposureMs == wantedExposure && nightCaptureIso == wantedIso
                ) {
                    // The loop stops when no consumer remains. If a viewer or motion/recording
                    // demand returns later, restart it instead of leaving the ready-but-idle
                    // still session with no frames.
                    val capture = nightCapture
                    if (capture != null && nightModeJob?.isActive != true && nightStillLoopNeeded()) {
                        startNightModeLoop(capture, nightModeGeneration)
                    }
                    h264StreamingEncoder?.h264HardwareEncoder?.requestKeyFrame()
                    return@withLock
                }
                cameraHeldForTorch = false
                stopCamera()
                // Camera1 hands its release to another thread. Opening the CameraX still
                // session before that finishes evicts the old client (Camera1 error 2) and
                // leaves the still session fragile on legacy HALs.
                h264StreamingEncoder?.awaitRelease()
                Camera1Capture.awaitReleased(CAMERA1_RELEASE_WAIT_MS)
                startNightModeCamera()
                return@withLock
            }
            // Nothing consumes night stills right now: fall through to a normal video session so
            // an always-on camera or the on-phone preview keeps its frames, and Camera AE can
            // still sample telemetry while the camera runs.
        }
        // A viewer joining or leaving restarts the camera only when the running session cannot serve the
        // viewers now connected, or has stopped delivering frames. Restarting on every connection cost a
        // close and an open each time, over 40 s on some Camera1 HALs, long enough to crash cameraserver.
        // A session the torch holds open was built for nobody, so a viewer restarts it, ending the hold.
        if (viewersChanged && captureRunning && !cameraHeldForTorch && cameraDelivering() &&
            runningSession?.serves(cameraDemand(), streamFps(), camId()) == true) {
            Log.i(TAG, "startCamera skipped: the running camera already serves the connected viewers")
            // A /live/sub viewer joining or leaving starts or stops the sub stream encoder.
            updateSubStream()
            // New HTTP H.264 viewers wait for a keyframe, which a restart used to send at once.
            h264StreamingEncoder?.h264HardwareEncoder?.requestKeyFrame()
            return@withLock
        }
        // An explicit restart must always be able to tear down the current session — even one the
        // torch is holding open. Otherwise the flag permanently neuters stopCamera(), the old
        // backend leaks (its HAL device stays claimed), and on single-HAL devices every later
        // camera open fails until process death. Restore the hold after a successful start.
        val resumeTorchHold = cameraHeldForTorch
        cameraHeldForTorch = false
        stopCamera()
        h264StreamingEncoder?.awaitRelease()
        // stopCamera() hands a Camera1 device to its own thread to close. Opening a camera before that ends
        // fails, or starves CameraX of frames and gets Camera2 blamed for it.
        if (!Camera1Capture.awaitReleased(CAMERA1_RELEASE_WAIT_MS)) {
            Log.w(TAG, "Camera1 still closing after ${CAMERA1_RELEASE_WAIT_MS}ms, starting the camera anyway")
        }
        try {
            val generation = settingsGeneration
            val want = desiredSize()
            val prefs = PreferenceManager.getDefaultSharedPreferences(this)
            // If no camera id has been resolved yet (fresh process / the UI never sent a camera
            // control), pin the facing-default to a real Camera2 id. Otherwise `camId()` falls back
            // to "back"/"front" and every per-camera pref (rotate/zoom/exposure/...) is written and
            // read under a placeholder key, while `/info.json` lensSettings looks them up by the real
            // camera id — so on page refresh those values appear reset to defaults.
            if (selectedCameraId == null) {
                firstCameraIdForFacing(frontFacing)?.let { resolved ->
                    selectedCameraId = resolved
                    prefs.edit { putString(PREF_CAMERA_ID, camId()) }
                }
            }
            val demand = cameraDemand()
            val surfaceEncoder = supportsSurfaceEncoder()
            val fps = streamFps()
            val camera = camId()
            val cameraXMissed = cameraXMissedRecently(prefs, camera)
            val api = chooseApi()
            // The on-phone preview is only wired to CameraX, so the idle/preview-only state is
            // ALWAYS CameraX — its Preview use case renders even on devices whose Camera2 session
            // never configures ImageAnalysis/ImageCapture. The backend choice only matters when
            // frames are actually needed (clients / recording / snapshot in flight): then honor the
            // API preference and a recent CameraX start without frames, which route to the Camera1 backend.
            // An explicit CameraX choice wins over the miss hold: the user asked for the
            // preview pipeline (e.g. stable focus on a LEGACY phone), and a Camera1 snapshot
            // start would reintroduce exactly the video-AF hunting they opted out of.
            val useCamera1 = demand.frames && (api == "camera1" || (api == "auto" && cameraXMissed))
            if (useCamera1) {
                if (cameraXMissed) {
                    Log.i(TAG, "CameraX recently bound without frames on this device and frames are needed, using Camera1 backend")
                }
                startCamera1Backend(want, demand)
            } else {
                startCameraXBackend(want, demand, surfaceEncoder)
                // CameraX can bind without the session ever configuring (e.g. "Unable to configure
                // camera ... TimeoutException") — no analysis frames ever arrive. Detect that and fall
                // back to the Camera1 backend so streaming and snapshots keep working on such devices.
                if (demand.frames) {
                    val framed = waitForCameraXFrame()
                    // While a Camera1 device closes, or soon after a slow close that may have taken
                    // cameraserver down with it, a start without frames says nothing about Camera2.
                    if (framed || !Camera1Capture.unsettled(CAMERA1_SETTLE_MS)) recordCameraXFrames(prefs, camera, framed)
                    if (!framed) {
                        Log.w(TAG, "CameraX bound but no frames within ${CAMERAX_FRAME_GRACE_MS}ms, falling back to Camera1")
                        stopCamera()
                        startCamera1Backend(want, demand)
                    } else if (demand.h264 && surfaceEncoder && !waitForCameraXSurfaceOutput() && cameraDemand().h264) {
                        Log.w(TAG, "CameraX H.264 surface produced no frames; ${if (api == "auto") "falling back to Camera1" else "switching H.264 to software YUV"}")
                        if (api == "auto") {
                            recordCameraXFrames(prefs, camera, false)
                            stopCamera()
                            startCamera1Backend(want, demand)
                        } else {
                            // The user explicitly chose CameraX; keep streaming through the YUV path.
                            cameraXGlPipe?.stop()
                            cameraXGlPipe = null
                            h264StreamingEncoder?.setEncoder(null)
                        }
                    }
                }
            }
            // Persist the active camera id so encoders and helpers can read per-camera prefs
            try {
                prefs.edit { putString(PREF_CAMERA_ID, camId()) }
            } catch (_: Exception) {}

            // Settings changed while this start ran (a Camera1 open can take seconds): it is not reusable.
            runningSession = if (generation == settingsGeneration) {
                CameraSession(demand, camera1 = backend is Camera1Capture, surfaceEncoder = surfaceEncoder, fps = fps, camera = camera)
            } else {
                null
            }
            runningStartedAtMs = SystemClock.elapsedRealtime()
            captureRunning = true
            // A freshly opened camera settles exposure/focus for a few seconds; keep the detector
            // from treating that as motion while still re-seeding its background.
            motionMonitor?.onCameraSessionStarted()
            // A legacy live night start has already decided to stay on Camera1; apply its FPS,
            // scene mode and GPU filters now that the backend exists.
            applyLiveNightProfile()
            encoders.forEach { it.start() }
            updateSubStream()
            // Still no viewers? The camera is open purely to keep the torch lit.
            if (resumeTorchHold && !hasActiveClients() && currentSurfaceProvider == null) {
                cameraHeldForTorch = true
            }
            // enableTorch can silently lose the race with a settling HAL; confirm it stuck.
            scheduleVerifyTorchRestored()
            // Apply stored camera-level controls (exposure/zoom/focus) to the backend.
            // CameraX binding is asynchronous; retry in a background coroutine until ready.
            lifecycleScope.launch(Dispatchers.IO) {
                var attempts = 0
                while (attempts < 40) {
                    val b = backend
                    if (b == null) break
                    try {
                        if (b.ready) {
                            launchMain { try { applyStored(b) } catch (_: Exception) {} }
                            break
                        }
                    } catch (_: Exception) {}
                    attempts++
                    try { kotlinx.coroutines.delay(200) } catch (_: Exception) { break }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "startCamera failed", e)
            recordLog(AppLogSource.CAMERA, "Camera could not start: ${e.message}")
            stopCamera()
        }
    }

    /** True once the CameraX backend has delivered an analysis frame (i.e. the session configured —
     *  some HALs bind without ever configuring, which produces no frames at all). */
    private suspend fun waitForCameraXFrame(): Boolean {
        val b = backend
        if (b !is CameraXCapture) return true
        var waited = 0L
        while (!b.hasProducedFrame && waited < CAMERAX_FRAME_GRACE_MS) {
            kotlinx.coroutines.delay(100)
            waited += 100
        }
        return b.hasProducedFrame
    }

    /**
     * Waits for the first encoded frame from the CameraX GL surface. Some HALs hand the surface
     * back to CameraX shortly after it is provided, leaving a surface-mode encoder with no input;
     * analysis frames still arrive, so [waitForCameraXFrame] cannot see that. Returns true when
     * there is no surface encoder to check (the YUV path already carries H.264).
     */
    private suspend fun waitForCameraXSurfaceOutput(): Boolean {
        val enc = h264StreamingEncoder?.h264HardwareEncoder ?: return true
        if (!enc.useSurface) return true
        var waited = 0L
        while (enc.lastOutputAtMs == 0L && waited < CAMERAX_SURFACE_GRACE_MS) {
            kotlinx.coroutines.delay(100)
            waited += 100
        }
        return enc.lastOutputAtMs > 0L
    }

    /** A frame-needing start on [camera] uses Camera1 while a recent CameraX miss holds, see [CameraXFallback]. */
    private fun cameraXMissedRecently(prefs: SharedPreferences, camera: String): Boolean = CameraXFallback.useCamera1(
        prefs.getInt(CameraXFallback.missesKey(camera), 0),
        prefs.getLong(CameraXFallback.missedAtKey(camera), 0L),
        System.currentTimeMillis()
    )

    /** Records a frame-needing CameraX start on [camera]: frames clear its misses, none adds one and restarts the hold. */
    private fun recordCameraXFrames(prefs: SharedPreferences, camera: String, framed: Boolean) {
        val missesKey = CameraXFallback.missesKey(camera)
        val missedAtKey = CameraXFallback.missedAtKey(camera)
        if (framed) {
            if (prefs.contains(missesKey)) prefs.edit { remove(missesKey); remove(missedAtKey) }
            return
        }
        val misses = prefs.getInt(missesKey, 0) + 1
        prefs.edit {
            putInt(missesKey, misses)
            putLong(missedAtKey, System.currentTimeMillis())
        }
        Log.w(TAG, "CameraX bound without frames on camera $camera ($misses in a row), frame-needing starts use Camera1 for the next ${CameraXFallback.holdMs(misses) / 60_000} min")
    }

    /** Ends the Camera1 hold on every camera, so the next frame-needing start tests CameraX again. */
    private fun forgetCameraXMisses(prefs: SharedPreferences) {
        prefs.edit {
            remove(CameraXFallback.LEGACY_PREF)
            prefs.all.keys.filter { CameraXFallback.isRecordKey(it) }.forEach { remove(it) }
        }
    }

    private suspend fun startCamera1Backend(want: Size, demand: CameraDemand) {
        // Camera1 → GL pipe → surface encoder (true 1920×1080 on legacy HALs). Opening the camera and
        // starting its preview block for seconds on some HALs (24 s seen), so both run on the Camera1 thread.
        val selectedId = selectedCameraId
        val front = frontFacing
        val cap = Camera1Capture.open(
            { camera1IndexForSelectedOrFacing(selectedId, front) },
            want.width,
            want.height,
            onError = { error ->
                val now = SystemClock.elapsedRealtime()
                if (now - lastCamera1ErrorRestartAt > 5_000) {
                    lastCamera1ErrorRestartAt = now
                    Log.w(TAG, "Camera1 error $error; restarting the camera")
                    recordLog(AppLogSource.CAMERA, "Camera1 error $error; restarting the camera")
                    launchMain {
                        kotlinx.coroutines.delay(1_000)
                        debouncedStartCamera(force = true)
                    }
                }
            },
            onFocusEvent = { message -> recordLog(AppLogSource.CAMERA, message) },
        )
        // Read on every frame, so an MJPEG viewer joining a session started for motion detection is fed too.
        // Both skip frames they have no use for (no MJPEG viewer, motion detection off).
        val onFrame = { nv21: ByteArray ->
            CameraLightMeter.reportNv21Luma(nv21, cap.chosenW, cap.chosenH)
            mjpegStreamingEncoder?.processNv21Frame(nv21, cap.chosenW, cap.chosenH)
            motionMonitor?.processNv21Frame(nv21, cap.chosenW, cap.chosenH)
            Unit
        }.takeIf { demand.nv21 }
        try {
            val pipe = newPipe(Size(cap.chosenW, cap.chosenH))
            cap.start(pipe.surfaceTexture, streamFps(), minFps = streamFpsMin(), onFrame = onFrame)
        } catch (e: Exception) {
            // Not the backend yet, so stopCamera() cannot release it. Its pipe and encoder go once the
            // preview stops.
            val pipe = glPipe
            glPipe = null
            val enc = h264StreamingEncoder?.detachEncoder()
            cap.stop(afterPreview = { pipe?.stop(); enc?.stop() })
            throw e
        }
        backend = cap
        Log.i(TAG, "stream ${camId()} api=camera1 ${cap.chosenW}x${cap.chosenH}")
    }

    private fun startCameraXBackend(want: Size, demand: CameraDemand, surfaceEncoder: Boolean) {
        // CameraX → ImageAnalysis YUV → encoders + optional Preview on the phone.
        val h264 = h264StreamingEncoder
        var h264SurfaceProvider: Preview.SurfaceProvider? = null

        if (h264 != null && demand.h264 && surfaceEncoder) {
            val prefs = PreferenceManager.getDefaultSharedPreferences(this)
            val fps = prefs.getString("stream_fps", "30")?.toIntOrNull() ?: 30
            val fpsCoerced = fps.coerceIn(1, 60)
            fun newEncoder(size: Size): H264HardwareEncoder {
                val encConfig = StreamEncoding.encoderConfig(prefs, size.width, size.height, fpsCoerced)
                return H264HardwareEncoder(
                    size.width,
                    size.height,
                    fpsCoerced,
                    encConfig.bitrateBps,
                    true, // useSurface = true
                    encConfig.keyframeIntervalSec,
                    encConfig.bitrateMode,
                ) { d, k, pts -> h264.broadcastH264(d, k, pts) }
            }

            // Encode in the picture's shape (portrait when the camera image is upright portrait).
            // If the encoder rejects the portrait size, fall back to the byte-buffer YUV path,
            // which rotates in software — never to a landscape surface frame, which would make a
            // 90°/270° stream look horizontal.
            val frame = surfaceEncoderSize(want)
            val enc = try {
                newEncoder(frame)
            } catch (e: Exception) {
                if (frame == want) throw e
                Log.w(TAG, "H.264 encoder rejected ${frame.width}x${frame.height}; falling back to software-rotated YUV: ${e.message}")
                null
            }

            if (enc != null) {
                h264.setEncoder(enc)
                streamingServerHelper?.resetH264Wait()

                // Route CameraX frames through a GL pipe so mirror can be applied
                // without restarting the camera (the pipe reads mirror on each frame).
                val pipe = CameraGlPipe(enc.inputSurface!!, enc.width, enc.height, fpsCoerced, standardBuffer = true).also {
                    it.mirror = readMirrorPref()
                    it.rotation = quantizedRotation(readRotatePref())
                    it.denoise = effectiveDenoise()
                    it.grayscale = readGrayscalePref()
                    it.crop = readCropPref()
                    it.privacyMasks = PrivacyMaskState.active
                    it.overlayRenderer = osdRenderer
                    it.start()
                    if (EcoIdleState.active) it.setTargetFps(EcoIdleState.effectiveFps)
                    cameraXGlPipe = it
                }

                h264SurfaceProvider = Preview.SurfaceProvider { request ->
                    val surface = pipe.inputSurface
                    if (surface.isValid) {
                        // Render at the resolution CameraX negotiated rather than the pipe's
                        // placeholder buffer size, so the selected resolution is what gets captured.
                        pipe.setCameraBufferSize(request.resolution.width, request.resolution.height)
                        Log.i(TAG, "Providing CameraX H.264 surface via GL pipe (${request.resolution}, mirror=${pipe.mirror})")
                        // CameraX only gets the pipe's surface. The encoder's own surface stays with the
                        // pipe, so stopCamera() can release the encoder as soon as the pipe has stopped.
                        request.provideSurface(surface, ContextCompat.getMainExecutor(this)) { result ->
                            Log.i(TAG, "CameraX H.264 surface released by CameraX (result code: ${result.resultCode})")
                        }
                    } else {
                        request.willNotProvideSurface()
                    }
                }
            } else {
                h264.setEncoder(null)
            }
        } else if (h264 != null) {
            // Fall back to YUV mode immediately (previous method)
            h264.setEncoder(null)
        }

        // A driver that rejected the mask-capable shader must not silently stream unmasked H.264.
        if (PrivacyMaskState.active.isNotEmpty() && cameraXGlPipe?.maskShaderSupported == false) {
            Log.w(TAG, "GL mask shader unavailable; switching H.264 to the software YUV path")
            h264?.setEncoder(null)
            cameraXGlPipe?.stop()
            cameraXGlPipe = null
            h264SurfaceProvider = null
        }

        val showScreenPreview = demand.screenPreview
        backend = CameraXCapture(
            this, this, frontFacing, selectedCameraId, want, streamFps(),
            if (showScreenPreview) currentSurfaceProvider else null,
            h264SurfaceProvider,
            onEncoderSurfaceFallback = {
                Log.i(TAG, "CameraX SurfaceProvider fallback triggered: switching H.264 to software YUV mode")
                h264?.setEncoder(null)
            },
            onFocusEvent = { message -> recordLog(AppLogSource.CAMERA, message) },
            minFps = streamFpsMin(),
            lowLightExposureMs = lowLightExposureMs(),
        ) { img ->
            try {
                // Motion detection reads the luma plane without disturbing the encoders' buffers.
                motionMonitor?.processFrame(img)
                cameraXGlPipe?.let { pipe ->
                    pipe.frameWidth = img.width; pipe.frameHeight = img.height
                }
                val recording = localRecorder?.isRecording == true || recordingNeeded
                val activeEncoders = encoders.filter { it.hasClients() }
                if (recording && h264StreamingEncoder != null) {
                    h264StreamingEncoder?.processFrame(img)
                    activeEncoders.filter { it != h264StreamingEncoder }.forEach { it.processFrame(img) }
                } else if (activeEncoders.isNotEmpty()) {
                    activeEncoders.forEach { it.processFrame(img) }
                }
            } catch (e: OutOfMemoryError) {
                Log.e(TAG, "ImageAnalysis OOM — dropping frame: ${e.message}")
                DeviceMemoryHelper.updateMemoryPressure(android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)
                try { System.gc() } catch (_: Exception) {}
            } finally {
                img.close()
            }
        }.also { it.start() }
        Log.i(TAG, "stream ${camId()} api=camerax")
    }

    /**
     * Keep night mode in step with civil twilight while automatic night mode is enabled. The
     * position is cached by [AutoNightMode], so most ticks are only the cheap solar calculation.
     */
    private fun startAutoNightModeLoop() {
        if (autoNightModeJob != null) return
        autoNightModeJob = lifecycleScope.launch(Dispatchers.IO) {
            while (isActive) {
                try {
                    evaluateAutoNightMode()
                } catch (e: Exception) {
                    Log.w(TAG, "Auto night mode check failed: ${e.message}")
                }
                val mode = AutoNightMode.mode(this@StreamingService)
                delay(
                    if (AutoNightMode.modeIncludesCameraAe(mode) ||
                        (onDemandMode() &&
                            NightMode.torchMode(this@StreamingService) == NightMode.TORCH_MODE_ALWAYS)
                    ) {
                        AUTO_NIGHT_FAST_POLL_MS
                    } else {
                        AUTO_NIGHT_POLL_MS
                    }
                )
            }
        }
    }

    /**
     * Battery-temperature safety guard, on by default at [OverheatProtection.DEFAULT_C] degrees.
     * Uses the same streaming gate as `/control/stop`, so the camera stops once the last viewer is
     * dropped. Streaming resumes when the battery cools by
     * [OverheatProtection.RESUME_HYSTERESIS_C] degrees, or immediately when the threshold is set
     * to [OverheatProtection.DISABLED].
     */
    /** Eco idle FPS: drop the pipeline rate when unplugged, no consumers and thermal is normal. */
    private fun startEcoIdleLoop() {
        if (ecoIdleJob != null) return
        EcoIdleState.applyFps(streamFps())
        ecoIdleJob = lifecycleScope.launch(Dispatchers.IO) {
            while (isActive) {
                try {
                    evaluateEcoIdle()
                } catch (e: Exception) {
                    Log.w(TAG, "Eco frame rate check failed: ${e.message}")
                }
                kotlinx.coroutines.delay(EcoIdlePolicy.EVALUATION_INTERVAL_MS)
            }
        }
    }

    private fun evaluateEcoIdle() {
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val enabled = prefs.getBoolean(PREF_ECO_IDLE, false)
        val recorder = localRecorder
        val continuousRecorder = recorder?.isRecording == true &&
            (recorder.trigger == LocalRecorder.Trigger.CONTINUOUS ||
                recorder.trigger == LocalRecorder.Trigger.SCHEDULED)
        val recordingActive = continuousRecorder ||
            continuousRecordingJob?.isActive == true ||
            (MotionMonitor.modeFor(this) == MotionMonitor.MODE_SCHEDULED &&
                ScheduledRecordingPolicy.isActive(this))
        // A continuous recorder deliberately runs at the eco rate when nobody is watching; only
        // live viewers, snapshots, preview and manual/motion clips need the full frame rate.
        val otherRecorder = recorder?.isRecording == true && !continuousRecorder
        val consumers = encoders.any { it.hasClients() } ||
            (rtspServer?.videoClientCount() ?: 0) > 0 ||
            otherRecorder ||
            snapshotInProgress ||
            currentSurfaceProvider != null
        val decision = EcoIdlePolicy.evaluate(
            enabled = enabled,
            charging = DeviceStatus.isCharging(this),
            hasConsumers = consumers,
            thermalNormal = DeviceStatus.thermalNormal(this),
            nowMs = System.currentTimeMillis(),
            state = ecoState,
            recordingActive = recordingActive,
        )
        ecoState = decision.nextState
        when (decision.verdict) {
            EcoIdlePolicy.Verdict.Drop -> {
                EcoIdleState.active = true
                applyEcoFps()
                Log.i(
                    TAG,
                    "Eco frame rate: pipeline dropped to ${EcoIdleState.effectiveFps} fps" +
                        (if (recordingActive) " for continuous recording" else ""),
                )
            }
            EcoIdlePolicy.Verdict.Restore -> {
                EcoIdleState.active = false
                applyEcoFps()
                Log.i(TAG, "Eco frame rate: full frame rate restored")
            }
            EcoIdlePolicy.Verdict.Hold -> {
                if (!enabled && EcoIdleState.active) {
                    EcoIdleState.active = false
                    applyEcoFps()
                }
            }
        }
    }

    private fun applyEcoFps() {
        val user = streamFps()
        EcoIdleState.applyFps(user)
        val fps = EcoIdleState.effectiveFps
        glPipe?.setTargetFps(fps)
        cameraXGlPipe?.setTargetFps(fps)
        h264StreamingEncoder?.setEcoFps(fps)
    }

    private fun startOverheatMonitor() {
        if (overheatJob != null) return
        overheatJob = lifecycleScope.launch(Dispatchers.IO) {
            var autoPaused = false
            var pausedStreaming = false
            while (isActive) {
                delay(OVERHEAT_POLL_MS)
                try {
                    val threshold = OverheatProtection.stored(this@StreamingService)
                    if (threshold == OverheatProtection.DISABLED) {
                        if (autoPaused) {
                            autoPaused = false
                            overheatPaused = false
                            if (pausedStreaming && scheduleAllowsStreaming()) {
                                streamingServerHelper?.setStreamingEnabled(true)
                            }
                            pausedStreaming = false
                            resumeAutomaticRecording()
                            recordLog(AppLogSource.SERVICE, "Overheat protection disabled; streaming and recording resumed")
                        }
                        continue
                    }
                    val temperature = DeviceStatus.temperatureC(this@StreamingService) ?: continue
                    if (!autoPaused && temperature >= threshold) {
                        val streaming = streamingServerHelper?.isStreamingEnabled() != false
                        val autoMode = motionMonitor?.cameraAlwaysOn == true
                        if (streaming || autoMode || localRecorder?.isRecording == true) {
                            autoPaused = true
                            pausedStreaming = streaming
                            overheatPaused = true
                            if (streaming) streamingServerHelper?.setStreamingEnabled(false)
                            stopAlwaysTorch()
                            endAutoFlashCycle()
                            pauseAutomaticRecording(temperature, threshold)
                            recordLog(
                                AppLogSource.SERVICE,
                                "Overheat protection: battery " +
                                    "${String.format(Locale.US, "%.1f", temperature)}°C >= ${threshold}°C; streaming and recording paused"
                            )
                        }
                    } else if (autoPaused &&
                        temperature <= threshold - OverheatProtection.RESUME_HYSTERESIS_C
                    ) {
                        autoPaused = false
                        overheatPaused = false
                        if (pausedStreaming && scheduleAllowsStreaming()) {
                            streamingServerHelper?.setStreamingEnabled(true)
                        }
                        pausedStreaming = false
                        resumeAutomaticRecording()
                        recordLog(
                            AppLogSource.SERVICE,
                            "Overheat protection: battery cooled to " +
                                "${String.format(Locale.US, "%.1f", temperature)}°C; streaming and recording resumed"
                        )
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Overheat check failed: ${e.message}")
                }
            }
        }
    }

    /**
     * Overheat time-out: stop the automatic recorder and release the camera so the phone can cool.
     * The continuous loop is cancelled on purpose; [resumeAutomaticRecording] starts it again after
     * the battery has dropped by [OverheatProtection.RESUME_HYSTERESIS_C] degrees.
     */
    private fun pauseAutomaticRecording(temperature: Double, threshold: Int) {
        val wasRecording = localRecorder?.isRecording == true
        val autoRecording = wasRecording || continuousRecordingJob?.isActive == true
        stopContinuousRecording()
        motionStopJob?.cancel()
        motionStopJob = null
        if (localRecorder?.isRecording == true) {
            try {
                stopRecordingInternal()
            } catch (e: Exception) {
                Log.w(TAG, "Overheat stop recording: ${e.message}")
            }
        }
        if (autoRecording) {
            reportRecordingProblem(
                String.format(
                    Locale.US,
                    "Overheat protection paused recording at %.1f°C (limit %d°C); it resumes after the battery cools by %d°C",
                    temperature,
                    threshold,
                    OverheatProtection.RESUME_HYSTERESIS_C,
                ),
                forceNotify = true,
            )
        }
        launchMain {
            try {
                cameraMutex.withLock {
                    if (overheatPaused) {
                        // A torch-held session ignores stopCamera(); the guard is being shut down
                        // for heat, so the hold must not keep the camera running.
                        cameraHeldForTorch = false
                        stopCamera()
                    }
                }
            } finally {
                releaseStreamingWakeLock()
            }
        }
    }

    /** Applies the current recording mode again once overheat protection releases its pause. */
    private fun resumeAutomaticRecording() {
        motionMonitor?.onSettingsChanged()
        applyRecordingMode(MotionMonitor.modeFor(this))
    }

    private fun evaluateAutoNightMode() {
        val mode = AutoNightMode.mode(this)
        val onDemand = onDemandMode()
        if (mode == AutoNightMode.MODE_OFF) {
            autoNightScheduleOn = null
            nightLensLastDark = null
            AutoNightMode.setCurrentDark(null)
            applyGrayscaleState()
            stopAlwaysTorch()
            return
        }
        if (autoFlashCycleActive) return
        // The automatic torch belongs to the On demand camera session. If that camera has stopped,
        // drop the torch before the next decision so it cannot outlive its viewers.
        if (onDemand && !onDemandCameraInUse() && alwaysTorchActive) stopAlwaysTorch()
        // Camera AE needs live camera telemetry. On demand releases the camera when idle, so wait
        // for a viewer, snapshot, recording or the on-phone preview to start it. Camera always on
        // keeps the camera running and is evaluated continuously, as before.
        if (mode == AutoNightMode.MODE_CAMERA_AE && onDemand && !onDemandCameraInUse()) {
            autoNightScheduleOn = null
            AutoNightMode.setCurrentDark(null)
            applyGrayscaleState()
            return
        }
        val camera = camId()
        if (!NightMode.supports(this, camera)) {
            autoNightScheduleOn = null
            AutoNightMode.setCurrentDark(null)
            applyGrayscaleState()
            // The night lens only needs the trigger's light/dark decision, not a Night-sight
            // pipeline. Without this, a night lens that has no still pipeline would never switch
            // back in the morning.
            if (NightLens.nightCamera(this) != null) applyNightLens(autoNightDecision(mode))
            return
        }

        // Camera AE and LUX read the scene the torch itself lights. While a torch-lit On demand
        // session is running, keep that session's darkness decision instead of letting the lit
        // scene immediately turn the torch back off. The idle reset clears it for the next viewer.
        if (onDemand && onDemandCameraInUse() && alwaysTorchActive &&
            NightMode.torchMode(this) == NightMode.TORCH_MODE_ALWAYS && triggerLatchesTorch(mode)
        ) {
            if (overheatPaused) {
                stopAlwaysTorch()
                return
            }
            autoNightScheduleOn = true
            AutoNightMode.setCurrentDark(true)
            applyGrayscaleState()
            startAlwaysTorch()
            return
        }

        val shouldBeOn = autoNightDecision(mode) ?: run {
            autoNightScheduleOn = null
            AutoNightMode.setCurrentDark(null)
            applyGrayscaleState()
            return
        }
        // A decision can be computed just as the last On demand viewer leaves. Never re-arm night
        // mode from that stale decision: the idle reset below/after the stop must win.
        if (mode == AutoNightMode.MODE_CAMERA_AE && onDemand && !onDemandCameraInUse()) {
            autoNightScheduleOn = null
            AutoNightMode.setCurrentDark(null)
            applyGrayscaleState()
            return
        }
        autoNightScheduleOn = shouldBeOn
        AutoNightMode.setCurrentDark(shouldBeOn)
        applyGrayscaleState()
        applyNightLens(shouldBeOn)
        if (overheatPaused) {
            stopAlwaysTorch()
            return
        }
        // Reconcile a day transition before releasing a torch suppression. Otherwise ending an
        // always/motion flash at dawn would briefly re-arm the night stills that auto switching is
        // about to turn off.
        if (!shouldBeOn && AutoNightMode.isSwitchingEnabled(this) && nightModeSelected) {
            setNightModeSelected(false)
        }
        // In On demand the torch only runs while the camera session is active. Camera always on
        // keeps its camera running, so the torch still follows the whole dark period there.
        val cameraActive = !onDemand || onDemandCameraInUse()
        if (NightMode.torchMode(this) == NightMode.TORCH_MODE_ALWAYS && shouldBeOn && cameraActive) {
            startAlwaysTorch()
        } else {
            stopAlwaysTorch()
        }
        // On demand with the dark torch selected: wait for a camera session instead of turning on
        // night stills first. The next viewer starts normal video and the torch lit by the loop.
        if (NightMode.torchMode(this) == NightMode.TORCH_MODE_ALWAYS && onDemand && shouldBeOn) return
        if (!AutoNightMode.isSwitchingEnabled(this)) return
        if (shouldBeOn == nightModeSelected) return
        Log.i(TAG, "Auto night mode ($mode): turning night mode ${if (shouldBeOn) "on" else "off"}")
        setNightModeSelected(shouldBeOn)
    }

    /**
     * The automatic trigger's light/dark decision for [mode] (true = dark), or null while the
     * trigger has no usable input yet (no location fix, no light reading, no camera telemetry).
     */
    private fun autoNightDecision(mode: String): Boolean? {
        val gpsNight = if (AutoNightMode.modeIncludesGps(mode)) {
            val location = AutoNightMode.resolveLocation(this)
            if (location == null) {
                Log.d(TAG, "Auto night mode ($mode) is waiting for a location fix")
                null
            } else {
                AutoNightMode.isNight(
                    System.currentTimeMillis(),
                    location.latitude,
                    location.longitude,
                    AutoNightMode.offsetMinutes(this),
                )
            }
        } else {
            null
        }

        val luxNight = if (AutoNightMode.modeIncludesLux(mode)) {
            val lux = AutoNightMode.readLux(this)
            if (lux == null) {
                Log.d(TAG, "Auto night mode ($mode) is waiting for a light sensor reading")
                null
            } else {
                lux < AutoNightMode.luxThreshold(this)
            }
        } else {
            null
        }

        val now = System.currentTimeMillis()
        return when (mode) {
            AutoNightMode.MODE_SCHEDULE -> AutoNightMode.scheduleNight(
                now,
                AutoNightMode.scheduleStartMinutes(this),
                AutoNightMode.scheduleEndMinutes(this),
            )
            AutoNightMode.MODE_CAMERA_AE -> CameraLightMeter.decide(
                AutoNightMode.cameraAeThreshold(this),
                now,
                AutoNightMode.cameraAeExitLuma(this),
            )
            else -> AutoNightMode.shouldBeNight(mode, gpsNight, luxNight)
        }
    }

    /** Last light/dark decision the night lens acted on; it switches only on transitions. */
    @Volatile
    private var nightLensLastDark: Boolean? = null

    /**
     * Switches to the configured night lens when the trigger turns dark and back to the previous
     * lens when it turns light. Acting only on transitions keeps a lens picked by hand during the
     * night until the next transition.
     */
    private fun applyNightLens(dark: Boolean?) {
        if (dark == null || nightLensLastDark == dark) return
        nightLensLastDark = dark
        val nightCamera = NightLens.nightCamera(this) ?: return
        val current = PreferenceManager.getDefaultSharedPreferences(this)
            .getString(PREF_CAMERA_ID, null) ?: camId()
        val switch = NightLens.decide(dark, current, nightCamera, NightLens.dayCamera(this))
        if (switch == null) {
            // Light again but the night lens is no longer selected: the user chose a lens by hand.
            if (!dark) NightLens.setDayCamera(this, null)
            return
        }
        NightLens.setDayCamera(this, switch.rememberDay)
        val message = if (dark) {
            "Night lens: dark, switching camera $current -> ${switch.target}"
        } else {
            "Night lens: light, switching camera back $current -> ${switch.target}"
        }
        Log.i(TAG, message)
        recordLog(AppLogSource.CAMERA, message)
        handleRemoteControl("camera", switch.target)
    }

    /**
     * Applies a night-mode selection from the web UI or an automatic trigger. The selection is
     * remembered even while a torch is lit; [applyNightModeActive] decides whether still capture
     * can run right now.
     */
    @Synchronized
    private fun setNightModeSelected(next: Boolean) {
        if (next && !NightMode.supports(this, camId())) {
            Log.w(TAG, "Ignoring night_mode=on: ${camId()} has no night-mode still pipeline")
            return
        }
        // On demand Camera AE always starts a new camera session in day video and re-detects.
        // In particular, an automatic decision computed just before the last viewer left must not
        // re-arm night stills while the camera is idle.
        if (next && cameraAeSelected() && MotionMonitor.modeFor(this) == MotionMonitor.MODE_OFF &&
            !captureRunning
        ) {
            Log.i(TAG, "Camera AE night mode stays off while the On demand camera is idle")
            return
        }
        if (nightModeSelected != next) {
            nightModeSelected = next
            NightMode.setEnabled(this, next)
        }
        // An explicit/automatic re-arm should retry stills after a previous still-loop fallback.
        if (next) {
            nightVideoFallbackCamera = null
            nightProfileLiveVideoCamera = null
        }
        applyGrayscaleState()
        applyNightModeActive(NightMode.isActive(this))
    }

    /** Starts or stops the still-photo session for the current [nightModeEnabled] state. */
    @Synchronized
    private fun applyNightModeActive(next: Boolean) {
        val liveBackend = backend is Camera1Capture && captureRunning
        val wasLiveNight = nightProfileLiveVideoCamera == camId() && liveBackend
        val liveNight = next && liveBackend && nightUsesCameraXStillsOnCamera1()

        if (nightModeEnabled == next) {
            // setNightModeSelected(true) clears the live flag to allow a still retry. If this
            // camera is still on the legacy live path, re-apply it in place.
            if (liveNight) {
                nightProfileLiveVideoCamera = camId()
                applyGrayscaleState()
                applyLiveNightProfile()
            }
            return
        }
        nightModeEnabled = next
        if (!next) nightProfileLiveVideoCamera = null

        if (liveNight) {
            // Continuous Camera1 video: switch FPS range/scene mode and GPU filters in place.
            nightProfileLiveVideoCamera = camId()
            applyGrayscaleState()
            applyLiveNightProfile()
            return
        }
        if (!next && wasLiveNight) {
            // Leaving the live night profile needs no camera restart: restore the day FPS range,
            // scene mode and the user's grayscale/denoise settings on the running session.
            applyGrayscaleState()
            applyLiveNightProfile()
            return
        }

        applyGrayscaleState()
        applyLiveNightProfile()
        // Automatic changes can happen with nobody watching. Do not wake the camera just to hold a
        // night session open; the next viewer starts the mode that is stored now. A connected
        // viewer, the on-phone preview, motion detection or a recording still restart immediately.
        val cameraInDemand = hasActiveClients() || currentSurfaceProvider != null
        if (!cameraInDemand) return
        if (next) {
            debouncedStartCamera(force = true)
        } else {
            // Release the still session before rebinding video. Camera extension sessions can take
            // a moment to close, and starting CameraX immediately can freeze on the last night photo.
            launchMain {
                stopNightModeCamera()
                captureRunning = false
                delay(1000)
                if (!nightModeEnabled) startCamera(force = true)
            }
        }
    }

    /** Clear the stored selection after a capture failure or a reset. */
    private fun clearNightModeSelection() {
        nightModeSelected = false
        nightModeEnabled = false
        NightMode.setEnabled(this, false)
        NightMode.clearNightSightOverride()
        nightVideoFallbackCamera = null
        nightProfileLiveVideoCamera = null
        applyGrayscaleState()
    }

    /**
     * Recompute whether a torch is currently lit. Manual flash, the on-motion cycle and the
     * always-on night torch all suppress night-sight and grayscale until they turn off again.
     */
    private fun refreshFlashSuppression() {
        val manualTorch = PreferenceManager.getDefaultSharedPreferences(this)
            .getString(PREF_CAMERA_TORCH, "off") == "on"
        setFlashSuppressed(manualTorch || alwaysTorchActive || autoFlashCycleActive)
    }

    @Synchronized
    private fun setFlashSuppressed(suppressed: Boolean) {
        if (NightMode.isFlashSuppressed() == suppressed) return
        NightMode.setFlashSuppressed(suppressed)
        applyGrayscaleState()
        applyNightModeActive(NightMode.isActive(this))
    }

    /**
     * Opens the still-only night session used in place of live video. Camera extensions can spend
     * several seconds merging a night photo, so capture runs on its own coroutine and each resulting
     * JPEG is fed to the active streaming encoder.
     */
    private fun startNightModeCamera() {
        val generation = ++nightModeGeneration
        nightModeJob?.cancel()
        nightModeJob = null
        nightCapture?.stop()
        nightCapture = null
        nightCaptureReady = false

        val camera = camId()
        val size = desiredSize()
        if (!NightMode.supports(this, camera)) {
            Log.w(TAG, "Night mode requested on $camera but this camera does not support it")
            clearNightModeSelection()
            launchMain { startCamera(force = true) }
            return
        }
        nightCaptureCamera = camera
        nightCaptureSize = size
        acquireStreamingWakeLock()

        val manual = NightMode.manualExposure(this, camera)
        val exposureMs = manual?.let { NightMode.currentExposureMs(this, camera, it) }
        val iso = manual?.let { NightMode.currentIso(this, camera, it) }
        nightCaptureExposureMs = exposureMs
        nightCaptureIso = iso
        val mode = NightMode.captureMode(
            getSystemService(Context.CAMERA_SERVICE) as CameraManager,
            camera,
        )
        val capture: NightStillCapture = if (mode == NightMode.CaptureMode.MANUAL && exposureMs != null && iso != null) {
            Camera2NightCapture(this, frontFacing, selectedCameraId, size, exposureMs, iso) { message ->
                Log.i(TAG, message)
                recordLog(AppLogSource.CAMERA, message)
            }
        } else {
            NightModeCapture(this, this, frontFacing, selectedCameraId, size, exposureMs, iso) { message ->
                Log.i(TAG, message)
                recordLog(AppLogSource.CAMERA, message)
            }
        }
        nightCapture = capture
        capture.start { ready ->
            if (generation != nightModeGeneration || !nightModeEnabled) {
                capture.stop()
                return@start
            }
            if (!ready) {
                Log.w(TAG, "Night mode capture could not start; restoring video")
                clearNightModeSelection()
                nightCapture = null
                nightCaptureReady = false
                launchMain { startCamera(force = true) }
                return@start
            }
            nightCaptureReady = true
            captureRunning = true
            runningSession = null
            runningStartedAtMs = SystemClock.elapsedRealtime()
            // The still session also needs a settle window before its frames are judged.
            motionMonitor?.onCameraSessionStarted()
            // A newly opened session can report a transient AE value. Hold the settled decision
            // while the preview/analysis stream settles instead of letting it toggle night mode.
            CameraLightMeter.holdDecision()
            if (cameraAeSelected() && !capture.hasDayMetering) {
                // CameraX night extensions have no day-referenced stream while they own the
                // camera. Latch the decision rather than letting the bright still close night mode
                // and immediately trigger it again.
                CameraLightMeter.latchDecision()
                Log.w(TAG, "Camera AE metering unavailable in the night extension session; latching the decision")
                recordLog(AppLogSource.CAMERA, "Camera AE metering unavailable; night mode stays on until the camera restarts")
            }
            // The still session can drive the LED itself; setTorchMode would be CAMERA_IN_USE.
            // Re-assert a torch that was lit before this still session took the camera.
            val manualTorch = PreferenceManager.getDefaultSharedPreferences(this@StreamingService)
                .getString(PREF_CAMERA_TORCH, "off") == "on"
            if (alwaysTorchActive || autoFlashCycleActive || manualTorch) applyTorch(true)
            encoders.forEach { it.start() }
            startNightModeLoop(capture, generation)
        }
    }

    private fun startNightModeLoop(capture: NightStillCapture, generation: Int) {
        nightModeJob?.cancel()
        nightModeJob = lifecycleScope.launch(Dispatchers.IO) {
            var failures = 0
            val cameraXStills = capture is NightModeCapture
            var h264LastOutput = h264StreamingEncoder?.h264HardwareEncoder?.lastOutputAtMs ?: 0L
            var h264OutputAt = SystemClock.elapsedRealtime()
            var h264WindowAt = h264OutputAt
            var h264WindowFrames = 0

            fun fallbackToLiveVideo(reason: String) {
                launchMain {
                    if (generation != nightModeGeneration) return@launchMain
                    // Some legacy HALs hang on takePicture while preview runs, or their encoder
                    // silently stops draining. Keep the night profile selected (grayscale and
                    // Camera AE stay active) but stream normal video instead of freezing forever.
                    val camera = nightCaptureCamera ?: camId()
                    nightVideoFallbackCamera = camera
                    Log.w(TAG, reason)
                    recordLog(AppLogSource.CAMERA, "Night stills unavailable; using live video with grayscale")
                    startCamera(force = true)
                }
            }

            while (isActive && nightModeEnabled && generation == nightModeGeneration) {
                if (!nightStillLoopNeeded()) break
                val still = captureNightStill(capture, generation)
                // A capture can block for seconds. If night mode was switched off meanwhile, do not
                // push this stale still into the video stream after the normal camera restarted.
                if (!isActive || generation != nightModeGeneration) break
                if (still == null) {
                    if (!isActive || generation != nightModeGeneration) break
                    failures++
                    Log.w(TAG, "Night capture failed ($failures/$NIGHT_MODE_MAX_FAILURES)")
                    if (failures >= NIGHT_MODE_MAX_FAILURES) {
                        fallbackToLiveVideo(
                            "Night stills are not working on ${nightCaptureCamera ?: camId()}; " +
                                "keeping the night profile on live video",
                        )
                        break
                    }
                    delay(NIGHT_MODE_RETRY_DELAY_MS)
                    continue
                }
                failures = 0
                if (!nightStillLoopNeeded()) break
                val jpeg = still.jpeg
                // Night stills are the only frames available in this mode; motion detection (and
                // therefore motion-triggered flash/recording) has to run on them too.
                motionMonitor?.processJpegFrame(jpeg, reportLuma = false)
                val size = nightCaptureSize
                val maxW = size?.width ?: 0
                val maxH = size?.height ?: 0
                if (mjpegStreamingEncoder?.hasClients() == true) {
                    mjpegStreamingEncoder?.processJpegFrame(jpeg, maxW, maxH, still.rotationDegrees)
                }
                val h264 = h264StreamingEncoder
                val h264Wanted = h264?.hasClients() == true || localRecorder?.isRecording == true
                if (h264 != null && h264Wanted) {
                    h264.processStillJpeg(jpeg, maxW, maxH, still.rotationDegrees)
                    val now = SystemClock.elapsedRealtime()
                    val out = h264.h264HardwareEncoder?.lastOutputAtMs ?: 0L
                    if (out > h264LastOutput) {
                        h264LastOutput = out
                        h264OutputAt = now
                        h264WindowFrames++
                    }
                    // CameraX scene/extensions stills at 0.1–0.5 fps are not useful as a video
                    // feed even though individual frames do arrive. The live 10 fps stream is
                    // better; manual long-exposure stills are exempt because they can be slow
                    // deliberately.
                    if (cameraXStills && now - h264WindowAt >= NIGHT_CAMERA_X_FPS_WINDOW_MS) {
                        val fps = h264WindowFrames * 1000.0 / (now - h264WindowAt).coerceAtLeast(1L)
                        if (fps < NIGHT_CAMERA_X_MIN_FPS) {
                            fallbackToLiveVideo(
                                "CameraX night stills are only producing ${String.format(Locale.US, "%.1f", fps)} fps; using live video",
                            )
                            break
                        }
                        h264WindowFrames = 0
                        h264WindowAt = now
                    }
                    if (now - h264OutputAt >= NIGHT_H264_STALL_MS) {
                        // The stills are arriving but the encoder never drains. A later viewer
                        // would otherwise see only the first frame forever.
                        fallbackToLiveVideo("Night stills are not producing H.264 frames; using live video")
                        break
                    }
                } else {
                    h264LastOutput = 0L
                    h264OutputAt = SystemClock.elapsedRealtime()
                    h264WindowAt = h264OutputAt
                    h264WindowFrames = 0
                }
                delay(NIGHT_MODE_FRAME_GAP_MS)
            }
        }
    }

    /** Requests one still from the night session and waits for it on the IO thread. */
    private suspend fun captureNightStill(capture: NightStillCapture, generation: Int): NightStill? {
        val latch = CountDownLatch(1)
        val out = arrayOfNulls<NightStill>(1)
        launchMain {
            if (generation == nightModeGeneration && nightCapture === capture) {
                capture.capture {
                    out[0] = it
                    latch.countDown()
                }
            } else {
                latch.countDown()
            }
        }
        try {
            latch.await(16, TimeUnit.SECONDS)
        } catch (_: Exception) {
        }
        return out[0]
    }

    /** Blocking variant for a /video/snapshot request while the night still loop owns the camera. */
    private fun snapshotNightStill(): ByteArray? {
        val capture = nightCapture ?: return null
        val generation = nightModeGeneration
        val latch = CountDownLatch(1)
        val out = arrayOfNulls<NightStill>(1)
        launchMain {
            if (generation == nightModeGeneration && nightCapture === capture) {
                capture.capture {
                    out[0] = it
                    latch.countDown()
                }
            } else {
                latch.countDown()
            }
        }
        try {
            latch.await(16, TimeUnit.SECONDS)
        } catch (_: Exception) {
        }
        return out[0]?.let {
            val target = nightCaptureSize
            val q = quantizedRotation(readRotatePref())
            transformSnapshot(
                it.jpeg,
                readRotatePref(),
                readMirrorPref(),
                readCropPref(),
                it.rotationDegrees,
                target?.width ?: 0,
                target?.height ?: 0,
                cropAspectWidth = target?.let { t -> if (q % 180 == 0) t.width else t.height } ?: 0,
                cropAspectHeight = target?.let { t -> if (q % 180 == 0) t.height else t.width } ?: 0,
            )
        }
    }

    private fun stopNightModeCamera() {
        nightModeGeneration++
        nightModeJob?.cancel()
        nightModeJob = null
        nightCaptureReady = false
        CameraLightMeter.unlatchDecision()
        nightCapture?.stop()
        nightCapture = null
        nightCaptureCamera = null
        nightCaptureSize = null
        nightCaptureExposureMs = null
        nightCaptureIso = null
    }

    private fun stopCamera() {
        // Single choke point for every on-demand release path (last viewer left, preview hidden,
        // stream reconfigured). The torch-off handler clears the flag before calling in, so it is
        // the one caller that can still close a torch-held session.
        if (cameraHeldForTorch) return
        stopNightModeCamera()
        safeStopRecording()
        stopSubStream()   // detach it from the GL pipe while the pipe is still running
        val old = backend
        backend = null
        if (old is Camera1Capture) {
            // Camera1 closes on its own thread (over 20 s on some HALs) and draws into this pipe until its
            // preview stops there, so the pipe and then the encoder it feeds are stopped there too. The
            // next start waits for the release.
            val pipe = glPipe
            glPipe = null
            val enc = h264StreamingEncoder?.detachEncoder()
            old.stop(afterPreview = { pipe?.stop(); enc?.stop() })
        } else {
            cameraCloseStartTime = System.currentTimeMillis()
            old?.stop()
            val closeDuration = System.currentTimeMillis() - cameraCloseStartTime
            if (closeDuration > 1000) {
                Log.w(TAG, "Camera close took ${closeDuration}ms — HAL is slow to release resources")
            }
        }
        cameraXGlPipe?.stop(); cameraXGlPipe = null
        glPipe?.stop(); glPipe = null
        encoders.forEach { it.stop() }
        motionMonitor?.reset()
        runningSession = null
        captureRunning = false
        if (!hasActiveClients()) releaseStreamingWakeLock()
    }

    // ---------------- RTSP sub stream ----------------

    /**
     * Runs the RTSP sub stream's own small encoder while a /live/sub viewer is connected and the
     * H.264 picture goes through a GL pipe, which then draws every frame into it too. Without a
     * pipe (byte-buffer capture: front camera, LIMITED devices) the sub stream carries the main
     * encoder's frames instead.
     */
    private fun updateSubStream() {
        val rtsp = rtspServer ?: return
        val h264 = h264StreamingEncoder ?: return
        val pipe = cameraXGlPipe ?: glPipe
        if (pipe == null || !rtsp.hasSubVideoClients()) {
            stopSubStream()
            return
        }
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val shortSide = prefs.getString(RtspServer.PREF_SUB_SIZE, null)?.toIntOrNull() ?: RtspServer.DEFAULT_SUB_SIZE
        val fps = (prefs.getString(RtspServer.PREF_SUB_FPS, null)?.toIntOrNull() ?: RtspServer.DEFAULT_SUB_FPS).coerceIn(1, 60)
        val kbps = prefs.getString(RtspServer.PREF_SUB_BITRATE, null)?.toIntOrNull() ?: RtspServer.DEFAULT_SUB_BITRATE_KBPS
        // A viewer joining no longer restarts the camera, so rebuild the sub encoder here when its
        // settings changed since it started, or its output thread died.
        val settings = listOf(shortSide, fps, kbps)
        if (subEncoder != null) {
            if (settings == subEncoderSettings && subEncoder?.drainFailed != true) return
            stopSubStream()
        }
        val bitrate = H264HardwareEncoder.clampBitrate(kbps * 1000L)
        val (w, h) = CameraGlPipe.scaledFrame(pipe.width, pipe.height, shortSide)
        val enc = try {
            H264HardwareEncoder(w, h, fps, bitrate, true, RtspServer.SUB_KEYFRAME_INTERVAL_SEC) { d, k, pts ->
                rtsp.onVideoFrame(d, k, pts, RtspStream.SUB)
            }
        } catch (e: Exception) {
            Log.w(TAG, "RTSP sub stream encoder ${w}x$h failed, sub stream carries the main stream: ${e.message}")
            return
        }
        subEncoder = enc
        subEncoderSettings = settings
        // Switch the sub stream's source: viewers wait for the new encoder's first keyframe.
        h264.subStreamEncoded = true
        rtsp.resyncVideo(RtspStream.SUB)
        if (!pipe.setSecondaryOutput(enc.inputSurface, w, h, fps)) {
            Log.w(TAG, "RTSP sub stream could not be attached to the GL pipe, sub stream carries the main stream")
            stopSubStream()
            return
        }
        enc.requestKeyFrame()
        Log.i(TAG, "RTSP sub stream ${w}x$h @${fps}fps ${bitrate / 1000}kbps")
    }

    private fun stopSubStream() {
        val enc = subEncoder ?: return
        subEncoder = null
        subEncoderSettings = null
        h264StreamingEncoder?.subStreamEncoded = false
        rtspServer?.resyncVideo(RtspStream.SUB)
        h264StreamingEncoder?.h264HardwareEncoder?.requestKeyFrame()
        (cameraXGlPipe ?: glPipe)?.setSecondaryOutput(null)
        enc.stop()
    }

    private fun readMirrorPref(): Boolean {
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val id = camId()
        val phys = id.substringAfter(':', id)
        return when {
            prefs.contains("mirror_$id") -> prefs.getString("mirror_$id", null)?.toBoolean() ?: false
            prefs.contains("mirror_$phys") -> prefs.getString("mirror_$phys", null)?.toBoolean() ?: false
            else -> false
        }
    }

    /** Legacy/manual:false night profile is running on the live Camera1 stream. */
    private fun liveNightProfileActive(): Boolean =
        nightModeEnabled && nightProfileLiveVideoCamera == camId()

    /** Global spatial denoise strength (0..1) for the GL pipe; off when unset. */
    private fun readDenoisePref(): Float {
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        return NoiseReduction.strength(NoiseReduction.stored(prefs))
    }

    /** Raise denoise to a usable floor during the live night profile, without changing the user's setting. */
    private fun effectiveDenoise(base: Float = readDenoisePref()): Float =
        if (liveNightProfileActive()) maxOf(base, NIGHT_LIVE_DENOISE_STRENGTH) else base

    private fun applyDenoiseState() {
        val strength = effectiveDenoise()
        glPipe?.denoise = strength
        cameraXGlPipe?.denoise = strength
    }

    /** Push the cached mask list into every live path without restarting the camera. */
    private fun applyPrivacyMaskState() {
        val zones = PrivacyMaskState.active
        glPipe?.privacyMasks = zones
        cameraXGlPipe?.privacyMasks = zones
        h264StreamingEncoder?.updatePrivacyZones()
        // Snapshots are cached; a mask change must invalidate them.
        snapCache.clear()
    }

    /**
     * Grayscale Night Mode applies to the GL video pipe as well as the night still loop. The legacy
     * live night profile always removes colour for noise reduction; the stored setting only controls
     * the normal/day pipeline.
     */
    private fun readGrayscalePref(): Boolean =
        NightMode.effectiveGrayscale(this) || liveNightProfileActive()

    /** Re-apply grayscale and denoise to live GL pipes after night mode/follow/quality changes. */
    private fun applyGrayscaleState() {
        val effective = readGrayscalePref()
        glPipe?.grayscale = effective
        cameraXGlPipe?.grayscale = effective
        applyDenoiseState()
    }

    /** Apply/restore the live Camera1 night parameters without restarting the session. */
    private fun applyLiveNightProfile() {
        val active = liveNightProfileActive()
        backend?.setNightProfile(active)
        // The encoder target follows the night profile's slowest advertised rate. This removes
        // unnecessary frame drops/encoding when the driver stretches exposure; day mode restores
        // the user's configured stream rate.
        val targetFps = if (active) backend?.nightProfileMinFps ?: streamFps() else streamFps()
        val effectiveFps = if (EcoIdleState.active) {
            minOf(targetFps, EcoIdleState.effectiveFps.coerceAtLeast(1))
        } else {
            targetFps
        }
        glPipe?.setTargetFps(effectiveFps)
        cameraXGlPipe?.setTargetFps(effectiveFps)
    }

    /** Per-camera rotate= knob (token then physical id fallback). Consumers apply their own
     *  quantisation: the byte-buffer H.264 encoder snaps to 90° (YUV rotate cost) and the GL pipe
     *  only acts on 90° multiples. Returns the raw stored angle. */
    private fun readRotatePref(): Int {
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val id = camId()
        val phys = id.substringAfter(':', id)
        return when {
            prefs.contains("camera_rotate_$id") -> prefs.getInt("camera_rotate_$id", 0)
            prefs.contains("camera_rotate_$phys") -> prefs.getInt("camera_rotate_$phys", 0)
            else -> 0
        }
    }

    /** Per-camera crop rectangle in displayed (rotated) frame coordinates, or null for full frame. */
    private fun readCropPref(): CropRegion? {
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        return CropRegion.read(prefs, camId())
    }

    /** Quantise a rotation to the nearest 90°, matching the H.264 byte-buffer encoder's snapping
     *  (the raw value is persisted verbatim for the MJPEG pipeline, which rotates arbitrary angles). */
    private fun quantizedRotation(angle: Int): Int {
        val norm = ((angle % 360) + 360) % 360
        return ((norm + 45) / 90 * 90) % 360
    }

    /** Surface-mode encoder + GL pipe, used by Camera1 H.264. [cameraSize] is the size Camera1
     *  produces; the encoder is sized to the picture's shape after the manual rotate= control. */
    private fun newPipe(cameraSize: Size): CameraGlPipe {
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val fps = prefs.getString("stream_fps", "30")?.toIntOrNull() ?: 30
        val fpsCoerced = fps.coerceIn(1, 60)
        val frame = surfaceEncoderSize(cameraSize)
        val encConfig = StreamEncoding.encoderConfig(prefs, frame.width, frame.height, fpsCoerced)
        val enc = H264HardwareEncoder(
            frame.width,
            frame.height,
            fpsCoerced,
            encConfig.bitrateBps,
            true,
            encConfig.keyframeIntervalSec,
            encConfig.bitrateMode,
        ) { d, k, pts -> h264StreamingEncoder?.broadcastH264(d, k, pts) }
        h264StreamingEncoder?.setEncoder(enc)
        streamingServerHelper?.resetH264Wait()
        return CameraGlPipe(enc.inputSurface!!, frame.width, frame.height, fpsCoerced).also {
            it.mirror = readMirrorPref()
            it.rotation = quantizedRotation(readRotatePref())
            it.denoise = effectiveDenoise()
            it.grayscale = readGrayscalePref()
            it.crop = readCropPref()
            it.privacyMasks = PrivacyMaskState.active
            it.overlayRenderer = osdRenderer
            it.start()
            if (EcoIdleState.active) it.setTargetFps(EcoIdleState.effectiveFps)
            // Camera1 renders at [cameraSize]; the pipe turns that frame into [frame].
            it.setCameraBufferSize(cameraSize.width, cameraSize.height)
            glPipe = it
        }
    }

    private fun applyStored(b: CaptureBackend) {
        val p = PreferenceManager.getDefaultSharedPreferences(this)
        // The torch is device-level, not per-camera, so it is restored ahead of the early return
        // below — the per-camera settings need a resolved camera id, the torch does not.
        if (p.getString(PREF_CAMERA_TORCH, "off") == "on") {
            b.setTorch(true)
            // The active lens may not own the flash unit (ultra-wide/depth); anchor the torch to
            // the flash-capable rear camera instead so a lens switch never strands the state.
            if (!b.hasFlashUnit) setDeviceTorch(true)
        }
        val id = camId()
        val phys = id.substringAfter(':', id)
        // Prefer token-specific prefs, fallback to physical id prefs
        val exposure = when {
            p.contains("exposure_$id") -> p.getString("exposure_$id", null)
            p.contains("exposure_$phys") -> p.getString("exposure_$phys", null)
            else -> null
        }
        exposure?.toIntOrNull()?.let { b.setExposure(it) }

        val zoom = when {
            p.contains("zoom_$id") -> p.getString("zoom_$id", null)
            p.contains("zoom_$phys") -> p.getString("zoom_$phys", null)
            else -> null
        }
        // A persisted value can predate a lens switch, come from an older build, or lie outside the
        // range this camera actually reports. Clamp it so setZoomRatio is not retried against a
        // range the HAL will always reject, and persist the corrected value for the next start.
        zoom?.toFloatOrNull()?.takeIf { it.isFinite() && it > 0f }?.let { requested ->
            val applied = b.zoomRange()?.clamp(requested) ?: requested
            if (applied != requested) {
                val zStr = String.format(Locale.US, "%.1f", applied)
                p.edit { putString("zoom_$id", zStr) }
                if (phys.isNotBlank() && phys != id) p.edit { putString("zoom_$phys", zStr) }
            }
            b.setZoom(applied)
        }

        val focus = when {
            p.contains("focus_$id") -> p.getString("focus_$id", null)
            p.contains("focus_$phys") -> p.getString("focus_$phys", null)
            else -> null
        }
        val focusLock = when {
            p.contains("focus_lock_$id") -> p.getString("focus_lock_$id", "false")
            p.contains("focus_lock_$phys") -> p.getString("focus_lock_$phys", "false")
            else -> null
        }
        // A lock is a freeze at the position autofocus finds; it supersedes a manual distance and
        // has to be re-applied every time an on-demand/idle camera is restarted. The saved dioptre
        // position is what makes the restored lock sharp rather than freezing the new session's
        // default; Camera1 falls back to a one-shot autofocus when it cannot apply a distance.
        //
        // The idle on-phone preview is the exception: it is only for framing, and applying a saved
        // lock/manual distance there can leave it permanently blurry (the distance may come from
        // the other backend on legacy phones, or the scene may have moved). A preview-only session
        // therefore keeps continuous autofocus; the saved focus is applied as soon as a viewer,
        // snapshot or recording actually needs frames.
        val previewOnly = !cameraDemand().frames
        if (previewOnly && b is CameraXCapture) {
            b.setManualFocus(-1f)
            Log.i(TAG, "idle preview: continuous autofocus (saved focus applies when frames are needed)")
        } else if (focusLock == "true") {
            val distance = when {
                p.contains("focus_lock_distance_$id") -> p.getString("focus_lock_distance_$id", null)
                p.contains("focus_lock_distance_$phys") -> p.getString("focus_lock_distance_$phys", null)
                else -> null
            }?.toFloatOrNull()?.takeIf { it.isFinite() }
            b.restoreFocusLock(distance)
        } else {
            focus?.toFloatOrNull()?.let { b.setManualFocus(it) }
        }
        storedControlsFor = b
    }

    /** Rear camera id that owns the flash unit (usually the main lens). Auxiliary rear lenses on
     *  multi-camera phones often report no flash unit, yet physically share this one. */
    private fun flashAnchorCameraId(): String? = try {
        val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        cm.cameraIdList.firstOrNull { id ->
            try {
                val ch = cm.getCameraCharacteristics(id)
                ch.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
                    ch.get(CameraCharacteristics.LENS_FACING) != CameraCharacteristics.LENS_FACING_FRONT
            } catch (_: Exception) { false }
        }
    } catch (_: Exception) { null }

    /** Query the API 33+ flash strength ceiling once per camera bind. */
    private fun refreshTorchStrengthMaxLevel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            torchStrengthMaxLevel = null
            return
        }
        torchStrengthMaxLevel = try {
            val id = flashAnchorCameraId()
            if (id == null) null else {
                val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
                cm.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.FLASH_INFO_STRENGTH_MAXIMUM_LEVEL)
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Applies the torch through whichever camera path currently owns the device. While night
     * stills run there is no streaming backend, and [CameraManager.setTorchMode] is refused with
     * CAMERA_IN_USE, so the still session drives the LED itself. A stale (stopped) backend must
     * not masquerade as the owner either — that is why [captureRunning] gates the backend path.
     */
    private fun applyTorch(on: Boolean) {
        val capture = nightCapture
        if (nightModeEnabled && nightCaptureReady && capture != null && capture.setTorch(on)) {
            // The session owns the LED now; drop any lingering device-channel claim.
            if (deviceTorchOn) setDeviceTorch(false)
            return
        }
        // The strength API is CameraManager-level. Try it first when a level is requested; if the
        // platform refuses it (e.g. CAMERA_IN_USE), fall back to the binary backend torch.
        if (on && effectiveTorchStrength() != null && setDeviceTorch(true)) return
        val active = backend?.takeIf { captureRunning }
        if (active != null && active.hasFlashUnit) active.setTorch(on)
        if (on) {
            if (active?.hasFlashUnit != true) setDeviceTorch(true)
        } else {
            setDeviceTorch(false)
        }
    }

    /** The strength level the current settings ask for, or null for the binary/default path. */
    private fun effectiveTorchStrength(): Int? {
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val requested = prefs.getString(PREF_TORCH_STRENGTH, "0")?.toIntOrNull()
        return TorchStrengthPolicy.effectiveLevel(
            TorchStrengthPolicy.sanitize(requested),
            torchStrengthMaxLevel,
            Build.VERSION.SDK_INT,
        )
    }

    /**
     * Torch through [CameraManager.setTorchMode] — works with NO camera session open, so it keeps
     * the LED lit while a flash-less lens (ultra-wide/depth) is streaming or while the camera
     * restarts between lens switches. Returns false if the platform rejected it.
     */
    private fun setDeviceTorch(on: Boolean): Boolean {
        deviceTorchOn = try {
            val id = flashAnchorCameraId() ?: return false
            val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val level = if (on) effectiveTorchStrength() else null
            if (level != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                cm.turnOnTorchWithStrengthLevel(id, level)
            } else {
                cm.setTorchMode(id, on)
            }
            on
        } catch (e: Exception) {
            // Releasing the device torch while the camera session owns the flash
            // is expected to fail with CAMERA_IN_USE — not a real error.
            val msg = e.message ?: ""
            if (!( !on && msg.contains("CAMERA_IN_USE"))) {
                Log.w(TAG, "device torch($on): $msg")
            }
            false
        }
        return deviceTorchOn
    }

    /**
     * Going idle (last viewer left, no on-phone preview)? Hand the torch to the device channel
     * BEFORE/AS the streaming session closes: [CameraManager.setTorchMode] needs no camera open,
     * so a page reload or preview-off no longer takes the LED down with the session. The post-start
     * verifier ([scheduleVerifyTorchRestored]) reclaims it for the next stream.
     */
    private fun bridgeTorchAcrossIdle() {
        if (hasActiveClients() || currentSurfaceProvider != null) return
        if (PreferenceManager.getDefaultSharedPreferences(this)
                .getString(PREF_CAMERA_TORCH, "off") != "on") return
        setDeviceTorch(true)
    }

    /**
     * Torch restoration is best-effort at start time — enableTorch can fail while the HAL is still
     * settling after a bind, and opening any camera can strip a device-channel torch. Re-check
     * briefly and re-apply until it sticks, the user toggles it off, or the camera stops again.
     */
    private fun scheduleVerifyTorchRestored() {
        if (PreferenceManager.getDefaultSharedPreferences(this)
                .getString(PREF_CAMERA_TORCH, "off") != "on") {
            if (deviceTorchOn) setDeviceTorch(false)
            return
        }
        torchVerifyJob?.cancel()
        torchVerifyJob = lifecycleScope.launch(Dispatchers.Main) {
            // enableTorch reports failure ASYNC via its future (which flips getTorch() back to
            // false), so the state must survive several consecutive checks before it is trusted.
            var confirmed = 0
            repeat(16) {
                kotlinx.coroutines.delay(250)
                if (!captureRunning) return@launch
                val b = backend
                when (PreferenceManager.getDefaultSharedPreferences(this@StreamingService)
                        .getString(PREF_CAMERA_TORCH, "off")) {
                    "on" -> if (b?.hasFlashUnit == true) {
                        if (b.getTorch()) {
                            confirmed++
                            if (confirmed == 1) {
                                // Session owns the LED now; drop any lingering device-channel
                                // claim so the two mechanisms can't fight over one flash unit.
                                if (deviceTorchOn) setDeviceTorch(false)
                            } else if (confirmed >= 4) {
                                return@launch
                            }
                        } else {
                            confirmed = 0
                            b.setTorch(true)
                        }
                    } else {
                        // Device channel has no queryable state; re-arm through the settle window
                        // in case the framework stripped it while a camera was opening.
                        confirmed++
                        setDeviceTorch(true)
                        if (confirmed >= 8) return@launch
                    }
                    "off" -> {
                        if (deviceTorchOn) setDeviceTorch(false)
                        return@launch
                    }
                    else -> return@launch
                }
            }
        }
    }

    /**
     * Wait until the stored controls for [b] have been applied by the start that created it.
     * Stored controls are applied from a background coroutine after the backend binds, so a
     * snapshot taken right after a fresh (On-demand) start could otherwise race ahead of the
     * focus restore and capture at the session-default lens position. Bounded by [deadlineMs].
     */
    private fun awaitStoredControls(b: CaptureBackend, deadlineMs: Long) {
        val waitedDeadline = minOf(deadlineMs, System.currentTimeMillis() + 3_000L)
        while (storedControlsFor !== b && System.currentTimeMillis() < waitedDeadline) {
            try {
                Thread.sleep(50)
            } catch (_: Exception) {
                break
            }
        }
        if (storedControlsFor !== b) {
            Log.w(TAG, "snapshot: stored controls not yet applied to ${b.javaClass.simpleName}")
        }
    }

    // ---------------- snapshot (full resolution) ----------------

    /**
     * Full-resolution JPEG into RAM. [cameraId] is a Camera2 id ("0","1",…) or "front"/"back".
     *  - already live on that camera → video snapshot (takePicture during the stream, no interruption).
     *  - other camera, or camera off → start it (even with no live viewers), capture, then restore the
     *    original stream / stop (single HAL: one camera open at a time).
     * The whole pipeline is bounded by [SNAPSHOT_DEADLINE_MS] so a request can never hang the caller.
     * A stale photo is never served: a failed capture only falls back to the last capture if that
     * capture is still fresh ([SNAPSHOT_CACHE_MAX_AGE_MS]).
     */
    fun snapshot(cameraId: String): ByteArray? {
        synchronized(snapLock) {
            snapshotInProgress = true
            try {
                // Night mode has no video backend; grab one of its stills directly instead of
                // trying to rebind a normal camera session behind the still loop.
                if (nightModeEnabled && nightCaptureReady) {
                    snapshotNightStill()?.let { return it }
                }
                val deadline = System.currentTimeMillis() + SNAPSHOT_DEADLINE_MS
                val target = resolveCamera(cameraId) ?: (frontFacing to selectedCameraId)
                val targetFront = target.first
                val targetCameraId = target.second
                val key = if (targetFront) "front" else "back"
                val hadViewers = hasActiveClients() || currentSurfaceProvider != null
                val snapshotRes = snapshotResolutionFor(targetCameraId)

                // Switch to the target camera, capture, then restore the original stream / stop.
                fun captureViaRebind(): ByteArray? {
                    val orig = frontFacing
                    val origCameraId = selectedCameraId
                    selectCamera(targetFront, targetCameraId)
                    switchAndWait(force = true, deadline)   // starts the camera even with no live viewers
                    backend?.let { awaitStoredControls(it, deadline) }
                    val jpeg = backend?.let {
                        captureFrom(it, key, deadline, scaleToStream = snapshotRes == "stream")
                    }
                    frontFacing = orig
                    selectedCameraId = origCameraId
                    launchMain {
                        // Decided when this runs: a viewer may have joined during the capture.
                        if (hadViewers || !stopCameraWhenIdle()) startCamera() else {
                            // The snapshot's temporary session may have stripped the idle torch.
                            bridgeTorchAcrossIdle()
                        }
                    }
                    return jpeg ?: freshCached(key)
                }

                val live = backend
                if (live != null && targetFront == frontFacing && targetCameraId == selectedCameraId) {
                    // "stream": reuse the last streamed frame (no camera rebind); "max": full-res capture.
                    val prefs = PreferenceManager.getDefaultSharedPreferences(this)
                    val idForPref = targetCameraId ?: key
                    val res = snapshotRes
                    if (res == "stream") {
                        // Only trust the cached stream frame while it's actually fresh — with no live
                        // MJPEG viewers no frames are being encoded, so it could be minutes old.
                        mjpegStreamingEncoder?.lastFrameFresh(SNAPSHOT_STREAM_FRESH_MS)?.let { return it }
                    }
                    // A CameraX backend bound but delivering no analysis frames can't take a still
                    // either (ImageCapture shares the same dead session). Give a fresh bind a moment
                    // for its first frame (healthy devices frame within ~1s); if none ever arrives the
                    // session is broken — remember it and rebind via startCamera() so it falls back to
                    // Camera1 before capturing.
                    if (live is CameraXCapture && !live.hasProducedFrame) {
                        if (cameraXMissedRecently(prefs, idForPref)) {
                            // Known-broken device: go straight to Camera1, no grace wait.
                            return captureViaRebind()
                        }
                        var waited = 0L
                        while (!live.hasProducedFrame && waited < CAMERAX_FRAME_GRACE_MS &&
                            System.currentTimeMillis() < deadline) {
                            try { Thread.sleep(100) } catch (_: Exception) {}
                            waited += 100
                        }
                        if (live.hasProducedFrame) {
                            awaitStoredControls(live, deadline)
                            return captureFrom(
                                live,
                                key,
                                deadline,
                                scaleToStream = snapshotRes == "stream",
                            ) ?: freshCached(key)
                        }
                        // Only a settled session says something about Camera2: not one replaced during the
                        // wait (a viewer restart), not one a start in flight is still measuring (it records
                        // itself), and not one bound while Camera1 closes or soon after a slow close.
                        if (backend === live && !cameraMutex.isLocked && !Camera1Capture.unsettled(CAMERA1_SETTLE_MS)) {
                            recordCameraXFrames(prefs, idForPref, framed = false)
                        }
                        return captureViaRebind()
                    }
                    awaitStoredControls(live, deadline)
                    return captureFrom(
                        live,
                        key,
                        deadline,
                        scaleToStream = snapshotRes == "stream",
                    ) ?: freshCached(key)
                }
                return captureViaRebind()
            } finally {
                snapshotInProgress = false
            }
        }
    }

    /**
     * Snapshot resolution for a camera, checking the stored/token/physical preference keys the web
     * panel and the snapshot path can each use. Without this, the dropdown can show "stream" while
     * the capture reads a different key and falls back to "max".
     */
    private fun snapshotResolutionFor(cameraId: String?): String {
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val bases = linkedSetOf<String>()
        fun sameCamera(a: String?, b: String?): Boolean {
            if (a.isNullOrBlank() || b.isNullOrBlank()) return false
            return a == b || a.substringAfter(':') == b.substringAfter(':')
        }
        fun addBasis(id: String?) {
            if (id.isNullOrBlank()) return
            bases.add(id)
            val phys = id.substringAfter(':', id)
            if (phys.isNotBlank()) bases.add(phys)
        }
        // Only aliases that refer to the requested camera: a snapshot of another lens must not
        // inherit this lens's stored mode.
        addBasis(cameraId)
        if (cameraId == null) {
            addBasis(selectedCameraId)
            addBasis(prefs.getString(PREF_CAMERA_ID, null))
            addBasis(camId())
        } else {
            if (sameCamera(cameraId, selectedCameraId)) addBasis(selectedCameraId)
            val stored = prefs.getString(PREF_CAMERA_ID, null)
            if (sameCamera(cameraId, stored)) addBasis(stored)
            if (sameCamera(cameraId, camId())) addBasis(camId())
        }
        for (base in bases) {
            val value = prefs.getString("snapshot_res_$base", null)
            if (value == "max" || value == "stream") return value
        }
        return "max"
    }

    /** Last good capture for [key], but only if it is still fresh enough to count as "now". */
    private fun freshCached(key: String): ByteArray? =
        snapCache[key]?.takeIf { System.currentTimeMillis() - it.atMs <= SNAPSHOT_CACHE_MAX_AGE_MS }?.jpeg

    /** camera= argument. Accepts "front"/"back"/"toggle" or a Camera2 id ("0","1",…). */
    private fun resolveCamera(value: String): Pair<Boolean, String?>? = when {
        value.equals("front", true) -> true to firstCameraIdForFacing(true)
        value.equals("back", true) -> false to firstCameraIdForFacing(false)
        value.equals("toggle", true) -> {
            val front = !frontFacing
            front to firstCameraIdForFacing(front)
        }
        else -> try {
            val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val token = parseCameraToken(value)

            // If the logical ID is not in the camera list, it might be a physical ID
            // Try to find which logical camera it belongs to
            val actualLogicalId = if (cm.cameraIdList.contains(token.logicalId)) {
                token.logicalId
            } else {
                // Search for the logical camera that has this physical ID
                cm.cameraIdList.firstOrNull { logicalId ->
                    try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                            cm.getCameraCharacteristics(logicalId).physicalCameraIds.contains(token.logicalId)
                        } else false
                    } catch (_: Throwable) { false }
                } ?: token.logicalId
            }

            if (cm.cameraIdList.contains(actualLogicalId)) {
                val ch = cm.getCameraCharacteristics(actualLogicalId)
                val actualPhysicalId = if (token.physicalId != null) {
                    token.physicalId
                } else if (actualLogicalId != token.logicalId) {
                    // The original value was a physical ID, use it as the physical ID
                    token.logicalId
                } else {
                    null
                }

                val hasPhysicalCameraIds = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                    ch.physicalCameraIds.contains(actualPhysicalId)
                if (actualPhysicalId != null && !hasPhysicalCameraIds) {
                    null
                } else {
                    // On older devices, the physical camera is also a top-level camera ID;
                    // use it directly so CameraX can open it without physical-camera routing.
                    val finalCameraId = if (actualPhysicalId != null && cm.cameraIdList.contains(actualPhysicalId)) {
                        actualPhysicalId
                    } else if (actualPhysicalId != null) {
                        "$actualLogicalId:$actualPhysicalId"
                    } else {
                        actualLogicalId
                    }
                    when (ch.get(CameraCharacteristics.LENS_FACING)) {
                        CameraCharacteristics.LENS_FACING_FRONT -> true to finalCameraId
                        CameraCharacteristics.LENS_FACING_BACK -> false to finalCameraId
                        else -> null
                    }
                }
            } else {
                null
            }
        } catch (_: Throwable) { null }
    }

    /** Take one still from [b] (the backend autofocuses internally). Blocks the caller on a latch. */
    private fun captureFrom(
        b: CaptureBackend,
        key: String,
        deadlineMs: Long,
        scaleToStream: Boolean = false,
    ): ByteArray? {
        // A capture can fail transiently (camera mid-restart, another still's restore rebind still
        // running, HAL briefly busy). Retry cheaply until the deadline rather than giving up on the
        // first miss, and always capture from the CURRENT backend — a restart/fallback can swap it
        // mid-snapshot, and a stale released instance can only fail.
        val rotate = readRotatePref()
        val quantized = quantizedRotation(rotate)
        val stream = desiredSize()
        val (preCropW, preCropH) = CameraGlPipe.frameSize(stream.width, stream.height, quantized)
        val crop = readCropPref()
        val mirror = readMirrorPref()
        val scaleBounds = if (scaleToStream) crop?.outputSize(preCropW, preCropH) else null
        val scaleWidth = if (scaleToStream) scaleBounds?.width ?: preCropW else 0
        val scaleHeight = if (scaleToStream) scaleBounds?.height ?: preCropH else 0
        var result: ByteArray? = null
        while (System.currentTimeMillis() < deadlineMs) {
            val target = backend ?: b
            val latch = CountDownLatch(1)
            val out = arrayOfNulls<ByteArray>(1)
            launchMain { target.captureStill { out[0] = it; latch.countDown() } }
            val remaining = (deadlineMs - System.currentTimeMillis()).coerceAtLeast(100L)
            try { latch.await(remaining, TimeUnit.MILLISECONDS) } catch (_: Exception) {}
            result = out[0]?.let {
                transformSnapshot(
                    it,
                    rotate,
                    mirror,
                    crop,
                    cropAspectWidth = preCropW,
                    cropAspectHeight = preCropH,
                    scaleWidth = scaleWidth,
                    scaleHeight = scaleHeight,
                )
            }
            if (result != null) break
            try { Thread.sleep(150) } catch (_: Exception) {}
        }
        result?.let {
            val maxSize = DeviceMemoryHelper.maxSnapshotBytes(this@StreamingService)
            if (it.size <= maxSize) {
                snapCache[key] = CachedSnapshot(it, System.currentTimeMillis())
            } else {
                Log.w(TAG, "Snapshot too large to cache (${it.size} bytes > $maxSize), skipping cache")
            }
        }
        return result
    }

    /**
     * Turn a still's pixels by the manual rotate=/mirror settings, then crop it to the selected
     * region. EXIF is not touched, so the image carries no orientation tag telling a viewer to
     * rotate it on top of the manual angle.
     */
    private fun transformSnapshot(
        jpeg: ByteArray,
        degrees: Int,
        mirror: Boolean,
        crop: CropRegion?,
        sensorRotationDegrees: Int = 0,
        targetWidth: Int = 0,
        targetHeight: Int = 0,
        cropAspectWidth: Int = 0,
        cropAspectHeight: Int = 0,
        scaleWidth: Int = 0,
        scaleHeight: Int = 0,
    ): ByteArray {
        val angle = ((degrees % 360) + 360) % 360
        val scaling = scaleWidth > 0 && scaleHeight > 0
        val maskZones = PrivacyMaskState.active
        val osdActive = osdRenderer.isActive()
        if (angle == 0 && !mirror && crop == null && sensorRotationDegrees == 0 && !scaling &&
            maskZones.isEmpty() && !osdActive
        ) return jpeg
        return try {
            val decoded = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return jpeg
            val allocated = LinkedHashSet<Bitmap>()
            allocated.add(decoded)
            var current = NightStillTransform.toTargetOrientation(
                decoded,
                sensorRotationDegrees,
                targetWidth,
                targetHeight,
            )
            if (current !== decoded) allocated.add(current)
            try {
                if (angle != 0 || mirror) {
                    val matrix = Matrix().apply {
                        if (mirror) {
                            postScale(-1f, 1f)
                            postTranslate(current.width.toFloat(), 0f)
                        }
                        if (angle != 0) postRotate(angle.toFloat())
                    }
                    val transformed = Bitmap.createBitmap(current, 0, 0, current.width, current.height, matrix, true)
                    if (transformed !== current) {
                        allocated.add(transformed)
                        current = transformed
                    }
                }
                if (crop != null && cropAspectWidth > 0 && cropAspectHeight > 0) {
                    // The crop rectangle was selected on the live stream. A max-resolution still
                    // often has a different aspect ratio (e.g. 4:3 sensor vs 16:9 stream), so the
                    // same normalised rectangle would cover a larger scene area. Center-crop the
                    // still to the stream's pre-crop shape first so the selected crop matches what
                    // the preview showed.
                    val targetAspect = cropAspectWidth.toFloat() / cropAspectHeight
                    val sourceAspect = current.width.toFloat() / current.height
                    if (targetAspect > 0f && abs(sourceAspect - targetAspect) > 0.005f) {
                        val srcW = current.width
                        val srcH = current.height
                        val newW: Int
                        val newH: Int
                        if (sourceAspect > targetAspect) {
                            newH = srcH
                            newW = (srcH * targetAspect).roundToInt().coerceIn(2, srcW)
                        } else {
                            newW = srcW
                            newH = (srcW / targetAspect).roundToInt().coerceIn(2, srcH)
                        }
                        if (newW < srcW || newH < srcH) {
                            val centered = Bitmap.createBitmap(
                                current,
                                (srcW - newW) / 2,
                                (srcH - newH) / 2,
                                newW,
                                newH,
                            )
                            if (centered !== current) {
                                allocated.add(centered)
                                current = centered
                            }
                        }
                    }
                }
                if (crop != null) {
                    val bounds = crop.pixelBounds(current.width, current.height)
                    if (bounds.width < current.width || bounds.height < current.height) {
                        val cropped = Bitmap.createBitmap(current, bounds.left, bounds.top, bounds.width, bounds.height)
                        if (cropped !== current) {
                            allocated.add(cropped)
                            current = cropped
                        }
                    }
                }
                if (scaling && (current.width != scaleWidth || current.height != scaleHeight)) {
                    val scaled = current.scale(scaleWidth, scaleHeight)
                    if (scaled !== current) {
                        allocated.add(scaled)
                        current = scaled
                    }
                }
                if (maskZones.isNotEmpty()) {
                    val masked = PrivacyMasker.applyBitmap(current, maskZones)
                    if (masked !== current) {
                        allocated.add(masked)
                        current = masked
                    }
                }
                // Burn the OSD into the final picture after the masks, like the MJPEG and H.264
                // streams do, so a snapshot shows the same overlay as the live video.
                var osdDrawn = false
                if (osdActive) {
                    val osd = osdRenderer.frame(current.width, current.height)
                    if (osd != null) {
                        if (!current.isMutable) {
                            val mutable = current.copy(Bitmap.Config.ARGB_8888, true)
                            if (mutable != null) {
                                allocated.add(mutable)
                                current = mutable
                            }
                        }
                        if (current.isMutable) {
                            Canvas(current).drawBitmap(osd.bitmap, osd.x.toFloat(), osd.y.toFloat(), null)
                            osdDrawn = true
                        }
                    }
                }
                if (current === decoded && !osdDrawn) return jpeg
                val out = ByteArrayOutputStream(jpeg.size)
                try {
                    current.compress(Bitmap.CompressFormat.JPEG, 95, out)
                    out.toByteArray()
                } finally { out.close() }
            } finally {
                allocated.forEach { bmp -> try { bmp.recycle() } catch (_: Exception) {} }
            }
        } catch (e: OutOfMemoryError) {
            Log.e(TAG, "snapshot transform OOM")
            try { System.gc() } catch (_: Exception) {}
            jpeg
        } catch (e: Exception) {
            Log.e(TAG, "snapshot transform: ${e.message}")
            jpeg
        }
    }

    /** Restart the camera on the new facing and wait until the backend is bound + 3A converges. */
    private fun switchAndWait(force: Boolean, deadlineMs: Long) {
        val l = CountDownLatch(1); launchMain { startCamera(force); l.countDown() }
        try { l.await((deadlineMs - System.currentTimeMillis()).coerceAtLeast(0L), TimeUnit.MILLISECONDS) } catch (_: Exception) {}
        var n = 0; while (n < 40 && backend?.ready != true && System.currentTimeMillis() < deadlineMs) {
            try { Thread.sleep(100) } catch (_: Exception) {}; n++
        }
        // Let auto AE/AWB converge on the fresh camera. The front sensor is far slower in low light
        // (under-converged = blue/dark), so give it longer; the back locks quickly. Never exceed the deadline.
        val convergeMs = (deadlineMs - System.currentTimeMillis()).coerceAtLeast(0L)
        if (convergeMs > 0) {
            try { Thread.sleep(minOf(convergeMs, if (frontFacing) 2500 else 700)) } catch (_: Exception) {}
        }
    }

    // ---------------- controls ----------------

    /**
     * GET /?<key>=<value> (proxied as /api/video/control):
     *   torch=on|off|toggle   focus_distance=<0..1|-1>   focus_lock=<on|off>
     *   exposure=<ev>   zoom=<ratio>
     *   camera=<id>|front|back|toggle   resolution=WxH   api=auto|camerax|camera1
     */
    /** Last accepted client timestamp per control key. */
    private val controlTimestamps = HashMap<String, Long>()

    /** True unless [ts] is older-or-equal to the last one accepted for [key] (0 = no ordering info). */
    private fun acceptControl(key: String, ts: Long): Boolean {
        if (ts == 0L) return true
        if (ts <= (controlTimestamps[key] ?: 0L)) return false
        controlTimestamps[key] = ts
        return true
    }

    // Synchronized so the timestamp check and the (async) dispatch stay ordered per request.
    @Synchronized
    private fun handleRemoteControl(key: String, value: String, ts: Long = 0L) {
        if (!acceptControl(key, ts)) return
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        // Use the stored camera preference key when persisting per-camera settings so
        // reads from getStreamSettings() (which uses the saved `camera_id`) match.
        val storedCameraPref = prefs.getString(PREF_CAMERA_ID, null)
        val id = storedCameraPref ?: camId()
        // physical id fallback (if id is "logical:physical" this extracts physical)
        val physicalId = id.substringAfter(':', id)
        when (key) {
            "night_mode" -> {
                val next = when (value.lowercase()) {
                    "on", "true", "1" -> true
                    "off", "false", "0" -> false
                    else -> return
                }
                NightMode.clearNightSightOverride()
                setNightModeSelected(next)
                recheckAutoNightAfterManual()
            }
            // Temporary Night-sight choice while Auto Night-sight mode owns the switch. It expires
            // automatically on the next automatic night/day transition.
            "night_mode_override" -> {
                val next = when (value.lowercase()) {
                    "on", "true", "1" -> true
                    "off", "false", "0" -> false
                    "clear", "auto", "none" -> null
                    else -> return
                }
                val autoOwns = AutoNightMode.isSwitchingEnabled(this) &&
                    AutoNightMode.isEnabled(this) &&
                    AutoNightMode.currentDark() != null
                if (autoOwns) {
                    NightMode.setNightSightOverride(next)
                    applyGrayscaleState()
                    applyNightModeActive(NightMode.isActive(this))
                } else {
                    NightMode.clearNightSightOverride()
                    if (next != null) {
                        setNightModeSelected(next)
                        recheckAutoNightAfterManual()
                    } else {
                        applyNightModeActive(NightMode.isActive(this))
                    }
                }
                Log.i(TAG, "Night-sight override=${next ?: "auto"}")
            }
            "night_exposure" -> {
                val camera = camId()
                val manual = NightMode.manualExposure(this, camera) ?: return
                val ms = value.trim().toFloatOrNull()?.toLong()
                    ?.coerceIn(manual.minExposureMs, manual.maxExposureMs)
                    ?: return
                NightMode.setExposureMs(this, camera, ms)
                if (nightModeEnabled) debouncedStartCamera(force = true)
            }
            "night_iso" -> {
                val camera = camId()
                val manual = NightMode.manualExposure(this, camera) ?: return
                val iso = value.trim().toIntOrNull()
                    ?.coerceIn(manual.minIso, manual.maxIso)
                    ?: return
                NightMode.setIso(this, camera, iso)
                if (nightModeEnabled) debouncedStartCamera(force = true)
            }
            "auto_night_mode" -> {
                var mode = AutoNightMode.normalizeMode(value)
                if (mode != AutoNightMode.MODE_OFF) {
                    if (mode == AutoNightMode.MODE_LUX && !AutoNightMode.hasLightSensor(this)) {
                        Log.w(TAG, "Ignoring auto_night_mode=$mode: no ambient light sensor")
                        mode = AutoNightMode.MODE_OFF
                    } else if (mode == AutoNightMode.MODE_CAMERA_AE &&
                        NightMode.torchMode(this) == NightMode.TORCH_MODE_ALWAYS &&
                        !onDemandMode()
                    ) {
                        Log.w(TAG, "Ignoring auto_night_mode=camera_ae: always-on torch would blind the meter")
                        return
                    } else if (!NightMode.supports(this, camId())) {
                        Log.w(TAG, "Ignoring auto_night_mode=$mode: ${camId()} has no night-mode still pipeline")
                        mode = AutoNightMode.MODE_OFF
                    }
                    val needsLocation = AutoNightMode.modeIncludesGps(mode) &&
                        !AutoNightMode.hasLocationPermission(this)
                    if (needsLocation) {
                        // Keep the selection and ask from an activity. A service cannot show the
                        // runtime permission dialog, so the notification opens MainActivity.
                        Log.w(TAG, "auto_night_mode=$mode is waiting for location permission")
                        postLocationPermissionNotification()
                    } else {
                        cancelLocationPermissionNotification(this)
                    }
                }
                // A different trigger is a new automation context; drop any temporary grayscale
                // override from the previous mode.
                NightMode.clearGrayscaleOverride()
                NightMode.clearNightSightOverride()
                AutoNightMode.setMode(this, mode)
                applyNightModeActive(NightMode.isActive(this))
                if (mode == AutoNightMode.MODE_OFF) {
                    // The GPS prompt is only needed while a GPS mode is selected; the non-off
                    // branch above cancels it when location is already granted, so off must too.
                    cancelLocationPermissionNotification(this)
                    autoNightScheduleOn = null
                    AutoNightMode.setCurrentDark(null)
                    applyGrayscaleState()
                    endAutoFlashCycle()
                    stopAlwaysTorch()
                    launchMain { stopCameraWhenIdle() }
                } else {
                    if (AutoNightMode.modeIncludesCameraAe(mode)) {
                        launchMain {
                            if (captureRunning) {
                                // Camera1 supplies luma only through its preview callback. An
                                // H.264-only session has none until it is rebuilt; CameraX always
                                // reports AE and luma from its analysis use case.
                                if (backend is Camera1Capture && runningSession?.demand?.nv21 != true) {
                                    debouncedStartCamera(force = true)
                                }
                            } else {
                                startCameraIfNeeded()
                            }
                        }
                    } else {
                        launchMain { stopCameraWhenIdle() }
                    }
                    lifecycleScope.launch(Dispatchers.IO) { evaluateAutoNightMode() }
                }
            }
            "auto_night_switching" -> {
                val enabled = when (value.lowercase()) {
                    "on", "true", "1" -> true
                    "off", "false", "0" -> false
                    else -> return
                }
                AutoNightMode.setSwitchingEnabled(this, enabled)
                NightMode.clearNightSightOverride()
                applyNightModeActive(NightMode.isActive(this))
                if (AutoNightMode.isEnabled(this)) {
                    lifecycleScope.launch(Dispatchers.IO) { evaluateAutoNightMode() }
                }
            }
            "auto_night_offset" -> {
                val minutes = value.trim().toIntOrNull() ?: return
                AutoNightMode.setOffsetMinutes(this, minutes)
                if (AutoNightMode.modeIncludesGps(AutoNightMode.mode(this))) {
                    lifecycleScope.launch(Dispatchers.IO) { evaluateAutoNightMode() }
                }
            }
            "auto_night_lux" -> {
                val lux = value.trim().toIntOrNull()
                    ?: value.trim().toFloatOrNull()?.let { Math.round(it) }
                    ?: return
                AutoNightMode.setLuxThreshold(this, lux)
                if (AutoNightMode.modeIncludesLux(AutoNightMode.mode(this))) {
                    lifecycleScope.launch(Dispatchers.IO) { evaluateAutoNightMode() }
                }
            }
            "auto_night_schedule_start" -> {
                val start = parseClockMinutes(value) ?: return
                AutoNightMode.setSchedule(this, start, AutoNightMode.scheduleEndMinutes(this))
                if (AutoNightMode.modeIncludesSchedule(AutoNightMode.mode(this))) {
                    lifecycleScope.launch(Dispatchers.IO) { evaluateAutoNightMode() }
                }
            }
            "auto_night_schedule_end" -> {
                val end = parseClockMinutes(value) ?: return
                AutoNightMode.setSchedule(this, AutoNightMode.scheduleStartMinutes(this), end)
                if (AutoNightMode.modeIncludesSchedule(AutoNightMode.mode(this))) {
                    lifecycleScope.launch(Dispatchers.IO) { evaluateAutoNightMode() }
                }
            }
            "auto_night_camera_ae_threshold" -> {
                val percent = value.trim().toIntOrNull() ?: return
                AutoNightMode.setCameraAeThreshold(this, percent)
                if (AutoNightMode.modeIncludesCameraAe(AutoNightMode.mode(this))) {
                    lifecycleScope.launch(Dispatchers.IO) { evaluateAutoNightMode() }
                }
            }
            "auto_night_camera_ae_exit_luma" -> {
                val luma = value.trim().toIntOrNull() ?: return
                AutoNightMode.setCameraAeExitLuma(this, luma)
                if (AutoNightMode.modeIncludesCameraAe(AutoNightMode.mode(this))) {
                    lifecycleScope.launch(Dispatchers.IO) { evaluateAutoNightMode() }
                }
            }
            "night_torch_mode" -> {
                val mode = NightMode.normalizeTorchMode(value)
                // Motion flashes need an always-on camera with motion detection enabled.
                if (mode == NightMode.TORCH_MODE_MOTION && !motionDetectionConfigured()) {
                    Log.w(TAG, "Ignoring night_torch_mode=motion: motion detection is not enabled")
                    NightMode.setTorchMode(this, NightMode.TORCH_MODE_OFF)
                    stopAlwaysTorch()
                    endAutoFlashCycle()
                    return
                }
                // Camera AE can use the always torch in On demand (the decision is latched for the
                // session). In always-on modes the torch would blind the meter permanently.
                if (mode == NightMode.TORCH_MODE_ALWAYS &&
                    AutoNightMode.mode(this) == AutoNightMode.MODE_CAMERA_AE &&
                    !onDemandMode()
                ) {
                    Log.w(TAG, "Ignoring night_torch_mode=always: Camera AE cannot meter through the torch")
                    NightMode.setTorchMode(this, NightMode.TORCH_MODE_OFF)
                    stopAlwaysTorch()
                    return
                }
                NightMode.setTorchMode(this, mode)
                if (mode != NightMode.TORCH_MODE_MOTION) endAutoFlashCycle()
                if (mode != NightMode.TORCH_MODE_ALWAYS) stopAlwaysTorch()
                lifecycleScope.launch(Dispatchers.IO) { evaluateAutoNightMode() }
            }
            "night_auto_flash" -> {
                val next = when (value.lowercase()) {
                    "on", "true", "1" -> true
                    "off", "false", "0" -> false
                    else -> return
                }
                if (next && !motionDetectionConfigured()) {
                    Log.w(TAG, "Ignoring night_auto_flash=on: motion detection is not enabled")
                    NightMode.setTorchMode(this, NightMode.TORCH_MODE_OFF)
                    return
                }
                val mode = if (next) NightMode.TORCH_MODE_MOTION else NightMode.TORCH_MODE_OFF
                NightMode.setTorchMode(this, mode)
                stopAlwaysTorch()
                if (next) {
                    if (nightModeEnabled && motionMonitor?.detector?.active == true) {
                        startAutoFlashCycle()
                    }
                } else {
                    endAutoFlashCycle()
                }
            }
            "night_auto_flash_seconds" -> {
                val seconds = value.trim().toIntOrNull() ?: return
                NightMode.setAutoFlashSeconds(this, seconds)
            }
            "torch" -> {
                val nightTorch = if (nightModeEnabled && nightCaptureReady) nightCapture?.getTorch() else null
                val current = nightTorch ?: backend?.getTorch()
                    ?: (prefs.getString(PREF_CAMERA_TORCH, "off") == "on")
                val next = when (value.lowercase()) {
                    "on" -> true
                    "off" -> false
                    "toggle" -> !current
                    else -> return
                }
                // Persist before opening the camera: applyStored() reads this pref while the
                // backend is being set up, which is what makes the torch survive the camera
                // restarts that happen every time a stream starts or stops.
                prefs.edit { putString(PREF_CAMERA_TORCH, if (next) "on" else "off") }
                refreshFlashSuppression()
                launchMain {
                    awaitCameraSettled()
                    if (next && !captureRunning) {
                        // Nothing is streaming, so there is no backend to talk to. Open the camera
                        // just for the torch and record that this session is ours to close.
                        cameraHeldForTorch = true
                        startCamera(force = true)
                    }
                    applyTorch(next)
                    // A manual toggle can land while the camera is still settling; enableTorch
                    // then reports "Camera is not active" without a retry of its own.
                    if (next) scheduleVerifyTorchRestored()
                    if (!next && cameraHeldForTorch) {
                        cameraHeldForTorch = false
                        stopCameraWhenIdle()
                    }
                }
            }
            "torch_strength" -> {
                val level = TorchStrengthPolicy.sanitize(value.trim().toIntOrNull() ?: return)
                prefs.edit { putString(PREF_TORCH_STRENGTH, level.toString()) }
                // Re-apply immediately if the torch is already on; otherwise it takes effect next on.
                val torchOn = deviceTorchOn || (backend?.getTorch() == true)
                if (torchOn) launchMain { applyTorch(true) }
            }
            "siren" -> {
                val next = when (value.trim().lowercase()) {
                    "on", "true", "1", "start" -> true
                    "off", "false", "0", "stop" -> false
                    "toggle" -> !siren.isRunning()
                    else -> return
                }
                setSiren(next)
                if (next) {
                    val seconds = prefs.getString(PREF_SIREN_DURATION, "0")?.toIntOrNull() ?: 0
                    if (seconds > 0) armSirenAutoStop(seconds)
                }
            }
            "siren_duration_seconds" -> {
                val seconds = value.trim().toIntOrNull()?.coerceIn(0, 3600) ?: return
                prefs.edit { putString(PREF_SIREN_DURATION, seconds.toString()) }
                if (siren.isRunning() && seconds > 0) armSirenAutoStop(seconds)
            }
            "exposure" -> {
                // Clamp to the sensor's advertised steps: an index the device does not accept is
                // dropped asynchronously by CameraX/Camera1, so the panel would show a shift that
                // never happened.
                val requested = value.toIntOrNull() ?: return
                val info = ExposureCompensation.forCamera(this, id)
                val ev = info?.clamp(requested) ?: requested
                if (info != null && ev != requested) {
                    Log.w(TAG, "exposure $requested clamped to $ev (range ${info.range})")
                }
                prefs.edit { putString("exposure_$id", ev.toString()) }
                if (physicalId.isNotBlank() && physicalId != id) prefs.edit { putString("exposure_$physicalId", ev.toString()) }
                launchMain { backend?.setExposure(ev) }
            }
            "fps_min" -> {
                // The AE target range is baked into the use cases when the camera binds, so a new
                // floor needs a rebind. Stored clamped to the current ceiling; the value is
                // coarse, so a restart is cheap.
                val ceiling = streamFps()
                val requested = value.trim().toIntOrNull()?.coerceIn(1, 60) ?: return
                val fps = requested.coerceAtMost(ceiling)
                prefs.edit { putString(PREF_STREAM_FPS_MIN, fps.toString()) }
                Log.i(TAG, "low-light FPS floor=$fps (ceiling $ceiling)")
                if (captureRunning) debouncedStartCamera(force = true)
            }
            "low_light_exposure" -> {
                val ms = LowLightExposure.parse(value) ?: return
                prefs.edit { putString(LowLightExposure.PREF, ms.toString()) }
                launchMain { backend?.setLowLightExposure(ms) }
            }
            "zoom" -> {
                val requested = value.toFloatOrNull()?.takeIf { it.isFinite() && it > 0f } ?: return
                // A direct HTTP request must obey the active camera's real range just like the
                // slider. If the backend is not bound yet, keep the valid positive value;
                // applyStored() clamps it once the camera reports its range.
                val z = backend?.zoomRange()?.clamp(requested) ?: requested
                val zStr = String.format(Locale.US, "%.1f", z)
                prefs.edit { putString("zoom_$id", zStr) }
                if (physicalId.isNotBlank() && physicalId != id) prefs.edit { putString("zoom_$physicalId", zStr) }
                launchMain { backend?.setZoom(z) }
            }
            "focus_distance" -> {
                val f = value.toFloatOrNull() ?: return
                // Any explicit distance choice (including -1/Auto) takes focus out of lock mode.
                prefs.edit {
                    remove("focus_lock_$id")
                    if (physicalId.isNotBlank() && physicalId != id) remove("focus_lock_$physicalId")
                    remove("focus_lock_distance_$id")
                    if (physicalId.isNotBlank() && physicalId != id) remove("focus_lock_distance_$physicalId")
                    if (f < 0f) {
                        remove("focus_$id")
                        if (physicalId.isNotBlank() && physicalId != id) remove("focus_$physicalId")
                    } else {
                        putString("focus_$id", f.coerceIn(0f, 1f).toString())
                        if (physicalId.isNotBlank() && physicalId != id) {
                            putString("focus_$physicalId", f.coerceIn(0f, 1f).toString())
                        }
                    }
                }
                launchMain { backend?.setManualFocus(f) }
            }
            "focus_lock" -> {
                val locked = when (value.lowercase()) {
                    "on", "true", "1" -> true
                    "off", "false", "0" -> false
                    else -> return
                }
                // Locking is a freeze at the current lens position, not a manual distance, so it
                // replaces (and clears) any stored focus_distance and any older saved position.
                prefs.edit {
                    listOf("focus_lock_$id", "focus_lock_$physicalId")
                        .filter { it != "focus_lock_" }
                        .distinct()
                        .forEach { if (locked) putString(it, "true") else remove(it) }
                    listOf("focus_lock_distance_$id", "focus_lock_distance_$physicalId")
                        .filter { it != "focus_lock_distance_" }
                        .distinct()
                        .forEach { remove(it) }
                    if (locked) {
                        remove("focus_$id")
                        if (physicalId.isNotBlank() && physicalId != id) remove("focus_$physicalId")
                    }
                }
                if (!locked) {
                    launchMain { backend?.setFocusLock(false) }
                    return
                }
                launchMain {
                    val b = backend ?: return@launchMain
                    b.setFocusLock(true)
                    // The lens position is reported in capture results, which can arrive a frame or
                    // two after the lock request. Retry briefly so a restart can restore the exact
                    // position instead of freezing the new session's default.
                    repeat(6) { attempt ->
                        if (backend !== b || prefs.getString("focus_lock_$id", "false") != "true") {
                            return@launchMain
                        }
                        val distance = b.currentFocusDistance()
                        if (distance != null && distance.isFinite()) {
                            prefs.edit {
                                putString("focus_lock_distance_$id", distance.toString())
                                if (physicalId.isNotBlank() && physicalId != id) {
                                    putString("focus_lock_distance_$physicalId", distance.toString())
                                }
                            }
                            return@launchMain
                        }
                        if (attempt < 5) kotlinx.coroutines.delay(250)
                    }
                    Log.w(TAG, "focus lock: no focus distance available to save")
                }
            }
            "focus_refocus" -> {
                // Explicit one-shot recovery for old cameras whose restore scan failed: run AF now
                // and keep the lock if one is active. The web UI exposes this as "Re-focus now".
                launchMain { backend?.refocusAndHold() }
            }
            "snapshot_res" -> {
                if (value == "max" || value == "stream") {
                    val prefs = PreferenceManager.getDefaultSharedPreferences(this)
                    // The selected camera can be stored as a logical token ("0:2") while the
                    // snapshot path uses the openable id ("2"), so write every alias. Otherwise
                    // the dropdown can show one mode while /video/snapshot reads another key and
                    // silently falls back to "max".
                    val bases = linkedSetOf<String>()
                    fun addBasis(id: String?) {
                        if (id.isNullOrBlank()) return
                        bases.add(id)
                        val phys = id.substringAfter(':', id)
                        if (phys.isNotBlank()) bases.add(phys)
                    }
                    addBasis(id)
                    addBasis(camId())
                    prefs.edit { bases.forEach { putString("snapshot_res_$it", value) } }
                    // A cached image may be the other resolution; force the next request to capture
                    // with the mode the dropdown now shows.
                    snapCache.clear()
                }
            }
            "camera" -> {
                val keepTorchOn = backend?.getTorch() == true
                val target = resolveCamera(value) ?: return
                CameraLightMeter.reset()
                NightMode.clearNightSightOverride()
                NightMode.clearGrayscaleOverride()
                selectCamera(target.first, target.second)
                refreshTorchStrengthMaxLevel()
                // Save the original value (e.g. "1:3") so the dropdown can match it;
                // selectedCameraId may be the bare physical ID (e.g. "3") used by CameraX.
                // Persist the canonical camera id (what camId() will return) so per-camera
                // preferences are stored/loaded under the same key format.
                prefs.edit {
                    putString(PREF_CAMERA_ID, camId())
                }
                launchMain {
                    awaitCameraSettled()
                    if (captureRunning) {
                        debouncedStartCamera(force = true)
                        if (keepTorchOn) backend?.setTorch(true)
                    }
                }
            }
            "resolution" -> {
                when {
                    value in listOf("low", "medium", "high") -> {
                        // A preset only takes effect when no explicit size is selected, so clear
                        // any saved WxH; otherwise desiredSize() would keep using the old size.
                        prefs.edit {
                            putString("camera_resolution", value)
                            putString("stream_res", "auto")
                        }
                        debouncedStartCamera()
                    }
                    value == "auto" || value == "max" -> {
                        prefs.edit { putString("stream_res", "auto") }
                        debouncedStartCamera()
                    }
                    else -> {
                        val m = Regex("^(\\d+)x(\\d+)$").find(value) ?: return
                        val w = m.groupValues[1].toIntOrNull()
                        val h = m.groupValues[2].toIntOrNull()
                        if (w == null || h == null || w <= 0 || h <= 0) return
                        // Store the normalised size the stream will actually use, so /info.json
                        // reports exactly what the user selected.
                        prefs.edit { putString("stream_res", "${w}x${h}") }
                        debouncedStartCamera()
                    }
                }
            }
            // Main stream encoder settings. MediaCodec only reads bitrate, bitrate mode and
            // keyframe interval at configure time, so a change rebuilds the encoder via a restart.
            "stream_bitrate" -> {
                val raw = value.trim().lowercase()
                if (raw == StreamEncoding.AUTO) {
                    prefs.edit { putString(StreamEncoding.PREF_BITRATE, StreamEncoding.AUTO) }
                } else {
                    val kbps = raw.toIntOrNull()
                        ?.takeIf { it in StreamEncoding.MIN_BITRATE_KBPS..StreamEncoding.MAX_BITRATE_KBPS }
                        ?: return
                    prefs.edit { putString(StreamEncoding.PREF_BITRATE, kbps.toString()) }
                }
                debouncedStartCamera()
            }
            "stream_bitrate_mode" -> {
                val mode = value.trim().lowercase()
                if (mode != StreamEncoding.MODE_VBR && mode != StreamEncoding.MODE_CBR) return
                prefs.edit { putString(StreamEncoding.PREF_BITRATE_MODE, mode) }
                debouncedStartCamera()
            }
            "stream_keyframe_interval" -> {
                val sec = value.toIntOrNull()
                    ?.takeIf { it in StreamEncoding.MIN_KEYFRAME_INTERVAL_SEC..StreamEncoding.MAX_KEYFRAME_INTERVAL_SEC }
                    ?: return
                prefs.edit { putString(StreamEncoding.PREF_KEYFRAME_INTERVAL, sec.toString()) }
                debouncedStartCamera()
            }
            // Spatial denoising runs in the GL pipe, so it applies live without restarting the
            // camera or rebuilding the encoder. The level is persisted and exposed in /info.json.
            "stream_denoise" -> {
                val level = NoiseReduction.parse(value) ?: return
                prefs.edit { putString(NoiseReduction.PREF, level.toString()) }
                applyDenoiseState()
                Log.i(TAG, "Noise reduction level=$level effective=${effectiveDenoise()} " +
                    "glPipe=${glPipe != null} cameraXGlPipe=${cameraXGlPipe != null}")
            }
            // Grayscale Night Mode is a post-processing switch shared by the GL video pipe and the
            // still encoders. The still loop reads the pref each time it processes a JPEG, so no
            // pipeline restart is needed when it changes.
            "night_grayscale" -> {
                val next = when (value.lowercase()) {
                    "on", "true", "1" -> true
                    "off", "false", "0" -> false
                    else -> return
                }
                NightMode.setGrayscaleEnabled(this, next)
                applyGrayscaleState()
                Log.i(TAG, "Grayscale night mode=$next " +
                    "glPipe=${glPipe != null} cameraXGlPipe=${cameraXGlPipe != null}")
            }
            // Lens to use while the automatic trigger says it is dark ("off" or empty disables it).
            "night_lens" -> {
                val next = NightLens.normalize(value)
                val previous = NightLens.nightCamera(this)
                if (next == null && previous != null) {
                    // Turning the feature off at night: go back to the lens it replaced.
                    val current = prefs.getString(PREF_CAMERA_ID, null) ?: camId()
                    val restore = NightLens.dayCamera(this)
                    NightLens.setNightCamera(this, null)
                    nightLensLastDark = null
                    if (current == previous && restore != null && restore != previous) {
                        handleRemoteControl("camera", restore)
                    }
                } else {
                    NightLens.setNightCamera(this, next)
                    nightLensLastDark = null
                    lifecycleScope.launch(Dispatchers.IO) { evaluateAutoNightMode() }
                }
                Log.i(TAG, "Night lens=${next ?: "off"}")
            }
            "night_grayscale_follow" -> {
                val next = when (value.lowercase()) {
                    "on", "true", "1" -> true
                    "off", "false", "0" -> false
                    else -> return
                }
                NightMode.setGrayscaleFollowEnabled(this, next)
                NightMode.clearGrayscaleOverride()
                applyGrayscaleState()
                Log.i(TAG, "Auto grayscale=$next")
            }
            // Temporary manual grayscale choice while Auto grayscale owns the switch. It expires
            // automatically on the next automatic night/day transition.
            "night_grayscale_override" -> {
                val next = when (value.lowercase()) {
                    "on", "true", "1" -> true
                    "off", "false", "0" -> false
                    "clear", "auto", "none" -> null
                    else -> return
                }
                val autoOwns = NightMode.isGrayscaleFollowEnabled(this) &&
                    AutoNightMode.isEnabled(this) &&
                    AutoNightMode.currentDark() != null
                if (autoOwns) {
                    NightMode.setGrayscaleOverride(next)
                } else if (next != null) {
                    // The trigger is not currently driving grayscale, so the manual setting is the
                    // visible switch. Keep the control working in every state.
                    NightMode.setGrayscaleEnabled(this, next)
                }
                applyGrayscaleState()
                Log.i(TAG, "Grayscale override=${next ?: "auto"}")
            }
            // Burned-in OSD. The renderer re-reads these preferences once per second, so changes
            // apply to MJPEG, the GL surface path and the CPU H.264 path without a restart.
            "osd_enabled" -> {
                val next = CameraOsd.parseBoolean(value) ?: return
                prefs.edit { putBoolean(CameraOsd.PREF_ENABLED, next) }
            }
            "osd_time" -> {
                val next = CameraOsd.parseBoolean(value) ?: return
                prefs.edit { putBoolean(CameraOsd.PREF_TIME, next) }
            }
            "osd_date" -> {
                val next = CameraOsd.parseBoolean(value) ?: return
                prefs.edit { putBoolean(CameraOsd.PREF_DATE, next) }
            }
            "osd_battery" -> {
                val next = CameraOsd.parseBoolean(value) ?: return
                prefs.edit { putBoolean(CameraOsd.PREF_BATTERY, next) }
            }
            "osd_wifi" -> {
                val next = CameraOsd.parseBoolean(value) ?: return
                prefs.edit { putBoolean(CameraOsd.PREF_WIFI, next) }
            }
            "osd_temperature" -> {
                val next = CameraOsd.parseBoolean(value) ?: return
                prefs.edit { putBoolean(CameraOsd.PREF_TEMPERATURE, next) }
            }
            "osd_camera_name_enabled" -> {
                val next = CameraOsd.parseBoolean(value) ?: return
                prefs.edit { putBoolean(CameraOsd.PREF_CAMERA_NAME_ENABLED, next) }
            }
            "osd_camera_name" -> {
                prefs.edit { putString(CameraOsd.PREF_CAMERA_NAME, CameraOsd.sanitizeName(value)) }
            }
            "osd_background_alpha" -> {
                val next = CameraOsd.parseBackgroundAlpha(value) ?: return
                prefs.edit { putInt(CameraOsd.PREF_BACKGROUND_ALPHA, next) }
            }
            "masking_enabled" -> {
                val next = CameraOsd.parseBoolean(value) ?: return
                prefs.edit { putBoolean(PrivacySettings.PREF_ENABLED, next) }
                PrivacyMaskState.refresh(this)
                applyPrivacyMaskState()
            }
            "masking_zones" -> {
                val zones = PrivacySettings.parseZones(value)
                PrivacySettings.writeZones(prefs, zones)
                // A zones write always turns the feature on; the separate switch can still turn it off.
                prefs.edit { putBoolean(PrivacySettings.PREF_ENABLED, true) }
                PrivacyMaskState.refresh(this)
                applyPrivacyMaskState()
            }
            "eco_idle" -> {
                val next = CameraOsd.parseBoolean(value) ?: return
                prefs.edit { putBoolean(PREF_ECO_IDLE, next) }
                if (!next && EcoIdleState.active) {
                    EcoIdleState.active = false
                    applyEcoFps()
                }
            }
            // The preference listener takes or drops the wake and Wi-Fi locks.
            "keep_awake" -> {
                val next = CameraOsd.parseBoolean(value) ?: return
                prefs.edit { putBoolean(KeepAwake.PREF_ENABLED, next) }
            }
            "overheat_pause_c" -> {
                val threshold = OverheatProtection.parse(value) ?: return
                prefs.edit { putString(OverheatProtection.PREF, threshold.toString()) }
            }
            // RTSP sub stream and audio settings. The RTSP server reads them when a viewer
            // connects, so a change applies to the next connection (as the old Settings screen did).
            "rtsp_audio" -> {
                if (value.equals("true", true) || value.equals("false", true)) {
                    prefs.edit { putBoolean(RtspServer.PREF_AUDIO, value.toBoolean()) }
                }
            }
            "rtsp_sub_size" -> {
                val n = value.toIntOrNull()
                if (n != null && n in listOf(240, 360, 480, 720)) {
                    prefs.edit { putString(RtspServer.PREF_SUB_SIZE, n.toString()) }
                }
            }
            "rtsp_sub_fps" -> {
                val n = value.toIntOrNull()
                if (n != null && n in listOf(10, 15, 20, 30)) {
                    prefs.edit { putString(RtspServer.PREF_SUB_FPS, n.toString()) }
                }
            }
            "rtsp_sub_bitrate" -> {
                val n = value.toIntOrNull()
                if (n != null && n in listOf(300, 500, 800, 1200, 2000)) {
                    prefs.edit { putString(RtspServer.PREF_SUB_BITRATE, n.toString()) }
                }
            }
            "rotate" -> {
                val angle = value.toIntOrNull() ?: return
                // normalize to 0..359
                val norm = ((angle % 360) + 360) % 360
                // Persist rotate per-camera
                prefs.edit { putInt("camera_rotate_$id", norm) }
                if (physicalId.isNotBlank() && physicalId != id) prefs.edit { putInt("camera_rotate_$physicalId", norm) }
                // H.264 only supports 90° steps (the raw value is persisted verbatim for the MJPEG
                // pipeline, which rotates arbitrary angles). Apply the quantised value live to the
                // surface-mode GL pipes so they snap to the same steps the byte-buffer encoder uses.
                val q = quantizedRotation(norm)
                glPipe?.rotation = q
                cameraXGlPipe?.rotation = q
                // The surface encoder's frame follows the picture's shape, so a quarter turn needs
                // a new encoder (the byte-buffer encoder resizes itself per frame). Applies to both
                // the CameraX and Camera1 GL pipes. Not while recording: restarting the camera
                // would end the recording.
                val current = h264StreamingEncoder?.h264HardwareEncoder
                val camera1Pipe = glPipe
                val pipe = cameraXGlPipe ?: camera1Pipe
                if (pipe != null && current != null && localRecorder?.isRecording != true) {
                    val cameraSize = if (camera1Pipe != null && camera1Pipe.frameWidth > 0 && camera1Pipe.frameHeight > 0) {
                        Size(camera1Pipe.frameWidth, camera1Pipe.frameHeight)
                    } else {
                        desiredSize()
                    }
                    val target = surfaceEncoderSize(cameraSize)
                    if (target.width != current.width || target.height != current.height) debouncedStartCamera()
                }
            }
            "scale" -> {
                // Persist scale per-camera (string like "1.0")
                prefs.edit { putString("stream_scale_$id", value) }
                if (physicalId.isNotBlank() && physicalId != id) prefs.edit { putString("stream_scale_$physicalId", value) }
            }
            "contrast" -> {
                // Persist contrast per-camera
                prefs.edit { putString("camera_contrast_$id", value) }
                if (physicalId.isNotBlank() && physicalId != id) prefs.edit { putString("camera_contrast_$physicalId", value) }
            }
            "mirror" -> {
                if (value in listOf("true", "false")) {
                    prefs.edit { putString("mirror_$id", value) }
                    if (physicalId.isNotBlank() && physicalId != id) prefs.edit { putString("mirror_$physicalId", value) }
                    val enabled = value == "true"
                    glPipe?.mirror = enabled
                    cameraXGlPipe?.mirror = enabled
                }
            }
            "crop" -> {
                val raw = value.trim()
                val region = if (raw.equals("reset", true) || raw.equals("none", true) || raw.isEmpty()) {
                    null
                } else {
                    CropRegion.parse(raw) ?: return
                }
                CropRegion.write(prefs, id, region)
                glPipe?.crop = region
                cameraXGlPipe?.crop = region
                // A cached snapshot still has the previous crop/aspect; do not serve it after the
                // user changes the selection.
                snapCache.clear()
                // The surface encoder frame follows the crop's aspect ratio, so it needs rebuilding;
                // MJPEG and the byte-buffer H.264 path pick the new region up on the next frame.
                // Never restart while recording — that would end the clip.
                if (localRecorder?.isRecording != true) debouncedStartCamera()
            }
            "api" -> {
                if (value in listOf("auto", "camerax", "camera1")) {
                    prefs.edit { putString("capture_api", value) }
                    // Explicitly choosing CameraX again re-tests the device (clears the remembered
                    // CameraX starts without frames).
                    if (value != "camera1") forgetCameraXMisses(prefs)
                    debouncedStartCamera()
                }
            }
            "microphone" -> {
                if (MicrophoneSelection.select(this, value)) {
                    // The shared RTSP/recording capture is restarted on the newly selected input;
                    // the HTTP audio route picks it up the next time a client connects.
                    microphoneAudio.onMicrophoneChanged()
                    Log.i(TAG, "Microphone selected: $value")
                }
            }
            MotionMonitor.PREF_ENABLED -> {
                // Backwards compatibility for clients that still send the old Record on Motion
                // checkbox: on means motion clips, off means the camera sleeps until a viewer.
                val enabled = when (value.lowercase()) {
                    "true", "on", "1" -> true
                    "false", "off", "0" -> false
                    else -> return
                }
                val mode = if (enabled) MotionMonitor.MODE_MOTION else MotionMonitor.MODE_OFF
                prefs.edit {
                    putBoolean(MotionMonitor.PREF_ENABLED, enabled)
                    putString(MotionMonitor.PREF_MODE, mode)
                    putBoolean(MotionMonitor.PREF_NOTIFY, enabled)
                    if (enabled) putBoolean(OnvifConfig.PREF_ENABLED, true)
                }
                motionMonitor?.onSettingsChanged()
                applyRecordingMode(mode)
            }
            MotionMonitor.PREF_MODE -> {
                val mode = MotionMonitor.normalizeMode(value) ?: return
                // On demand forces notifications off; the other modes keep the independent
                // Notify on event switch. Legacy Notify turns it on.
                val storedNotify = prefs.getBoolean(
                    MotionMonitor.PREF_NOTIFY,
                    MotionMonitor.legacyNotifyDefault(prefs.getString(MotionMonitor.PREF_MODE, null), mode),
                )
                val notify = when {
                    mode == MotionMonitor.MODE_OFF -> false
                    MotionMonitor.isLegacyNotifyMode(value) -> true
                    else -> storedNotify
                }
                prefs.edit {
                    putString(MotionMonitor.PREF_MODE, mode)
                    putBoolean(MotionMonitor.PREF_ENABLED, mode != MotionMonitor.MODE_OFF)
                    putBoolean(MotionMonitor.PREF_NOTIFY, notify)
                    // Notify on event is delivered over ONVIF, so keep its switch on when the
                    // notification option is enabled.
                    if (notify) putBoolean(OnvifConfig.PREF_ENABLED, true)
                }
                // Always-on and scheduled camera modes keep the camera and encoder running; enable
                // the eco frame rate on selection so a phone that does not handle full-rate encoding
                // avoids overheating (it stays user-editable under Stream → Device Safety).
                val alwaysOnCamera = mode == MotionMonitor.MODE_ALWAYS_ON ||
                    mode == MotionMonitor.MODE_MOTION ||
                    mode == MotionMonitor.MODE_CONTINUOUS ||
                    mode == MotionMonitor.MODE_SCHEDULED
                if (alwaysOnCamera && !prefs.getBoolean(PREF_ECO_IDLE, false)) {
                    prefs.edit { putBoolean(PREF_ECO_IDLE, true) }
                    recordLog(
                        AppLogSource.RECORDING,
                        "Camera mode enabled eco frame rate to reduce overheating",
                    )
                }
                motionMonitor?.onSettingsChanged()
                applyRecordingMode(mode)
                ensureNotificationModels()
            }
            MotionMonitor.PREF_NOTIFY -> {
                val requested = when (value.lowercase()) {
                    "true", "on", "1" -> true
                    "false", "off", "0" -> false
                    else -> return
                }
                val mode = MotionMonitor.modeFor(this)
                val enabled = if (mode == MotionMonitor.MODE_OFF) false else requested
                // Motion notifications are delivered over ONVIF, so checking Notify on event
                // turns the ONVIF switch on instead of silently leaving it unavailable.
                val enableOnvif = requested && enabled
                val wasDetecting = motionMonitor?.motionDetection == true
                prefs.edit {
                    putBoolean(MotionMonitor.PREF_NOTIFY, enabled)
                    if (enableOnvif) putBoolean(OnvifConfig.PREF_ENABLED, true)
                }
                if (enableOnvif) {
                    startOnvifIfEnabled()
                    ensureNotificationModels()
                }
                motionMonitor?.refreshAnalysisFrames()
                val nowDetecting = motionMonitor?.motionDetection == true
                if (wasDetecting != nowDetecting) motionMonitor?.onSettingsChanged()
            }
            OnvifConfig.PREF_ENABLED -> {
                val enabled = when (value.lowercase()) {
                    "true", "on", "1" -> true
                    "false", "off", "0" -> false
                    else -> return
                }
                // ONVIF carries the events Notify on event promises, so turning the switch off
                // also clears that setting. Motion clips still records on motion.
                val wasDetecting = motionMonitor?.motionDetection == true
                prefs.edit {
                    putBoolean(OnvifConfig.PREF_ENABLED, enabled)
                    if (!enabled) putBoolean(MotionMonitor.PREF_NOTIFY, false)
                }
                if (enabled) {
                    startOnvifIfEnabled()
                    ensureNotificationModels()
                } else {
                    stopOnvif()
                }
                motionMonitor?.refreshAnalysisFrames()
                val nowDetecting = motionMonitor?.motionDetection == true
                if (wasDetecting != nowDetecting) motionMonitor?.onSettingsChanged()
                if (!nowDetecting) onvifServer?.setMotion(false)
            }
            MotionMonitor.PREF_SENSITIVITY -> {
                val sensitivity = value.toIntOrNull()?.coerceIn(1, 10) ?: return
                prefs.edit { putString(MotionMonitor.PREF_SENSITIVITY, sensitivity.toString()) }
                motionMonitor?.onSettingsChanged()
            }
            "motion_zones" -> {
                val zones = MotionZoneSettings.parseZones(value)
                MotionZoneSettings.writeZones(prefs, zones)
                motionMonitor?.onSettingsChanged()
            }
            RecordingEventConfig.PREF -> {
                RecordingEventConfig.write(prefs, RecordingEventConfig.parse(value))
                ensureRecordingEventModels()
                motionMonitor?.refreshAnalysisFrames()
                soundMonitor?.onSettingsChanged()
            }
            ScheduledRecordingPolicy.PREF_START -> {
                val minutes = MotionArmingPolicy.parseClock(value, -1)
                if (minutes < 0) return
                prefs.edit { putString(ScheduledRecordingPolicy.PREF_START, MotionArmingPolicy.formatClock(minutes)) }
                if (MotionMonitor.modeFor(this) == MotionMonitor.MODE_SCHEDULED) updateScheduledRecording()
            }
            ScheduledRecordingPolicy.PREF_END -> {
                val minutes = MotionArmingPolicy.parseClock(value, -1)
                if (minutes < 0) return
                prefs.edit { putString(ScheduledRecordingPolicy.PREF_END, MotionArmingPolicy.formatClock(minutes)) }
                if (MotionMonitor.modeFor(this) == MotionMonitor.MODE_SCHEDULED) updateScheduledRecording()
            }
            ScheduledRecordingPolicy.PREF_DAYS -> {
                val mask = value.toIntOrNull()?.let { if (it == 0) ScheduledRecordingPolicy.DEFAULT_DAYS else it and 0x7f }
                    ?: return
                prefs.edit { putInt(ScheduledRecordingPolicy.PREF_DAYS, mask) }
                if (MotionMonitor.modeFor(this) == MotionMonitor.MODE_SCHEDULED) updateScheduledRecording()
            }
            ScheduledStreamingPolicy.PREF_ENABLED -> {
                val enabled = CameraOsd.parseBoolean(value) ?: return
                setScheduledStreamingEnabled(enabled)
            }
            ScheduledStreamingPolicy.PREF_START -> {
                val minutes = MotionArmingPolicy.parseClock(value, -1)
                if (minutes < 0) return
                prefs.edit { putString(ScheduledStreamingPolicy.PREF_START, MotionArmingPolicy.formatClock(minutes)) }
                if (ScheduledStreamingPolicy.isEnabled(this)) updateScheduledStreaming()
            }
            ScheduledStreamingPolicy.PREF_END -> {
                val minutes = MotionArmingPolicy.parseClock(value, -1)
                if (minutes < 0) return
                prefs.edit { putString(ScheduledStreamingPolicy.PREF_END, MotionArmingPolicy.formatClock(minutes)) }
                if (ScheduledStreamingPolicy.isEnabled(this)) updateScheduledStreaming()
            }
            ScheduledStreamingPolicy.PREF_DAYS -> {
                val mask = value.toIntOrNull()?.let { if (it == 0) ScheduledStreamingPolicy.DEFAULT_DAYS else it and 0x7f }
                    ?: return
                prefs.edit { putInt(ScheduledStreamingPolicy.PREF_DAYS, mask) }
                if (ScheduledStreamingPolicy.isEnabled(this)) updateScheduledStreaming()
            }
            "motion_arm_schedule" -> {
                val next = CameraOsd.parseBoolean(value) ?: return
                prefs.edit { putBoolean(MotionMonitor.PREF_ARM_ENABLED, next) }
                motionMonitor?.onSettingsChanged()
            }
            "motion_arm_start" -> {
                val minutes = MotionArmingPolicy.parseClock(value, -1)
                if (minutes < 0) return
                prefs.edit { putString(MotionMonitor.PREF_ARM_START, MotionArmingPolicy.formatClock(minutes)) }
                motionMonitor?.onSettingsChanged()
            }
            "motion_arm_end" -> {
                val minutes = MotionArmingPolicy.parseClock(value, -1)
                if (minutes < 0) return
                prefs.edit { putString(MotionMonitor.PREF_ARM_END, MotionArmingPolicy.formatClock(minutes)) }
                motionMonitor?.onSettingsChanged()
            }
            "motion_arm_days" -> {
                val mask = value.toIntOrNull()?.let { if (it == 0) MotionMonitor.DEFAULT_ARM_DAYS else it and 0x7f }
                    ?: return
                prefs.edit { putInt(MotionMonitor.PREF_ARM_DAYS, mask) }
                motionMonitor?.onSettingsChanged()
            }
            "motion_cooldown_seconds" -> {
                val seconds = value.toIntOrNull()?.coerceIn(0, MotionMonitor.MAX_MOTION_COOLDOWN) ?: return
                prefs.edit { putString(MotionMonitor.PREF_MOTION_COOLDOWN, seconds.toString()) }
                motionMonitor?.onSettingsChanged()
            }
            "ml_detection" -> {
                val next = CameraOsd.parseBoolean(value) ?: return
                prefs.edit { putBoolean(MlDetectionSettings.PREF_NOTIFY_MOTION, next) }
                if (next) {
                    ensureNotificationModels()
                } else {
                    // Stop a raw motion state that this switch owns; object events clear on
                    // their own hold timer.
                    mlSessionPublished = false
                    onvifServer?.setMotion(false)
                }
                motionMonitor?.refreshAnalysisFrames()
            }
            "ml_confidence" -> {
                val percent = value.toIntOrNull()?.coerceIn(0, 100) ?: return
                prefs.edit { putString(MlDetectionSettings.PREF_CONFIDENCE, percent.toString()) }
            }
            "ml_people" -> {
                val next = CameraOsd.parseBoolean(value) ?: return
                prefs.edit { putBoolean(MlDetectionSettings.PREF_PEOPLE, next) }
                if (next) ensureObjectModel()
                motionMonitor?.refreshAnalysisFrames()
            }
            "ml_animals" -> {
                val next = CameraOsd.parseBoolean(value) ?: return
                prefs.edit { putBoolean(MlDetectionSettings.PREF_ANIMALS, next) }
                if (next) ensureObjectModel()
                motionMonitor?.refreshAnalysisFrames()
            }
            "ml_vehicles" -> {
                val next = CameraOsd.parseBoolean(value) ?: return
                prefs.edit { putBoolean(MlDetectionSettings.PREF_VEHICLES, next) }
                if (next) ensureObjectModel()
                motionMonitor?.refreshAnalysisFrames()
            }
            "ml_model_download" -> {
                objectModelStore.download()
            }
            "sound_detection" -> {
                val next = CameraOsd.parseBoolean(value) ?: return
                prefs.edit { putBoolean(SoundDetectionSettings.PREF_ENABLED, next) }
                if (next) {
                    if (soundModelStore.resolve() == null && SoundDetectionSettings.classification(prefs)) {
                        soundModelStore.download()
                    }
                    soundMonitor?.refresh()
                    startOnvifIfEnabled()
                } else {
                    soundMonitor?.refresh()
                }
            }
            "sound_threshold" -> {
                val percent = value.toIntOrNull()?.coerceIn(0, 100) ?: return
                prefs.edit { putString(SoundDetectionSettings.PREF_THRESHOLD, percent.toString()) }
            }
            "sound_adaptive_floor" -> {
                val next = CameraOsd.parseBoolean(value) ?: return
                prefs.edit { putBoolean(SoundDetectionSettings.PREF_ADAPTIVE, next) }
            }
            "sound_cooldown_seconds" -> {
                val seconds = value.toIntOrNull()?.coerceIn(0, 3600) ?: return
                prefs.edit { putString(SoundDetectionSettings.PREF_COOLDOWN, seconds.toString()) }
            }
            "sound_classification" -> {
                val next = CameraOsd.parseBoolean(value) ?: return
                prefs.edit { putBoolean(SoundDetectionSettings.PREF_CLASSIFY, next) }
                if (next && soundModelStore.resolve() == null) soundModelStore.download()
                soundMonitor?.refresh()
            }
            "sound_confidence" -> {
                val percent = value.toIntOrNull()?.coerceIn(0, 100) ?: return
                prefs.edit { putString(SoundDetectionSettings.PREF_CONFIDENCE, percent.toString()) }
            }
            "sound_model_download" -> {
                soundModelStore.download()
            }
            MotionMonitor.PREF_STOP_DELAY -> {
                val delay = value.toIntOrNull()?.coerceIn(0, MotionMonitor.MAX_STOP_DELAY) ?: return
                prefs.edit { putString(MotionMonitor.PREF_STOP_DELAY, delay.toString()) }
            }
            "ftp_enabled" -> {
                val next = CameraOsd.parseBoolean(value) ?: return
                prefs.edit { putBoolean(FtpSettings.PREF_ENABLED, next) }
            }
            "ftp_host" -> prefs.edit { putString(FtpSettings.PREF_HOST, value.trim()) }
            "ftp_port" -> {
                val port = value.toIntOrNull()?.coerceIn(1, 65535) ?: return
                prefs.edit { putString(FtpSettings.PREF_PORT, port.toString()) }
            }
            "ftp_user" -> prefs.edit { putString(FtpSettings.PREF_USER, value.trim()) }
            "ftp_password" -> {
                if (!SecureStorage(this).putSecureString(SecureStorage.KEY_FTP_PASSWORD, value)) {
                    recordLog(AppLogSource.SERVICE, "Secure storage unavailable; FTP password was not saved")
                }
            }
            "ftp_remote_path" -> {
                val path = value.trim().ifBlank { FtpSettings.DEFAULT_REMOTE_PATH }
                prefs.edit { putString(FtpSettings.PREF_REMOTE_PATH, path) }
            }
            "ftp_passive" -> {
                val next = CameraOsd.parseBoolean(value) ?: return
                prefs.edit { putBoolean(FtpSettings.PREF_PASSIVE, next) }
            }
            "ftp_tls" -> {
                val next = CameraOsd.parseBoolean(value) ?: return
                prefs.edit { putBoolean(FtpSettings.PREF_TLS, next) }
            }
            "ftp_delete_after_upload" -> {
                val next = CameraOsd.parseBoolean(value) ?: return
                prefs.edit { putBoolean(FtpSettings.PREF_DELETE_AFTER, next) }
            }
            "ftp_test" -> {
                FtpSettings.setStatus(this, "testing")
                FtpConnectionTester.test(this) { ok, message ->
                    FtpSettings.setStatus(this, if (ok) "connected" else "error", if (ok) null else message)
                }
            }
            RecordingsHelper.PREF_RECORD_AUDIO -> {
                val next = CameraOsd.parseBoolean(value) ?: return
                prefs.edit { putBoolean(RecordingsHelper.PREF_RECORD_AUDIO, next) }
            }
            MotionMonitor.PREF_SEGMENT_MINUTES -> {
                val minutes = value.toIntOrNull()
                    ?.coerceIn(MotionMonitor.MIN_SEGMENT_MINUTES, MotionMonitor.MAX_SEGMENT_MINUTES)
                    ?: return
                prefs.edit { putString(MotionMonitor.PREF_SEGMENT_MINUTES, minutes.toString()) }
            }
            MotionMonitor.PREF_STORAGE_LIMIT_PERCENT -> {
                val percent = value.toIntOrNull()
                    ?.coerceIn(MotionMonitor.MIN_STORAGE_LIMIT_PERCENT, MotionMonitor.MAX_STORAGE_LIMIT_PERCENT)
                    ?: return
                prefs.edit { putString(MotionMonitor.PREF_STORAGE_LIMIT_PERCENT, percent.toString()) }
                // Apply the new limit immediately instead of waiting for the next clip to finish.
                lifecycleScope.launch(Dispatchers.IO) {
                    try {
                        RecordingsHelper.trimOldest(this@StreamingService, percent) {
                            localRecorder?.currentRelativePath()
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "Storage cleanup failed: ${e.message}")
                    }
                }
            }
            RecordingsHelper.PREF_RETENTION_DAYS -> {
                // Saving the pref fires retentionPrefListener, which runs the purge right away.
                val days = RecordingsHelper.parseRetentionDays(value) ?: return
                prefs.edit { putString(RecordingsHelper.PREF_RETENTION_DAYS, days.toString()) }
            }
        }

        // Delegate to encoders for codec-specific controls
        encoders.forEach { encoder ->
            if (encoder.handleRemoteControl(key, value)) {
                if (key == "fps") applyEcoFps()
                return // Command was handled by an encoder
            }
        }
    }


    // ---------------- local recording ----------------

    fun startRecording(trigger: LocalRecorder.Trigger = LocalRecorder.Trigger.MANUAL): RecordingResponse {
        synchronized(recordingLock) {
            if (shutdownFinalizer.isClaimed) return Triple(false, "503 Service Unavailable",
                """{"error":"shutting_down","message":"The device is shutting down; recording cannot start"}"""
            )
            if (overheatPaused) return Triple(false, "503 Service Unavailable",
                """{"error":"overheated","message":"Recording is paused while the battery is too hot"}"""
            )
            if (localRecorder?.isRecording == true) return Triple(false, "409 Conflict",
                """{"error":"already_recording","message":"Recording is already in progress","uri":"${localRecorder?.recordingLocation() ?: ""}"}"""
            )

            // Make the camera deliver frames and initialize the H.264 encoder even with no viewers
            // connected; cleared once localRecorder takes over (or the start fails).
            recordingNeeded = true

            // Ensure camera and H.264 encoder are started on demand. Motion detection counts as an
            // active client, so checking hasActiveClients() alone would skip the restart needed to
            // create the H.264 encoder for a motion-triggered recording.
            var enc = h264StreamingEncoder?.h264HardwareEncoder
            if (!captureRunning || enc == null) {
                val latch = CountDownLatch(1)
                launchMain {
                    startCamera(force = true)
                    latch.countDown()
                }
                try { latch.await(3, TimeUnit.SECONDS) } catch (_: Exception) {}
            }

            var attempts = 0
            while (enc == null && attempts < 100) {
                try { Thread.sleep(100) } catch (_: Exception) {}
                enc = h264StreamingEncoder?.h264HardwareEncoder
                attempts++
            }

            if (enc == null) {
                recordingNeeded = false
                restoreNoViewerCameraState()
                return Triple(false, "503 Service Unavailable",
                    """{"error":"no_encoder","message":"Failed to initialize H.264 encoder"}"""
                )
            }

            return try {
                val audioSource = microphoneAudio.takeIf {
                    it.isAvailable() && RecordingsHelper.recordAudioEnabled(this)
                }
                val recorder = LocalRecorder(
                    this,
                    enc.width,
                    enc.height,
                    trigger,
                    audioSource,
                    onFinalized = { path -> FtpUploadScheduler.enqueue(this, path) },
                )
                recorder.start()
                enc.requestKeyFrame()
                synchronized(motionTagLock) {
                    // Shutdown may have claimed finalization while the encoder was starting.
                    // Do not attach a fresh recorder after it; close this one instead.
                    if (shutdownFinalizer.isClaimed) {
                        try { recorder.stop() } catch (_: Exception) {}
                        recordingNeeded = false
                        restoreNoViewerCameraState()
                        return Triple(false, "503 Service Unavailable",
                            """{"error":"shutting_down","message":"The device is shutting down; recording cannot start"}"""
                        )
                    }
                    if (trigger == LocalRecorder.Trigger.MOTION && pendingEventTags.isNotEmpty()) {
                        recorder.addDetectionTags(pendingEventTags)
                        pendingEventTags = emptyList()
                    }
                    synchronized(recorderStateLock) { localRecorder = recorder }
                }
                recordingNeeded = false
                clearRecordingProblem()
                Triple(true, "201 Created", recorder.statusJson())
            } catch (e: Exception) {
                Log.e(TAG, "startRecording failed", e)
                recordingNeeded = false
                restoreNoViewerCameraState()
                Triple(false, "500 Internal Server Error",
                    """{"error":"start_failed","message":"${e.message?.replace("\"", "'") ?: "unknown error"}"}"""
                )
            }
        }
    }

    /** Stops the current clip. In continuous mode this also ends the segmented-recording loop. */
    fun stopRecording(): RecordingResponse {
        if (localRecorder?.trigger == LocalRecorder.Trigger.CONTINUOUS ||
            motionMonitor?.continuousRecording == true ||
            MotionMonitor.modeFor(this) == MotionMonitor.MODE_CONTINUOUS
        ) {
            stopContinuousRecording()
        }
        return stopRecordingInternal()
    }

    private fun stopRecordingInternal(): RecordingResponse {
        synchronized(recordingLock) {
            // Detach atomically so a concurrent camera-restart safety stop cannot stop the same
            // recorder twice or leave a half-stopped reference behind.
            val recorder = synchronized(recorderStateLock) {
                localRecorder?.also { localRecorder = null }
            } ?: return Triple(false, "409 Conflict",
                """{"error":"not_recording","message":"No recording is in progress"}"""
            )
            return try {
                if (recorder.trigger == LocalRecorder.Trigger.MOTION) {
                    motionStopJob?.cancel()
                    motionStopJob = null
                }
                val finalStatus = recorder.statusJson()
                recorder.stop()
                if (recorder.trigger == LocalRecorder.Trigger.MOTION) {
                    eventVideoActive = false
                    eventAudioUntilMs = 0L
                    eventVideoUntilMs = 0L
                }

                // If no remote network streaming clients are connected, update camera state
                if (!encoders.any { it.hasClients() }) {
                    restoreNoViewerCameraState()
                }
                trimRecordingsIfNeeded()
                Triple(true, "200 OK", finalStatus)
            } catch (e: Exception) {
                Log.e(TAG, "stopRecording failed", e)
                eventVideoActive = false
                eventAudioUntilMs = 0L
                eventVideoUntilMs = 0L
                Triple(false, "500 Internal Server Error",
                    """{"error":"stop_failed","message":"${e.message?.replace("\"", "'") ?: "unknown error"}"}"""
                )
            }
        }
    }

    /** Recording status shared by `/record/status` and the `status.record` field in `/info.json`. */
    fun getRecordingStatusJson(): JSONObject {
        val status = localRecorder?.statusObject() ?: JSONObject().put("recording", false)
        return recordingStatusJson(
            recorderStatus = status,
            mode = motionMonitor?.mode ?: MotionMonitor.modeFor(this),
            notifyOnMotion = MotionMonitor.notifyEnabled(this),
            recordingScheduleActive = ScheduledRecordingPolicy.isActive(this),
            lastError = lastRecordingError,
        )
    }

    fun getRecordingStatus(): String = getRecordingStatusJson().toString()

    /** Deletes the oldest clips when the recordings drive has reached the configured limit. */
    private fun trimRecordingsIfNeeded() {
        val percent = motionMonitor?.storageLimitPercent
            ?: MotionMonitor.DEFAULT_STORAGE_LIMIT_PERCENT
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val deleted = RecordingsHelper.trimOldest(this@StreamingService, percent) {
                    localRecorder?.currentRelativePath()
                }
                if (deleted > 0) recordLog(AppLogSource.RECORDING, "Storage cleanup deleted $deleted old recording(s)")
            } catch (e: Exception) {
                Log.w(TAG, "Storage cleanup failed: ${e.message}")
            }
        }
    }

    /**
     * Applies a recording-mode change live: starts or stops the always-on camera, motion clips and
     * the segmented continuous recorder. Manual recordings are left alone.
     */
    private fun applyRecordingMode(mode: String) {
        val recorder = localRecorder
        when (mode) {
            MotionMonitor.MODE_OFF -> {
                // Motion detection is unavailable in On demand mode, so a flash cycle cannot get
                // its ending event. End it now instead of leaving the torch on indefinitely. The
                // automatic night torch is left to the auto-night loop: it keeps following the
                // camera session and is released when the camera goes idle.
                endAutoFlashCycle()
                stopContinuousRecording()
                motionStopJob?.cancel()
                motionStopJob = null
                if (recorder?.isRecording == true && recorder.trigger != LocalRecorder.Trigger.MANUAL) {
                    stopRecording()
                }
                launchMain {
                    if (localRecorder?.isRecording != true &&
                        !encoders.any { it.hasClients() } && currentSurfaceProvider == null) {
                        stopCameraWhenIdle()
                        bridgeTorchAcrossIdle()
                    }
                }
                if (!hasActiveClients()) releaseStreamingWakeLock()
            }

            MotionMonitor.MODE_CONTINUOUS -> {
                motionStopJob?.cancel()
                motionStopJob = null
                if (recorder?.isRecording == true && recorder.trigger == LocalRecorder.Trigger.MOTION) {
                    stopRecording()
                }
                acquireStreamingWakeLock()
                startContinuousRecording()
            }

            MotionMonitor.MODE_SCHEDULED -> {
                motionStopJob?.cancel()
                motionStopJob = null
                if (recorder?.isRecording == true &&
                    (recorder.trigger == LocalRecorder.Trigger.MOTION ||
                        recorder.trigger == LocalRecorder.Trigger.CONTINUOUS)
                ) {
                    stopRecording()
                }
                updateScheduledRecording()
                startScheduledRecordingLoop()
            }

            else -> { // MODE_ALWAYS_ON or MODE_MOTION
                stopContinuousRecording()
                if (recorder?.isRecording == true &&
                    (recorder.trigger == LocalRecorder.Trigger.CONTINUOUS ||
                        recorder.trigger == LocalRecorder.Trigger.SCHEDULED ||
                        (mode != MotionMonitor.MODE_MOTION && recorder.trigger == LocalRecorder.Trigger.MOTION))
                ) {
                    stopRecording()
                }
                acquireStreamingWakeLock()
                launchMain { startCameraIfNeeded() }
            }
        }
        // The selected torch profile may no longer be valid for this camera mode.
        sanitizeTorchMode()
        if (mode == MotionMonitor.MODE_MOTION) ensureRecordingEventModels()
        // ONVIF is also available while an always-on mode is selected, even with RTSP disabled.
        startOnvifIfEnabled()
    }

    /** Downloads the ML models required by the current record-on-event selection. */
    private fun ensureRecordingEventModels() {
        if (MotionMonitor.modeFor(this) != MotionMonitor.MODE_MOTION) return
        val config = RecordingEventConfig.read(this)
        if (config.needsObjectDetection() && objectModelStore.resolve() == null) {
            objectModelStore.download()
        }
        if (config.needsSoundClassification() && soundModelStore.resolve() == null) {
            soundModelStore.download()
        }
    }

    /** Downloads the object model when class notifications are active and delivered. */
    private fun ensureNotificationModels() {
        if (!MlDetectionSettings.needsObjectDetection(this)) return
        if (!MotionMonitor.notifyEnabled(this)) return
        ensureObjectModel()
    }

    /** Downloads the on-device object model if it is not available yet. */
    private fun ensureObjectModel() {
        if (objectModelStore.resolve() == null) objectModelStore.download()
    }

    /** Runs the camera continuously, closing and reopening a new file every segment. */
    private fun startContinuousRecording(trigger: LocalRecorder.Trigger = LocalRecorder.Trigger.CONTINUOUS) {
        if (overheatPaused || shutdownFinalizer.isClaimed) return
        if (continuousRecordingJob?.isActive == true) return
        val stillWanted = {
            if (trigger == LocalRecorder.Trigger.SCHEDULED) motionMonitor?.scheduledRecording == true
            else motionMonitor?.continuousRecording == true
        }
        continuousRecordingJob = lifecycleScope.launch(Dispatchers.IO) {
            val self = coroutineContext[kotlinx.coroutines.Job]
            while (isActive && continuousRecordingJob === self && stillWanted() &&
                !shutdownFinalizer.isClaimed
            ) {
                try {
                    if (overheatPaused) {
                        delay(5_000)
                        continue
                    }
                    // A settings change or HAL restart may be rebuilding the camera. Wait for it
                    // instead of forcing a second restart right after the interrupted clip ends.
                    awaitCameraSettled()
                    var recorder = localRecorder
                    if (recorder?.isRecording == true) {
                        if (recorder.trigger == trigger) {
                            // Adopt a segment that survived a previous loop restart instead of
                            // waiting for its timer or opening a duplicate recorder.
                        } else if (recorder.trigger == LocalRecorder.Trigger.CONTINUOUS ||
                            recorder.trigger == LocalRecorder.Trigger.SCHEDULED
                        ) {
                            // A segment from the previous mode is stale now.
                            stopRecordingInternal()
                            recorder = null
                        } else {
                            // A manual/motion clip owns the encoder; wait for it instead of failing
                            // every second.
                            delay(1_000)
                            continue
                        }
                    }
                    if (recorder?.isRecording != true) {
                        val (ok, status, body) = startRecording(trigger)
                        if (!ok) {
                            reportRecordingProblem(
                                "Continuous recording could not start: $status " +
                                    body.replace(Regex("\\s+"), " ").take(240)
                            )
                            // The failure may be a full drive; free space before retrying.
                            trimRecordingsIfNeeded()
                            delay(5_000)
                            continue
                        }
                        clearRecordingProblem()
                        recorder = localRecorder
                    }
                    // The mode may have changed while the camera was starting. Only this job's own
                    // recorder is stopped: a newer continuous job may already own a fresh one.
                    if (!isActive || continuousRecordingJob !== self || !stillWanted()) {
                        if (localRecorder === recorder) stopRecordingInternal()
                        break
                    }
                    if (recorder == null || !recorder.isRecording) {
                        // The camera restart that brought the encoder up also stopped the clip.
                        // Loop again and open the next segment instead of giving up.
                        continue
                    }
                    val startedAt = recorder.recordingStartTimeMs
                    val segmentMinutes = motionMonitor?.segmentMinutes
                        ?: MotionMonitor.DEFAULT_SEGMENT_MINUTES
                    val remaining = segmentMinutes * 60_000L - (System.currentTimeMillis() - startedAt)
                    var waited = 0L
                    // Wake up when the clip disappears early (camera restart, HAL error, encoder
                    // recreation) instead of sleeping through the rest of the segment and leaving
                    // continuous recording stopped until the timer expires.
                    while (waited < remaining &&
                        isActive &&
                        continuousRecordingJob === self &&
                        stillWanted() &&
                        localRecorder === recorder &&
                        recorder.isRecording
                    ) {
                        delay(1_000)
                        waited += 1_000
                        val current = localRecorder
                        if (current === recorder && current.isRecording) {
                            val writeError = current.lastWriteError
                            if (writeError != null) {
                                reportRecordingProblem(
                                    "Continuous recording could not save video: $writeError"
                                )
                                if (localRecorder === recorder) stopRecordingInternal()
                                trimRecordingsIfNeeded()
                                break
                            }
                            if (!current.trackStarted &&
                                System.currentTimeMillis() - current.recordingStartTimeMs > RECORDING_STALL_MS
                            ) {
                                reportRecordingProblem(
                                    "Continuous recording has no playable video track after " +
                                        "${RECORDING_STALL_MS / 1_000} s; restarting the camera"
                                )
                                launchMain { debouncedStartCamera(force = true) }
                                if (localRecorder === recorder) stopRecordingInternal()
                                break
                            }
                            val lastFrame = current.lastFrameAtMs
                            if (lastFrame > 0L &&
                                SystemClock.elapsedRealtime() - lastFrame > RECORDING_STALL_MS
                            ) {
                                reportRecordingProblem(
                                    "Continuous recording stalled: no video frames for " +
                                        "${RECORDING_STALL_MS / 1_000} s; restarting the camera"
                                )
                                launchMain { debouncedStartCamera(force = true) }
                                if (localRecorder === recorder) stopRecordingInternal()
                                break
                            }
                        }
                    }
                    if (!isActive || continuousRecordingJob !== self) {
                        if (localRecorder === recorder) stopRecordingInternal()
                        break
                    }
                    if (!stillWanted()) {
                        if (localRecorder === recorder) stopRecordingInternal()
                        break
                    }
                    if (localRecorder === recorder && recorder.isRecording) {
                        stopRecordingInternal()
                    } else {
                        // The pipeline stopped this clip (for example a camera restart). Let the
                        // camera settle briefly, then open the next segment.
                        if (localRecorder == null) delay(1_000)
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    reportRecordingProblem(
                        "Continuous recording stopped unexpectedly: " +
                            (e.message ?: e::class.java.simpleName)
                    )
                    delay(5_000)
                }
            }
        }
    }

    /** Stops the segmented recorder. A camera restart no longer does this (see [safeStopRecording]). */
    private fun stopContinuousRecording() {
        continuousRecordingJob?.cancel()
        continuousRecordingJob = null
    }

    /**
     * Finalizes the active clip once, for either the shutdown broadcast or onDestroy(). The
     * recorder detach inside [safeStopRecording] is atomic, so an explicit stop that wins the
     * race leaves this a no-op; the claim prevents a repeated shutdown broadcast from running
     * MediaMuxer.stop() on the same recorder again. Waits only as long as the process is likely
     * to survive during power-off.
     */
    private fun finalizeRecordingOnce() {
        if (!shutdownFinalizer.claim()) return
        stopContinuousRecording()
        shutdownFinalizer.runClaimed { safeStopRecording() }
    }

    /** Surfaces a recording failure in logcat, the app log, a notification and /record/status. */
    private fun reportRecordingProblem(message: String, forceNotify: Boolean = false) {
        Log.w(TAG, message)
        lastRecordingError = message
        recordLog(AppLogSource.RECORDING, message)
        val now = SystemClock.elapsedRealtime()
        if (!forceNotify && now - lastRecordingErrorNotificationAt < RECORDING_ERROR_NOTIFY_INTERVAL_MS) return
        lastRecordingErrorNotificationAt = now
        notifyRecordingProblem(message)
    }

    /** Clears the recording error once a clip starts successfully again. */
    private fun clearRecordingProblem() {
        if (lastRecordingError == null) return
        lastRecordingError = null
        try {
            getSystemService(NotificationManager::class.java).cancel(RECORDING_NOTIFICATION_ID)
        } catch (_: Exception) {
        }
    }

    /** Posts a visible explanation when continuous recording stops, so it is not a silent failure. */
    private fun notifyRecordingProblem(message: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                getSystemService(NotificationManager::class.java).createNotificationChannel(
                    NotificationChannel(
                        RECORDING_CHANNEL_ID,
                        getString(R.string.notification_recording_channel),
                        NotificationManager.IMPORTANCE_DEFAULT
                    )
                )
            } catch (e: Exception) {
                Log.w(TAG, "Recording notification channel: ${e.message}")
            }
        }
        val contentPI = PendingIntent.getActivity(this, 6,
            Intent(this, com.github.digitallyrefined.androidipcamera.activities.MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notification = NotificationCompat.Builder(this, RECORDING_CHANNEL_ID)
            .setContentTitle(getString(R.string.notification_recording_title))
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setSmallIcon(R.drawable.ic_notification)
            .setLargeIcon(BitmapFactory.decodeResource(resources, R.mipmap.ic_launcher))
            .setContentIntent(contentPI)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_ERROR)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()
        try {
            getSystemService(NotificationManager::class.java)
                .notify(RECORDING_NOTIFICATION_ID, notification)
        } catch (e: Exception) {
            Log.w(TAG, "Recording notification: ${e.message}")
        }
    }

    /** Re-evaluate the Scheduled streaming window every 15 s. */
    private fun startScheduledStreamingLoop() {
        if (!ScheduledStreamingPolicy.isEnabled(this)) return
        if (scheduledStreamingJob?.isActive == true) return
        scheduledStreamingJob = lifecycleScope.launch(Dispatchers.IO) {
            while (isActive) {
                kotlinx.coroutines.delay(15_000)
                if (!ScheduledStreamingPolicy.isEnabled(this@StreamingService)) break
                try {
                    updateScheduledStreaming()
                } catch (e: Exception) {
                    Log.w(TAG, "Scheduled streaming check failed: ${e.message}")
                }
            }
        }
    }

    private fun scheduleAllowsStreaming(): Boolean =
        !ScheduledStreamingPolicy.isEnabled(this) || ScheduledStreamingPolicy.isWindowActive(this)

    private fun setScheduledStreamingEnabled(enabled: Boolean) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val wasEnabled = ScheduledStreamingPolicy.isEnabled(prefs)
        prefs.edit { putBoolean(ScheduledStreamingPolicy.PREF_ENABLED, enabled) }
        if (enabled) {
            updateScheduledStreaming()
            startScheduledStreamingLoop()
        } else {
            scheduledStreamingJob?.cancel()
            scheduledStreamingJob = null
            // The schedule owned the gate while it was enabled. Re-open it when the schedule is
            // switched off so turning the schedule off cannot leave the camera unreachable.
            if (wasEnabled && !overheatPaused && streamingServerHelper?.isStreamingEnabled() == false) {
                streamingServerHelper?.setStreamingEnabled(true)
            }
            if (wasEnabled) recordLog(AppLogSource.SERVICE, "Scheduled streaming disabled; streaming enabled")
        }
    }

    private fun updateScheduledStreaming() {
        if (!ScheduledStreamingPolicy.isEnabled(this)) {
            scheduledStreamingJob?.cancel()
            scheduledStreamingJob = null
            return
        }
        val helper = streamingServerHelper ?: return
        val windowActive = ScheduledStreamingPolicy.isWindowActive(this)
        // Never override overheat protection: it shares the same streaming gate and resumes after
        // the battery cools when the schedule still allows streaming.
        val shouldEnable = windowActive && !overheatPaused
        if (helper.isStreamingEnabled() != shouldEnable) {
            helper.setStreamingEnabled(shouldEnable)
            when {
                windowActive && overheatPaused ->
                    recordLog(AppLogSource.SERVICE, "Scheduled streaming window active; held off by overheat protection")
                windowActive ->
                    recordLog(AppLogSource.SERVICE, "Scheduled streaming window active; streaming enabled")
                else ->
                    recordLog(AppLogSource.SERVICE, "Scheduled streaming window inactive; streaming disabled")
            }
        }
    }

    /** Re-evaluate the Scheduled recording window every 15 s. */
    private fun startScheduledRecordingLoop() {
        if (scheduledRecordingJob?.isActive == true) return
        scheduledRecordingJob = lifecycleScope.launch(Dispatchers.IO) {
            while (isActive) {
                if (MotionMonitor.modeFor(this@StreamingService) != MotionMonitor.MODE_SCHEDULED) break
                try {
                    updateScheduledRecording()
                } catch (e: Exception) {
                    Log.w(TAG, "Scheduled recording check failed: ${e.message}")
                }
                kotlinx.coroutines.delay(15_000)
            }
        }
    }

    private fun updateScheduledRecording() {
        if (MotionMonitor.modeFor(this) != MotionMonitor.MODE_SCHEDULED) {
            scheduledRecordingJob?.cancel()
            scheduledRecordingJob = null
            scheduledWindowActive = false
            return
        }
        if (ScheduledRecordingPolicy.isActive(this)) {
            if (!scheduledWindowActive) {
                scheduledWindowActive = true
                motionMonitor?.onSettingsChanged()
                ensureNotificationModels()
                startOnvifIfEnabled()
            }
            acquireStreamingWakeLock()
            startContinuousRecording(LocalRecorder.Trigger.SCHEDULED)
        } else {
            if (scheduledWindowActive) {
                scheduledWindowActive = false
                motionMonitor?.onSettingsChanged()
            }
            stopContinuousRecording()
            val recorder = localRecorder
            if (recorder?.isRecording == true && recorder.trigger == LocalRecorder.Trigger.SCHEDULED) {
                stopRecording()
            }
            launchMain {
                if (localRecorder?.isRecording != true &&
                    !encoders.any { it.hasClients() } &&
                    currentSurfaceProvider == null
                ) {
                    stopCameraWhenIdle()
                }
            }
            if (!hasActiveClients()) releaseStreamingWakeLock()
        }
    }

    /** Motion starts/extends the selected video event; clearing motion schedules the auto-stop. */
    private fun handleMotionRecording(active: Boolean) {
        val monitor = motionMonitor ?: return
        if (!monitor.recordingOnMotion) {
            eventVideoActive = false
            return
        }
        val config = RecordingEventConfig.read(this)
        if (active) {
            if (config.video && config.any) {
                motionStopJob?.cancel()
                motionStopJob = null
                eventVideoActive = true
                requestEventRecording(emptyList())
            } else {
                // A specific-class clip is kept alive by its detection deadline, not by unrelated
                // motion. Do not cancel its stop timer here.
                eventVideoActive = false
            }
        } else {
            eventVideoActive = false
            scheduleEventRecordingStop()
        }
    }

    // ---------------- motion-triggered flash (night mode helper) ----------------

    @Synchronized
    private fun startAlwaysTorch() {
        if (alwaysTorchActive) return
        // In On demand the auto torch is part of the camera session; never start it while idle.
        if (onDemandMode() && !onDemandCameraInUse()) return
        alwaysTorchActive = true
        refreshFlashSuppression()
        applyAutoFlashTorch(true)
        alwaysTorchJob?.cancel()
        alwaysTorchJob = lifecycleScope.launch(Dispatchers.Main) {
            while (isActive && alwaysTorchActive) {
                applyTorch(true)
                delay(500)
            }
        }
        Log.i(TAG, "Always-on night torch active")
    }

    @Synchronized
    private fun stopAlwaysTorch() {
        if (!alwaysTorchActive) return
        alwaysTorchActive = false
        alwaysTorchJob?.cancel()
        alwaysTorchJob = null
        val manualTorch = PreferenceManager.getDefaultSharedPreferences(this)
            .getString(PREF_CAMERA_TORCH, "off") == "on"
        applyAutoFlashTorch(manualTorch)
        refreshFlashSuppression()
        Log.i(TAG, "Always-on night torch inactive")
    }

    /** Keep the stored torch profile valid after the camera/recording mode changes. */
    private fun sanitizeTorchMode() {
        val torch = NightMode.torchMode(this)
        if (torch == NightMode.TORCH_MODE_MOTION && !motionDetectionConfigured()) {
            NightMode.setTorchMode(this, NightMode.TORCH_MODE_OFF)
            endAutoFlashCycle()
            return
        }
        if (torch == NightMode.TORCH_MODE_ALWAYS &&
            AutoNightMode.mode(this) == AutoNightMode.MODE_CAMERA_AE && !onDemandMode()
        ) {
            NightMode.setTorchMode(this, NightMode.TORCH_MODE_OFF)
            stopAlwaysTorch()
        }
    }

    /** Re-run the schedule after a manual night-mode toggle so automatic switching reasserts it. */
    private fun recheckAutoNightAfterManual() {
        if (!AutoNightMode.isEnabled(this) || !AutoNightMode.isSwitchingEnabled(this)) return
        lifecycleScope.launch(Dispatchers.IO) {
            kotlinx.coroutines.delay(1_500)
            evaluateAutoNightMode()
        }
    }

    /**
     * When "Flash on motion" is enabled and the automatic trigger currently says it is night,
     * motion pauses night-sight and grayscale, switches to normal video, and lights the torch.
     * Once motion clears, the flash stays on for the configured number of seconds; motion during
     * that wait restarts the timer. When the timer finally expires, the torch goes off and both
     * selected modes return.
     */
    private fun handleAutoFlashMotion(active: Boolean) {
        if (overheatPaused) return
        if (NightMode.torchMode(this) != NightMode.TORCH_MODE_MOTION) return
        if (motionMonitor?.motionDetection != true) return
        if (active) {
            autoFlashOffJob?.cancel()
            autoFlashOffJob = null
            if (autoFlashCycleActive) return
            // Auto flash follows the automatic night-mode schedule, not the manual night-mode
            // switch. It only runs while that schedule currently says it is night.
            if (autoNightScheduleOn != true) return
            startAutoFlashCycle()
        } else if (autoFlashCycleActive) {
            scheduleAutoFlashOff()
        }
    }

    @Synchronized
    private fun startAutoFlashCycle() {
        if (autoFlashCycleActive) return
        autoFlashCycleActive = true
        autoFlashOffJob?.cancel()
        autoFlashOffJob = null
        refreshFlashSuppression()
        applyAutoFlashTorch(true)
        startAutoFlashTorchLoop()
        Log.i(TAG, "Auto flash: motion detected; night sight and grayscale paused, torch on")
    }

    private fun scheduleAutoFlashOff() {
        autoFlashOffJob?.cancel()
        val seconds = NightMode.autoFlashSeconds(this)
        autoFlashOffJob = lifecycleScope.launch(Dispatchers.IO) {
            delay(seconds * 1000L)
            // Motion during the wait restarts this timer; never end the cycle while motion is active.
            if (autoFlashCycleActive && motionMonitor?.detector?.active != true) {
                endAutoFlashCycle()
            }
        }
    }

    @Synchronized
    private fun endAutoFlashCycle() {
        if (!autoFlashCycleActive) return
        autoFlashCycleActive = false
        autoFlashOffJob?.cancel()
        autoFlashOffJob = null
        autoFlashTorchJob?.cancel()
        autoFlashTorchJob = null
        val manualTorch = PreferenceManager.getDefaultSharedPreferences(this)
            .getString(PREF_CAMERA_TORCH, "off") == "on"
        applyAutoFlashTorch(manualTorch)
        refreshFlashSuppression()
        Log.i(TAG, "Auto flash: motion cleared; torch off, night sight and grayscale restored")
    }

    /** Turn the torch on or off for the auto-flash cycle, routing through the device when needed. */
    private fun applyAutoFlashTorch(on: Boolean) {
        launchMain {
            applyTorch(on)
            // The LED changes a large part of the scene. Re-seed the motion background after the
            // new torch state is applied so the brightness step is not reported as motion, even
            // when the beam covers less than the lighting-change guard's 50% of the frame. Keep
            // any active event alive: lighting the torch at the start of a flash must not look
            // like the motion just stopped.
            motionMonitor?.detector?.reseed()
        }
    }

    /**
     * Keep the torch held while the cycle is active. The camera is restarted when night mode is
     * paused, so a single enableTorch() call can lose the race with the settling HAL.
     */
    private fun startAutoFlashTorchLoop() {
        autoFlashTorchJob?.cancel()
        autoFlashTorchJob = lifecycleScope.launch(Dispatchers.Main) {
            while (isActive && autoFlashCycleActive) {
                applyTorch(true)
                delay(500)
            }
        }
    }

    private fun startMotionRecordingIfNeeded() {
        if (motionMonitor?.recordingOnMotion != true || localRecorder?.isRecording == true) return
        val (ok, status, body) = startRecording(LocalRecorder.Trigger.MOTION)
        if (!ok) {
            Log.w(TAG, "Event recording failed to start: $status $body")
            return
        }
        // The mode may have changed while the camera/encoder was starting.
        if (motionMonitor?.recordingOnMotion != true) {
            stopRecording()
        } else {
            scheduleEventRecordingStop()
        }
    }

    private fun scheduleEventRecordingStop() {
        if (motionMonitor?.recordingOnMotion != true) return
        val recorder = localRecorder
        if (recorder?.isRecording != true || recorder.trigger != LocalRecorder.Trigger.MOTION) return
        motionStopJob?.cancel()
        val delaySec = (motionMonitor?.stopDelaySeconds ?: MotionMonitor.DEFAULT_STOP_DELAY).coerceAtLeast(0)
        motionStopJob = lifecycleScope.launch(Dispatchers.IO) {
            val now = System.currentTimeMillis()
            val waitMs = maxOf(delaySec * 1000L, eventAudioUntilMs - now, eventVideoUntilMs - now)
            if (waitMs > 0) kotlinx.coroutines.delay(waitMs)
            val current = localRecorder
            val currentNow = System.currentTimeMillis()
            if (current?.isRecording == true &&
                current.trigger == LocalRecorder.Trigger.MOTION &&
                !eventVideoActive &&
                currentNow >= eventAudioUntilMs &&
                currentNow >= eventVideoUntilMs) {
                stopRecording()
            }
        }
    }

    /**
     * Keeps the ONVIF motion state on the same hold as object events. It stays active while motion
     * frames keep arriving and clears [OnvifServer.OBJECT_EVENT_HOLD_MS] after the last one,
     * independent of the longer notification-session cooldown.
     */
    private fun startMotionClearLoop() {
        motionClearJob?.cancel()
        motionClearJob = lifecycleScope.launch(Dispatchers.Default) {
            while (isActive) {
                try {
                    val monitor = motionMonitor
                    val rawMotionEnabled = MlDetectionSettings.notifyMotion(
                        PreferenceManager.getDefaultSharedPreferences(this@StreamingService),
                    )
                    if (monitor != null && rawMotionEnabled &&
                        monitor.sessionActive && monitor.notifyOnMotion
                    ) {
                        val last = monitor.lastMotionAtMs
                        val recent = last > 0 &&
                            System.currentTimeMillis() - last < OnvifServer.OBJECT_EVENT_HOLD_MS
                        if (recent && !mlSessionPublished) {
                            mlSessionPublished = true
                            onvifServer?.setMotion(true)
                        } else if (!recent && mlSessionPublished) {
                            mlSessionPublished = false
                            onvifServer?.setMotion(false)
                        }
                    } else if (mlSessionPublished) {
                        mlSessionPublished = false
                        onvifServer?.setMotion(false)
                    }
                } catch (_: Exception) {
                }
                kotlinx.coroutines.delay(250)
            }
        }
    }

    /**
     * Periodically classifies the newest frame for the selected notification classes and video
     * event classes. This is independent of the motion-session alert timing, so ONVIF object events
     * and person/vehicle/animal recording keep working while motion detection has no session.
     */
    private fun startEventDetectionLoop() {
        eventDetectionJob?.cancel()
        eventDetectionJob = lifecycleScope.launch(Dispatchers.IO) {
            while (isActive) {
                try {
                    val prefs = PreferenceManager.getDefaultSharedPreferences(this@StreamingService)
                    val config = RecordingEventConfig.read(prefs)
                    val notifications = MlDetectionSettings.notifications(prefs)
                    val mode = MotionMonitor.modeFor(this@StreamingService)
                    val classNeeded = motionMonitor?.notifyOnMotion == true &&
                        notifications.classNotifications
                    // Record-on-event only applies to its own mode; do not run that inference in
                    // scheduled recording or the other always-on modes.
                    val eventNeeded = mode == MotionMonitor.MODE_MOTION &&
                        config.video && config.categories().isNotEmpty()
                    val needed = captureRunning && (classNeeded || eventNeeded)
                    if (needed && !eventInferenceBusy.get()) {
                        val frame = motionMonitor?.latestFrame()
                        if (frame != null) {
                            eventInferenceBusy.set(true)
                            mlExecutor.execute {
                                try {
                                    if (!captureRunning) return@execute
                                    val result = objectDetector.classify(frame)
                                    if (result is ObjectDetectionEngine.Classification.Success) {
                                        val confidence = MlDetectionSettings.confidence(prefs)
                                        val eventLabels = if (eventNeeded) {
                                            DetectionClassPolicy.filter(
                                                result.detections,
                                                confidence,
                                                DetectionClassPolicy.classesFor(config.categories()),
                                            )
                                        } else {
                                            emptyList()
                                        }
                                        val alertLabels = if (classNeeded) {
                                            notifications.classLabels(result.detections, confidence)
                                        } else {
                                            emptyList()
                                        }
                                        if (eventLabels.isNotEmpty()) {
                                            handleVideoEvent(
                                                eventLabels
                                                    .mapNotNull(DetectionClassPolicy::categoryFor)
                                                    .distinct(),
                                            )
                                        }
                                        if (alertLabels.isNotEmpty()) {
                                            MlDetectionState.lastLabels = alertLabels
                                        }
                                        onvifServer?.publishObject(
                                            (alertLabels + eventLabels).distinct(),
                                            confidence,
                                        )
                                    }
                                } finally {
                                    eventInferenceBusy.set(false)
                                }
                            }
                        }
                    }
                } catch (_: Exception) {
                }
                kotlinx.coroutines.delay(EVENT_DETECTION_INTERVAL_MS)
            }
        }
    }

    /**
     * Bring the camera back to the no-viewer baseline: fully stop it when nothing else needs it,
     * or keep/restart it in preview-only mode when the on-phone preview surface is attached.
     * Does nothing while network streaming clients are still connected.
     */
    private fun restoreNoViewerCameraState() {
        if (encoders.any { it.hasClients() }) return
        // Camera always-on modes need the camera to keep delivering frames with no viewer
        // connected. Stopping here would end them until the next client connects, so leave the
        // running pipeline alone. Camera AE is not a reason to keep the camera running.
        if (cameraAlwaysOn()) return
        launchMain {
            if (currentSurfaceProvider != null) {
                debouncedStartCamera()
            } else {
                stopCameraWhenIdle()
            }
        }
    }

    /**
     * Safely stops the active clip (used in stopCamera/onDestroy safety nets). Camera restarts call
     * this too, so it deliberately leaves [continuousRecordingJob] alone: the segmented recorder
     * closes the interrupted file and opens the next one after the camera is back. Only an explicit
     * mode change or service shutdown cancels that loop.
     */
    private fun safeStopRecording() {
        // The sink stays installed: only the recorder reference is detached. A camera restart may
        // therefore stop the current clip without disconnecting the next one from the encoder.
        val recorder = synchronized(recorderStateLock) {
            localRecorder?.also { localRecorder = null }
        }
        try {
            recorder?.stop()
        } catch (e: Exception) {
            Log.e(TAG, "safeStopRecording: ${e.message}")
        }
    }

    private fun generateRandomPassword(): String {
        val r = SecureRandom()
        val all = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
        return (1..12).map { all[r.nextInt(all.length)] }.joinToString("")
    }
}
