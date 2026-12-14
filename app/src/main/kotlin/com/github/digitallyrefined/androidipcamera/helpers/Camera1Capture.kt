package com.github.digitallyrefined.androidipcamera.helpers

import android.graphics.SurfaceTexture
import android.hardware.Camera
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.util.ArrayDeque
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * Legacy backend. Camera1 reaches true 1920×1080 preview on old HALs (where CameraX caps at 720p),
 * and — with recordingHint on — supports a full-resolution "video snapshot": takePicture during the
 * live preview, so a 13MP still can be grabbed without stopping the stream. [captureStill] grabs it.
 * Opening, starting and closing block on the HAL for many seconds on some phones (24 s seen), so they
 * run one at a time on a background thread, see [open], [start] and [stop]. That thread has no Looper,
 * so Camera1 still delivers preview frames and its autofocus and picture callbacks on the main looper,
 * where every control call runs too.
 */
@Suppress("DEPRECATION")
class Camera1Capture private constructor(
    private val cameraId: Int,
    targetW: Int,
    targetH: Int,
    /** Called on a Camera1 error (e.g. the HAL evicting this client) so the service can reopen it. */
    private val onError: ((Int) -> Unit)? = null,
    /** Receives focus-state transitions for the in-app diagnostic log. */
    private val onFocusEvent: ((String) -> Unit)? = null,
) : CaptureBackend {
    private val camera: Camera = openWithRetry(cameraId)
    var chosenW = targetW; private set
    var chosenH = targetH; private set
    override val width get() = chosenW
    override val height get() = chosenH
    private var requestedFps = 30
    /** User/day FPS range selected during preview start, restored when the night profile ends. */
    @Volatile private var dayFpsRange: IntArray? = null
    @Volatile private var nightProfileActive = false
    @Volatile override var nightProfileMinFps: Int? = null
        private set

    private var previewBuffers: Array<ByteArray>? = null
    private var onPreviewFrame: ((ByteArray) -> Unit)? = null
    /**
     * Camera1 delivers preview frames on the main looper. Encoding MJPEG (a full-resolution JPEG
     * compress) synchronously there blocked the HAL callback and starved the SurfaceTexture/GL
     * H.264 path, dropping it to a few frames per second. Hand copies to one worker and return
     * the camera callback buffer immediately; frames are dropped when that worker is busy.
     */
    private val frameLock = Any()
    private val freeFrameBuffers = ArrayDeque<ByteArray>()
    private val frameExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "Camera1Frames-$cameraId").apply {
            isDaemon = true
            // Keep MJPEG/motion work below the GL H.264 feed when both are active.
            priority = Thread.NORM_PRIORITY - 1
        }
    }
    @Volatile private var torchEnabled = false
    @Volatile private var stopped = false
    /** Fixed focus state, so snapshots do not cancel it and autofocus again. */
    @Volatile private var manualFocusDistance: Float? = null
    @Volatile private var focusLocked = false
    /** A restart lock is re-acquiring focus; snapshots must wait for that scan before capturing. */
    @Volatile private var focusRestorePending = false
    @Volatile private var focusRestoreAttempts = 0
    @Volatile private var focusStatus = "idle"
    @Volatile private var lastFocusMode = "unknown"
    /**
     * Zoom-ratio bounds read from Camera.parameters on the Camera1 worker (the constructor and
     * [startPreview] both run there). Cached so the HTTP thread's [zoomRange] getter never touches
     * the camera HAL off-thread; [ZoomRange] itself is immutable.
     */
    @Volatile private var cachedZoomRange: ZoomRange? = null
    /** Snapshot completions waiting for the restart focus scan to finish. Main thread only. */
    private val focusRestoreWaiters = mutableListOf<() -> Unit>()
    /** This lens can only drive the flash if the HAL advertises FLASH_MODE_TORCH. */
    override val hasFlashUnit: Boolean

    init {
        // Runs on the Camera1 worker (see [open]), as does startPreview below, so parameters are
        // not read from the control/HTTP threads.
        cacheZoomRange(camera.parameters)
        camera.parameters.supportedPreviewSizes?.let { sizes ->
            val pick = sizes.firstOrNull { it.width == targetW && it.height == targetH }
                ?: sizes.minByOrNull { abs(it.width * it.height - targetW * targetH) }
            pick?.let { chosenW = it.width; chosenH = it.height }
        }
        hasFlashUnit = try {
            camera.parameters.supportedFlashModes?.contains(Camera.Parameters.FLASH_MODE_TORCH) == true
        } catch (_: Exception) { false }
        // Camera2's CAMERA_ERROR_EVICTED (2) arrives here when another process or the HAL takes the
        // device. Without this callback the preview silently stops until a viewer reconnects.
        try {
            camera.setErrorCallback { error, _ ->
                Log.e(TAG, "Camera1[$cameraId] error $error")
                if (!stopped) onError?.invoke(error)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Camera1[$cameraId] setErrorCallback failed: ${e.message}")
        }
    }

    /** Starts the preview into [st] on the Camera1 thread. [onFrame] gets the NV21 preview frames.
     *  [minFps] is the lowest rate auto-exposure may fall to in low light (0 = keep [fps]). */
    suspend fun start(st: SurfaceTexture, fps: Int = 30, minFps: Int = 0, onFrame: ((ByteArray) -> Unit)? = null) =
        worker.call { startPreview(st, fps, minFps, onFrame) }

    private fun startPreview(st: SurfaceTexture, fps: Int, minFps: Int, onFrame: ((ByteArray) -> Unit)?) {
        requestedFps = fps
        val p = camera.parameters
        cacheZoomRange(p)
        p.setRecordingHint(true)                         // video mode → enables concurrent video snapshot
        p.setPreviewSize(chosenW, chosenH)
        p.supportedPreviewFpsRange?.let { ranges ->
            // Prefer the tightest advertised range containing the requested rate, widened down to
            // [minFps] when the user allows the stream to slow down in low light: a fixed
            // [30000,30000] range caps the exposure at 1/30 s and leaves a dark scene dark.
            val selected = CaptureFps.select(
                ranges.map { FpsRange(it[0] / 1000, it[1] / 1000) },
                fps,
                minFps,
            )
            val match = selected?.let { want ->
                ranges.firstOrNull { it[0] / 1000 == want.lower && it[1] / 1000 == want.upper }
            }
            dayFpsRange = match?.copyOf()
            if (match != null) p.setPreviewFpsRange(match[0], match[1])
            Log.i(TAG, "Camera1[$cameraId] fps range ${match?.contentToString() ?: "automatic"} (requested $fps, floor $minFps)")
        }
        listOf(Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO,
               Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE,
               Camera.Parameters.FOCUS_MODE_AUTO)
            .firstOrNull { p.supportedFocusModes?.contains(it) == true }?.let { p.focusMode = it }
        if (p.supportedWhiteBalance?.contains(Camera.Parameters.WHITE_BALANCE_AUTO) == true)
            p.whiteBalance = Camera.Parameters.WHITE_BALANCE_AUTO
        p.supportedPictureSizes?.maxByOrNull { it.width * it.height }?.let { p.setPictureSize(it.width, it.height) }
        // Rotation is manual-only: never bake the sensor orientation into stills.
        p.setRotation(0)
        try { p.set("jpeg-quality", "95") } catch (_: Exception) {}
        camera.parameters = p
        lastFocusMode = p.focusMode
        camera.setPreviewTexture(st)
        // Installed before the preview starts, so the HAL configures its streams once. The first
        // callback buffer added to a running preview reconfigures them, as slow as a start on some HALs.
        if (onFrame != null) setPreviewFrameCallback(onFrame)
        camera.startPreview()
        Log.i(TAG, "Camera1[$cameraId] preview ${chosenW}x$chosenH recHint focus=${p.focusMode}")
    }

    /** NV21 preview frames for MJPEG and motion detection, delivered to a worker thread. */
    private fun setPreviewFrameCallback(callback: (ByteArray) -> Unit) {
        onPreviewFrame = callback
        val bufferSize = chosenW * chosenH * 3 / 2
        previewBuffers = Array(3) { ByteArray(bufferSize) }
        synchronized(frameLock) {
            freeFrameBuffers.clear()
            repeat(2) { freeFrameBuffers.addLast(ByteArray(bufferSize)) }
        }
        camera.setPreviewCallbackWithBuffer { data, cam ->
            // A frame queued before stop() must not touch a camera the Camera1 thread is releasing.
            if (!stopped) dispatchPreviewFrame(data)
            cam.addCallbackBuffer(data)
        }
        previewBuffers?.forEach { camera.addCallbackBuffer(it) }
    }

    /**
     * Copy one camera callback buffer to a free handoff buffer and process it off the camera
     * thread. Returning the camera buffer above is what keeps the preview/GL path smooth.
     */
    private fun dispatchPreviewFrame(data: ByteArray) {
        val callback = onPreviewFrame ?: return
        val frame = synchronized(frameLock) { freeFrameBuffers.pollFirst() } ?: return
        if (frame.size != data.size) {
            synchronized(frameLock) { freeFrameBuffers.addLast(frame) }
            return
        }
        System.arraycopy(data, 0, frame, 0, data.size)
        try {
            frameExecutor.execute {
                try {
                    if (!stopped) callback(frame)
                } finally {
                    synchronized(frameLock) { freeFrameBuffers.addLast(frame) }
                }
            }
        } catch (_: RejectedExecutionException) {
            synchronized(frameLock) { freeFrameBuffers.addLast(frame) }
        }
    }

    /**
     * Autofocus, then a full-res JPEG the instant focus locks (video snapshot) — fast AND sharp, vs a
     * fixed focus delay. Falls back to capturing anyway if the AF callback never fires. [onJpeg] on the
     * camera looper thread.
     */
    override fun captureStill(onJpeg: (ByteArray?) -> Unit) {
        if (stopped) { onJpeg(null); return }
        // One completion is guaranteed: either the picture callback fires, takePicture throws, or a
        // watchdog bails out — so the caller can never hang and the preview is always resumed.
        val fired = AtomicBoolean(false)   // guards the AF-callback vs fallback double shoot
        val done = AtomicBoolean(false)    // guards single completion (picture, error, or timeout)
        val handler = Handler(Looper.getMainLooper())
        fun finish(result: ByteArray?) {
            if (!done.compareAndSet(false, true)) return
            handler.removeCallbacksAndMessages(null)
            onJpeg(result)
        }
        val shoot = shoot@{
            if (fired.compareAndSet(false, true)) {
                // stop() may have released the camera while AF was pending (a snapshot racing a
                // backend swap/restart/fallback) — never touch a released camera, fail fast instead.
                if (stopped) { finish(null); return@shoot }
                try {
                    camera.takePicture(null, null, Camera.PictureCallback { data, cam ->
                        if (!stopped) try { cam.startPreview() } catch (_: Exception) {}   // resume the GL feed if the HAL paused it
                        finish(data)
                    })
                    // Some HALs never call back; bail out rather than strand the camera in "capturing".
                    handler.postDelayed({
                        Log.w(TAG, "Camera1 capture timeout — resuming preview")
                        if (!stopped) try { camera.startPreview() } catch (_: Exception) {}
                        finish(null)
                    }, 3000)
                } catch (e: Exception) {
                    Log.e(TAG, "takePicture: ${e.message}")
                    try { camera.startPreview() } catch (_: Exception) {}
                    finish(null)
                }
            }
        }
        // Manual focus and focus lock must survive a snapshot: cancelAutoFocus()/autoFocus() here
        // would throw away the fixed position and make the camera hunt again. The exception is a
        // lock that is still re-acquiring focus after a camera restart: capture only after that
        // scan finishes, otherwise the snapshot would be taken while the lens is still moving.
        if (focusLocked) {
            if (focusRestorePending) {
                val waiter = { shoot() }
                focusRestoreWaiters.add(waiter)
                // If the restart scan never completes, stop waiting, run one final AF and capture
                // after it; a slow focus recovery must not return a permanently blurry snapshot.
                handler.postDelayed({
                    focusRestoreWaiters.remove(waiter)
                    if (!focusRestorePending || stopped) {
                        shoot()
                        return@postDelayed
                    }
                    focusRestorePending = false
                    focusRestoreAttempts = 0
                    try {
                        camera.cancelAutoFocus()
                        camera.autoFocus { _, _ -> shoot() }
                        handler.postDelayed({ shoot() }, 3000)
                    } catch (e: Exception) { shoot() }
                }, 5000)
            } else {
                shoot()
            }
        } else if (manualFocusDistance != null) {
            shoot()
        } else {
            try {
                camera.cancelAutoFocus()
                camera.autoFocus { _, _ -> shoot() }                          // capture the instant AF locks
                handler.postDelayed({ shoot() }, 3000)                        // fallback if AF never calls back
            } catch (e: Exception) { shoot() }
        }
    }

    /**
     * Apply the legacy live night profile without restarting preview:
     *  - pick the advertised FPS range with the lowest minimum, so AE can stretch exposure,
     *  - select SCENE_MODE_NIGHT when the driver supports it,
     *  - restore the user's day FPS range and SCENE_MODE_AUTO when disabled.
     * A driver that rejects the combined parameters is retried with the FPS change only.
     */
    override fun setNightProfile(enabled: Boolean) {
        if (stopped || nightProfileActive == enabled) return
        var applied = applyNightParameters(enabled, includeScene = true)
        if (!applied) applied = applyNightParameters(enabled, includeScene = false)
        if (applied) {
            nightProfileActive = enabled
            nightProfileMinFps = if (enabled) {
                try {
                    lowestMinFpsRange(camera.parameters)?.let { range ->
                        Math.round(range[0] / 1000.0).toInt().coerceAtLeast(1)
                    }
                } catch (_: Exception) {
                    null
                }
            } else {
                null
            }
            val appliedRange = try {
                if (enabled) {
                    lowestMinFpsRange(camera.parameters)?.contentToString()
                } else {
                    dayFpsRange?.contentToString()
                }
            } catch (_: Exception) {
                null
            } ?: "unchanged"
            Log.i(
                TAG,
                "Camera1[$cameraId] night profile ${if (enabled) "on" else "off"} " +
                    "(requested=${requestedFps}fps, fps=$appliedRange, " +
                    "scene=${if (enabled) "night" else "auto"})",
            )
        } else {
            Log.w(TAG, "Camera1[$cameraId] could not ${if (enabled) "enable" else "disable"} night profile")
        }
    }

    private fun applyNightParameters(enabled: Boolean, includeScene: Boolean): Boolean = try {
        val p = camera.parameters
        if (enabled) {
            lowestMinFpsRange(p)?.let { p.setPreviewFpsRange(it[0], it[1]) }
            if (includeScene && p.supportedSceneModes?.contains(Camera.Parameters.SCENE_MODE_NIGHT) == true) {
                p.sceneMode = Camera.Parameters.SCENE_MODE_NIGHT
            }
        } else {
            dayFpsRange?.let { p.setPreviewFpsRange(it[0], it[1]) }
            if (includeScene) {
                try { p.sceneMode = Camera.Parameters.SCENE_MODE_AUTO } catch (_: Exception) {}
            }
        }
        camera.parameters = p
        true
    } catch (e: Exception) {
        Log.w(TAG, "Camera1[$cameraId] night parameters (scene=$includeScene): ${e.message}")
        false
    }

    /** The advertised range with the lowest minimum FPS; ties prefer the higher maximum. */
    private fun lowestMinFpsRange(p: Camera.Parameters): IntArray? =
        p.supportedPreviewFpsRange?.minWithOrNull(
            compareBy<IntArray> { it[0] }.thenByDescending { it[1] },
        )

    override fun getTorch(): Boolean = torchEnabled
    override fun setTorch(on: Boolean) = live { p ->
        // Lenses without a flash unit (ultra-wide/depth) must report OFF even when asked for ON,
        // so the service knows to route the torch through a flash-capable camera instead.
        torchEnabled = on && hasFlashUnit
        if (!hasFlashUnit) return@live
        p.flashMode = if (on) Camera.Parameters.FLASH_MODE_TORCH else Camera.Parameters.FLASH_MODE_OFF
    }
    override fun setExposure(ev: Int) = live { p ->
        val lo = p.minExposureCompensation; val hi = p.maxExposureCompensation
        if (lo != hi) p.exposureCompensation = ev.coerceIn(lo, hi)
    }
    override fun setZoom(ratio: Float) = live { p ->
        if (p.isZoomSupported) {
            val want = (ratio * 100).toInt(); val r = p.zoomRatios
            if (r != null) p.zoom = r.indices.minByOrNull { abs(r[it] - want) } ?: 0
        }
    }
    override fun zoomRange(): ZoomRange? = cachedZoomRange

    /** caches the ratio range from a parameters snapshot; Camera1 worker thread only. */
    private fun cacheZoomRange(p: Camera.Parameters) {
        cachedZoomRange = try {
            val ratios = p.zoomRatios
            if (ratios.isNullOrEmpty()) null else ZoomRange.from(ratios.first() / 100f, ratios.last() / 100f)
        } catch (_: Exception) {
            null
        }
    }
    /** Robust AF: continuous mode ignores autoFocus(), so switch to AUTO, scan, then restore continuous. */
    override fun triggerAutoFocus() {
        if (stopped) return
        focusLocked = false
        manualFocusDistance = null
        focusRestorePending = false
        focusRestoreAttempts = 0
        focusStatus = "autofocus"
        notifyFocusWaiters()
        focusEvent("autofocus scan")
        try {
            val p = camera.parameters
            if (p.supportedFocusModes?.contains(Camera.Parameters.FOCUS_MODE_AUTO) == true) {
                p.focusMode = Camera.Parameters.FOCUS_MODE_AUTO; camera.parameters = p
                lastFocusMode = p.focusMode
            }
            camera.cancelAutoFocus()
            camera.autoFocus { _, c ->
                try {
                    val pp = c.parameters
                    listOf(Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO, Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE)
                        .firstOrNull { pp.supportedFocusModes?.contains(it) == true }?.let { pp.focusMode = it; c.parameters = pp }
                } catch (_: Exception) {}
            }
        } catch (e: Exception) { Log.e(TAG, "AF: ${e.message}") }
    }

    override fun refocusAndHold() {
        if (!focusLocked) {
            triggerAutoFocus()
            return
        }
        focusRestoreAttempts = 0
        focusStatus = "manual re-focus"
        focusEvent("manual re-focus and hold requested")
        startFocusRestore()
    }

    /**
     * Best-effort manual focus. The Camera1 API has no focus-distance control, so this only maps to
     * coarse modes (no gradation across the 0..1 range): [distance] < 0 restores continuous AF;
     * ~0 uses INFINITY (far); any other value uses FIXED — the lens' fixed factory position (often
     * hyperfocal/infinity), not the current AF position — where the hardware supports it.
     */
    override fun setManualFocus(distance: Float) = live { p ->
        focusLocked = false
        focusRestorePending = false
        focusRestoreAttempts = 0
        manualFocusDistance = distance.takeIf { it >= 0f }
        notifyFocusWaiters()
        val modes = p.supportedFocusModes
        if (distance < 0f) {
            listOf(Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO, Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE)
                .firstOrNull { modes?.contains(it) == true }?.let { p.focusMode = it }
            focusStatus = "autofocus"
            lastFocusMode = p.focusMode
            focusEvent("manual focus cleared; continuous autofocus")
        } else {
            val mode = when {
                distance <= 0.05f && modes?.contains(Camera.Parameters.FOCUS_MODE_INFINITY) == true ->
                    Camera.Parameters.FOCUS_MODE_INFINITY
                modes?.contains(Camera.Parameters.FOCUS_MODE_FIXED) == true ->
                    Camera.Parameters.FOCUS_MODE_FIXED
                modes?.contains(Camera.Parameters.FOCUS_MODE_INFINITY) == true ->
                    Camera.Parameters.FOCUS_MODE_INFINITY
                else -> null
            }
            mode?.let { p.focusMode = it }
            focusStatus = "manual $distance -> ${p.focusMode}"
            lastFocusMode = p.focusMode
            focusEvent("manual focus $distance -> mode ${p.focusMode}")
        }
    }

    /**
     * Freeze autofocus at the lens' current position on Camera1. FOCUS_MODE_AUTO does not move the
     * lens unless autoFocus() is called, so simply selecting it stops continuous autofocus without
     * changing focus. Snapshot capture also skips its usual AF scan while locked.
     */
    override fun setFocusLock(locked: Boolean) = live { p ->
        focusLocked = locked
        focusRestorePending = false
        focusRestoreAttempts = 0
        if (locked) manualFocusDistance = null
        notifyFocusWaiters()
        val modes = p.supportedFocusModes
        if (locked) {
            listOf(
                Camera.Parameters.FOCUS_MODE_AUTO,
                Camera.Parameters.FOCUS_MODE_MACRO,
                Camera.Parameters.FOCUS_MODE_FIXED,
            ).firstOrNull { modes?.contains(it) == true }?.let { p.focusMode = it }
        } else {
            listOf(Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO, Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE)
                .firstOrNull { modes?.contains(it) == true }?.let { p.focusMode = it }
        }
        focusStatus = if (locked) "locked at current position (${p.focusMode})" else "autofocus (${p.focusMode})"
        lastFocusMode = p.focusMode
        focusEvent("focus ${if (locked) "locked" else "unlocked"} -> mode ${p.focusMode}")
    }

    /** Current optimal focus distance in dioptres, when the HAL reports one. */
    override fun currentFocusDistance(): Float? {
        if (stopped) return null
        return try {
            val distances = FloatArray(3)
            camera.parameters.getFocusDistances(distances)
            val meters = distances[Camera.Parameters.FOCUS_DISTANCE_OPTIMAL_INDEX]
            when {
                meters.isInfinite() -> 0f
                meters > 0f && meters.isFinite() -> 1f / meters
                else -> null
            }
        } catch (_: Exception) { null }
    }

    override fun focusState(): String {
        return "af=$lastFocusMode locked=$focusLocked restore=$focusRestorePending status=$focusStatus " +
            "manual=${formatDistance(manualFocusDistance)} attempts=$focusRestoreAttempts"
    }

    /**
     * Camera1 cannot set a focus distance, so restoring a saved lock means running one AF scan on
     * the new session and then holding the result. The old code only switched to AUTO, which froze
     * the lens at its post-restart default and left the stream blurry. A few retries cover HALs
     * whose first scan after the video reconfiguration fails.
     */
    override fun restoreFocusLock(distance: Float?) {
        focusLocked = true
        manualFocusDistance = null
        focusRestorePending = true
        focusRestoreAttempts = 0
        focusStatus = "restore: scanning"
        focusEvent("restore focus lock requested (saved ${formatDistance(distance)})")
        startFocusRestore()
    }

    private fun startFocusRestore() {
        if (stopped || !focusLocked) {
            focusRestorePending = false
            notifyFocusWaiters()
            return
        }
        focusRestorePending = true
        try {
            val p = camera.parameters
            if (p.supportedFocusModes?.contains(Camera.Parameters.FOCUS_MODE_AUTO) == true) {
                if (p.focusMode != Camera.Parameters.FOCUS_MODE_AUTO) {
                    p.focusMode = Camera.Parameters.FOCUS_MODE_AUTO
                    camera.parameters = p
                    lastFocusMode = p.focusMode
                }
                // Do not cancelAutoFocus() first: it resets the lens to its default. In AUTO mode
                // autoFocus() performs one scan and the lens then stays where that scan left it.
                camera.autoFocus { success, _ -> onFocusRestoreResult(success) }
                // Some HALs never call back; retry rather than leaving the lens mid-scan forever.
                Handler(Looper.getMainLooper()).postDelayed({
                    if (focusRestorePending && focusLocked && !stopped) {
                        focusEvent("focus restore AF timed out")
                        onFocusRestoreResult(false)
                    }
                }, 5000)
            } else {
                val modes = p.supportedFocusModes
                listOf(
                    Camera.Parameters.FOCUS_MODE_MACRO,
                    Camera.Parameters.FOCUS_MODE_FIXED,
                    Camera.Parameters.FOCUS_MODE_INFINITY,
                ).firstOrNull { modes?.contains(it) == true }?.let { p.focusMode = it }
                camera.parameters = p
                focusRestorePending = false
                lastFocusMode = p.focusMode
                focusStatus = "held using ${p.focusMode}"
                focusEvent("focus restore using fixed mode ${p.focusMode}")
                notifyFocusWaiters()
            }
        } catch (e: Exception) {
            Log.w(TAG, "focus restore: ${e.message}")
            focusEvent("focus restore failed: ${e.message}")
            onFocusRestoreResult(false)
        }
    }

    private fun onFocusRestoreResult(success: Boolean) {
        if (stopped || !focusLocked) {
            focusRestorePending = false
            notifyFocusWaiters()
            return
        }
        if (success) {
            focusRestorePending = false
            focusRestoreAttempts = 0
            focusStatus = "held after AF scan"
            focusEvent("focus restore AF locked")
            notifyFocusWaiters()
            return
        }
        if (focusRestoreAttempts >= 2) {
            focusRestorePending = false
            focusStatus = "restore failed; continuous autofocus"
            focusEvent("focus restore AF failed after retries; falling back to continuous autofocus")
            // Keep the saved lock for the next session, but do not leave this one frozen at the
            // post-restart default. Continuous AF at least gives the user a sharp picture.
            try {
                val p = camera.parameters
                listOf(Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO, Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE)
                    .firstOrNull { p.supportedFocusModes?.contains(it) == true }?.let {
                        p.focusMode = it
                        camera.parameters = p
                        lastFocusMode = it
                    }
            } catch (_: Exception) {}
            notifyFocusWaiters()
            return
        }
        focusRestoreAttempts++
        focusStatus = "restore retry $focusRestoreAttempts"
        focusEvent("focus restore retry $focusRestoreAttempts")
        Handler(Looper.getMainLooper()).postDelayed({
            if (focusLocked && focusRestorePending && !stopped) startFocusRestore()
            else {
                focusRestorePending = false
                notifyFocusWaiters()
            }
        }, 700)
    }

    private fun focusEvent(message: String) {
        Log.i(TAG, message)
        try { onFocusEvent?.invoke(message) } catch (_: Exception) {}
    }

    private fun formatDistance(distance: Float?): String =
        distance?.let { String.format(java.util.Locale.US, "%.2f D", it) } ?: "unknown"


    /** Release snapshots waiting on a restart focus scan. Main thread only. */
    private fun notifyFocusWaiters() {
        if (focusRestoreWaiters.isEmpty()) return
        val waiters = focusRestoreWaiters.toList()
        focusRestoreWaiters.clear()
        waiters.forEach {
            try { it() } catch (_: Exception) {}
        }
    }

    private fun live(block: (Camera.Parameters) -> Unit) {
        if (stopped) return
        try { val p = camera.parameters; block(p); camera.parameters = p } catch (_: Exception) {}
    }

    override fun stop() = stop(afterPreview = null)

    /**
     * Stops the camera without blocking the caller. The preview stops and the device is released on the
     * Camera1 thread, where some HALs take 20 s or more. [afterPreview] runs there once the preview has
     * stopped and before the slow release, for the GL pipe the preview drew into.
     */
    fun stop(afterPreview: (() -> Unit)?) {
        if (stopped) return
        stopped = true
        worker.release { close(afterPreview) }
    }

    /** Stops the preview and releases the device. Blocks, so it runs on the Camera1 thread only. */
    private fun close(afterPreview: (() -> Unit)?) {
        val startedAt = SystemClock.elapsedRealtime()
        try { camera.setPreviewCallbackWithBuffer(null) } catch (_: Exception) {}
        try { camera.stopPreview() } catch (_: Exception) {}
        try { frameExecutor.shutdownNow() } catch (_: Exception) {}
        try { afterPreview?.invoke() } catch (_: Exception) {}
        try { camera.release() } catch (_: Exception) {}
        val endedAt = SystemClock.elapsedRealtime()
        val took = endedAt - startedAt
        if (took > 1000) Log.w(TAG, "Camera1[$cameraId] close took ${took}ms, HAL is slow to release resources")
        if (took > SLOW_RELEASE_MS) slowReleaseEndedAt = endedAt
    }

    companion object {
        private const val TAG = "Camera1Capture"

        /** Every Camera1 open, preview start and release, one at a time and in order. */
        private val worker = CameraWorker("Camera1")

        /** A release slower than this can take cameraserver down with it: its watchdog aborts it. */
        private const val SLOW_RELEASE_MS = 3_000L
        /** Elapsed realtime when the last release slower than [SLOW_RELEASE_MS] ended, 0 if none did. */
        @Volatile private var slowReleaseEndedAt = 0L

        /**
         * Opens the camera [pickCamera] names on the Camera1 thread, after any release still running
         * there. [pickCamera] runs there too, since the camera list comes from cameraserver, which can
         * take seconds to answer while it restarts. A caller cancelled meanwhile never leaks the
         * device: it is released there once the open ends, before anything queued after it.
         */
        suspend fun open(
            pickCamera: () -> Int,
            targetW: Int,
            targetH: Int,
            onError: ((Int) -> Unit)? = null,
            onFocusEvent: ((String) -> Unit)? = null,
        ): Camera1Capture =
            worker.call(discard = { it.stopped = true; it.close(null) }) {
                Camera1Capture(pickCamera(), targetW, targetH, onError, onFocusEvent)
            }

        /**
         * Waits until every Camera1 open and release queued so far has finished, an open whose caller
         * gave up included. False after [timeoutMs].
         */
        suspend fun awaitReleased(timeoutMs: Long): Boolean = worker.awaitIdle(timeoutMs)

        /**
         * True while a Camera1 open, start or release runs, or for [withinMs] after a release slower
         * than [SLOW_RELEASE_MS]. cameraserver may then still hold the device or be coming back from an
         * abort (about 6 s seen), so a CameraX start without frames meanwhile says nothing about Camera2.
         */
        fun unsettled(withinMs: Long): Boolean {
            if (worker.busy) return true
            val endedAt = slowReleaseEndedAt
            return endedAt > 0L && SystemClock.elapsedRealtime() - endedAt < withinMs
        }

        private fun openWithRetry(id: Int): Camera {
            var last: Exception? = null
            // Give the HAL a beat to fully tear down the previous client's device. Reopening too fast
            // can hand back a handle whose preview lock never re-acquires, so takePicture then fails
            // with "attempt to use a locked camera from a different process".
            try { Thread.sleep(OPEN_SETTLE_MS) } catch (_: Exception) {}
            repeat(5) { try { return Camera.open(id) } catch (e: Exception) { last = e; Thread.sleep(250) } }
            throw last ?: RuntimeException("Camera.open($id) failed")
        }

        private const val OPEN_SETTLE_MS = 400L
    }
}
