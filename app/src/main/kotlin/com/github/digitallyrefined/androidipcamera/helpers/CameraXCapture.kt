package com.github.digitallyrefined.androidipcamera.helpers

import android.content.Context
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import androidx.camera.camera2.interop.applyCamera2InteropAsync
import androidx.camera.camera2.interop.camera2Interop
import androidx.camera.camera2.interop.cameraCharacteristics
import androidx.camera.camera2.interop.toCameraSelector
import androidx.camera.core.AspectRatio
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.SessionConfig
import androidx.camera.core.SurfaceOrientedMeteringPointFactory
import androidx.camera.core.UseCase
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Global/modern backend (CameraX). The live stream is fed from ImageAnalysis (YUV → encoder) — it
 * reliably honours the requested resolution (Preview-to-a-custom-Surface picks tiny sizes on some
 * legacy HALs, and Preview is screen-capped anyway). Full-res stills come from ImageCapture
 * (co-bound so no per-shot rebind); if the HAL never completes a takePicture, the freshest analysis
 * frame is encoded as a guaranteed fallback. Some HALs fail to configure any session containing a
 * still surface ("Unable to configure camera ... TimeoutException") — that wedge is detected by the
 * service via [hasProducedFrame] and it falls back to the Camera1 backend.
 * On a strong CPU this runs at the camera's frame rate; on weak/legacy chips the YUV→NV12 copy is
 * the bottleneck (~12fps) — which is why the service auto-prefers Camera1 on LEGACY hardware.
 *
 * [onFrame] is called for every analysis frame and MUST close the ImageProxy.
 */
class CameraXCapture(
    private val ctx: Context,
    private val owner: LifecycleOwner,
    private val front: Boolean,
    private val cameraId: String?,
    private val desired: Size,
    private val requestedFps: Int,
    private val previewSurfaceProvider: Preview.SurfaceProvider? = null,
    private val encoderSurfaceProvider: Preview.SurfaceProvider? = null,
    private val onEncoderSurfaceFallback: (() -> Unit)? = null,
    /** Receives focus-state transitions for the in-app diagnostic log. */
    private val onFocusEvent: ((String) -> Unit)? = null,
    /** Lowest frame rate the AE target range may fall to in low light; 0 keeps the stream at
     *  [requestedFps] (the previous behaviour). A lower floor lets the driver lengthen the
     *  exposure in a dark scene instead of holding a fixed 1/[requestedFps] s ceiling. */
    private val minFps: Int = 0,
    /** Live exposure time for scenes too dark for auto-exposure; see [LowLightExposure]. 0 = off. */
    lowLightExposureMs: Int = LowLightExposure.OFF,
    private val onFrame: (ImageProxy) -> Unit
) : CaptureBackend {
    @Volatile override var width = desired.width; private set
    @Volatile override var height = desired.height; private set
    @Volatile override var ready = false; private set
    @Volatile var encoderSurfaceBound = false
        private set

    private var provider: ProcessCameraProvider? = null
    // Read by zoomRange() from the HTTP thread; written on main when the session binds/tears down.
    @Volatile private var camera: androidx.camera.core.Camera? = null
    private var imageCapture: ImageCapture? = null
    // Always co-bound with the stream so a still snaps straight from the bound use case (no rebind).
    private var boundSelector: CameraSelector? = null
    private var analysisUseCase: ImageAnalysis? = null
    private var previewUseCase: Preview? = null
    private var encoderUseCase: Preview? = null
    @Volatile private var released = false
    /** True once the analysis stream has delivered at least one frame. The service uses this to spot
     *  a session that bound but never configured (no frames ever arrive) and fall back to Camera1. */
    @Volatile var hasProducedFrame = false
        private set
    /** Elapsed realtime of the last analysis frame, so the service can tell a stalled session from a live one. */
    @Volatile var lastFrameAtMs = 0L
        private set
    private val mainHandler = Handler(Looper.getMainLooper())
    /** Focus restore/fallback timers, separate from [mainHandler] so a snapshot completion cannot cancel them. */
    private val focusHandler = Handler(Looper.getMainLooper())
    @Volatile private var torchEnabled = false
    /** Whether the bound camera can drive the flash at all — auxiliary lenses (ultra-wide, depth)
     *  report FLASH_INFO_AVAILABLE=false on many multi-lens phones and enableTorch() then fails
     *  asynchronously, which a synchronous try/catch never sees. Lazy because it reads
     *  [logicalCameraId], declared below. */
    override val hasFlashUnit: Boolean by lazy {
        try {
            val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val want = if (front) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
            val id = logicalCameraId?.takeIf { it in cm.cameraIdList }
                ?: cm.cameraIdList.firstOrNull { cm.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == want }
            id != null && cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        } catch (_: Exception) { true }
    }
    // Cached camera controls, re-applied after a rebind (which replaces the camera control).
    @Volatile private var zoomRatio: Float? = null
    @Volatile private var exposureIndex: Int? = null
    /** Exposure compensation the sensor advertises; null when it has none (index 0..0 means no
     *  support, so a request would be silently ignored and the stream stays dark). */
    @Volatile private var deviceExposure: ExposureCompensation? = null
    // Cached manual focus (0f..1f) so it can be re-applied after an async (re)bind; null = autofocus.
    @Volatile private var manualFocus: Float? = null
    /** True while the lens is frozen at its current position by the focus-lock control. */
    @Volatile private var focusLocked = false
    /** Dioptre position saved with the lock so it can be restored exactly after a camera restart. */
    @Volatile private var lockedFocusDistance: Float? = null
    /** Latest reported lens focus distance in diopters; used to lock exactly where AF left the lens. */
    @Volatile private var lastFocusDistance: Float? = null
    /** Latest reported lens motion state; snapshots wait out MOVING so a still is not taken mid-move. */
    @Volatile private var lastLensState: Int? = null
    /** A LEGACY restore AF scan (see [scanAndHoldFocus]) is still running. */
    @Volatile private var focusRestorePending = false
    /** Generation counter: a newer focus command cancels stale restore scans, retries and fallbacks. */
    @Volatile private var focusGeneration = 0
    /** Token for one AF scan attempt; stale callbacks/timeouts are ignored. */
    @Volatile private var focusScanToken = 0
    @Volatile private var focusRestoreAttempts = 0
    @Volatile private var focusRestoreStartedAtMs = 0L
    /** Whether the last fallback observed the lens moving before it could be held again. */
    @Volatile private var focusFallbackSawMoving = false
    /** Current/last applied AF mode, for diagnostics only. */
    @Volatile private var appliedAfMode: Int? = null
    @Volatile private var focusStatus = "idle"
    /**
     * LEGACY Camera2 HALs only accept focus distance 0 (infinity), so a saved lock position cannot
     * be applied as a distance there; restoring it means scanning once and holding the result.
     */
    private val legacyHardware: Boolean by lazy {
        try {
            val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val id = logicalCameraId?.takeIf { it in cm.cameraIdList }
                ?: cm.cameraIdList.firstOrNull { candidate ->
                    cm.getCameraCharacteristics(candidate).get(CameraCharacteristics.LENS_FACING) ==
                        if (front) CameraCharacteristics.LENS_FACING_FRONT
                        else CameraCharacteristics.LENS_FACING_BACK
                }
            id != null &&
                cm.getCameraCharacteristics(id).get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL) ==
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY
        } catch (_: Exception) { false }
    }
    private val main = ContextCompat.getMainExecutor(ctx)
    private val analysisExec = Executors.newSingleThreadExecutor()
    @Volatile private var sensorIsoMax: Int? = null
    @Volatile private var analysisFpsRange: Range<Int>? = null
    @Volatile private var lowLight: LowLightExposure? = createLowLight(lowLightExposureMs)
    @Volatile private var lastLowLightSampleAtMs = 0L
    /** Main-thread generation so a stale asynchronous apply failure cannot clobber newer state. */
    private var lowLightApplyGeneration = 0
    private val analysisCaptureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult,
        ) {
            result.get(CaptureResult.LENS_FOCUS_DISTANCE)?.let { lastFocusDistance = it }
            result.get(CaptureResult.LENS_STATE)?.let { lastLensState = it }
            CameraLightMeter.reportAe(
                result.get(CaptureResult.SENSOR_SENSITIVITY),
                sensorIsoMax,
                result.get(CaptureResult.SENSOR_EXPOSURE_TIME),
                result.get(CaptureResult.SENSOR_FRAME_DURATION),
            )
            updateLowLight(result)
        }
    }

    // Latest analysis frame in NV21, so a still can fall back to it when the HAL's takePicture()
    // stalls or the camera is mid-restart — a guaranteed JPEG beats a 503.
    private val nv21Lock = Any()
    private var nv21Buffer: ByteArray? = null
    private var nv21RowBuffer: ByteArray? = null
    @Volatile private var latestNv21: ByteArray? = null
    @Volatile private var latestNv21W = 0
    @Volatile private var latestNv21H = 0
    @Volatile private var latestNv21AtMs = 0L

    private val logicalCameraId: String? = cameraId?.substringBefore(':')
    private val physicalCameraId: String? = cameraId
        ?.substringAfter(':', "")
        ?.takeIf { it.isNotBlank() }

    /** Upper ISO sensitivity the bound sensor reports, used by the Camera AE night trigger. */
    private fun readSensorIsoMax(): Int? = try {
        val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val id = logicalCameraId?.takeIf { it in cm.cameraIdList }
            ?: cm.cameraIdList.firstOrNull { candidate ->
                cm.getCameraCharacteristics(candidate).get(CameraCharacteristics.LENS_FACING) ==
                    if (front) CameraCharacteristics.LENS_FACING_FRONT
                    else CameraCharacteristics.LENS_FACING_BACK
            }
        id?.let { cm.getCameraCharacteristics(it).get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)?.upper }
    } catch (_: Exception) {
        null
    }

    fun start() {
        val future = ProcessCameraProvider.getInstance(ctx)
        future.addListener({
            try {
                val p = future.get(); provider = p
                // ImageAnalysis ignores a lone ResolutionStrategy unless a matching AspectRatioStrategy
                // is set too; PREFER_HIGHER lifts the analysis cap above the 640x480 default.
                val ratio = if (desired.width.toDouble() / desired.height >= 1.5) AspectRatio.RATIO_16_9 else AspectRatio.RATIO_4_3
                val sel = ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy(ratio, AspectRatioStrategy.FALLBACK_RULE_AUTO))
                    .setResolutionStrategy(ResolutionStrategy(desired, ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER))
                    .setAllowedResolutionMode(ResolutionSelector.PREFER_HIGHER_RESOLUTION_OVER_CAPTURE_RATE)
                    .build()
                // Pin every use case to a fixed rotation. Stream rotation comes only from the
                // per-camera rotate= control: the encoders ignore imageInfo.rotationDegrees and the
                // GL pipe ignores the surface's sensor transform, so this value must never follow
                // the display rotation.
                val aBuilder = ImageAnalysis.Builder()
                    .setResolutionSelector(sel)
                    .setTargetRotation(Surface.ROTATION_0)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
                aBuilder.applyPhysicalCameraId(physicalCameraId)
                sensorIsoMax = readSensorIsoMax()
                // Request the tightest advertised range around the configured FPS, unless the user
                // allowed a lower floor: a fixed [30,30] range caps every frame at 1/30 s, so a
                // dark scene cannot be brightened however far auto-exposure raises the gain.
                // The floor lets the driver lengthen the exposure (and the frame) instead.
                val fpsRange = targetFpsRange()
                analysisFpsRange = fpsRange
                fpsRange?.let {
                    Log.i(TAG, "AE fps range $it (requested $requestedFps, floor ${minFps.coerceAtLeast(1)})")
                }
                deviceExposure = ExposureCompensation.forCamera(ctx, cameraId)
                Log.i(TAG, "exposure compensation ${deviceExposure?.let { "${it.range} step ${it.stepEv} EV" } ?: "not supported"}")
                analysisUseCase = aBuilder.build()
                    .also { a -> a.setAnalyzer(analysisExec) { img ->
                        if (img.width != width || img.height != height) {
                            Log.i(TAG, "analysis size ${img.width}x${img.height} (desired ${desired.width}x${desired.height})")
                        }
                        width = img.width; height = img.height
                        hasProducedFrame = true
                        lastFrameAtMs = SystemClock.elapsedRealtime()
                        CameraLightMeter.reportYuvLuma(img)
                        // The NV21 copy only feeds the snapshot fallback, which accepts frames up to
                        // FRAME_FALLBACK_MAX_AGE_MS old. Converting every frame cost about 40% of the
                        // analyzer thread on a byte-buffer H.264 stream, so refresh it once a second.
                        val nowMs = System.currentTimeMillis()
                        if (nowMs - latestNv21AtMs >= FRAME_CACHE_INTERVAL_MS) try {
                            val crop = img.cropRect
                            val nv21 = synchronized(nv21Lock) {
                                convertYUV420toNV21(img, nv21Buffer, nv21RowBuffer).also {
                                    nv21Buffer = it
                                    if (nv21RowBuffer == null || nv21RowBuffer!!.size < img.planes[0].rowStride) {
                                        nv21RowBuffer = ByteArray(img.planes[0].rowStride)
                                    }
                                }
                            }
                            latestNv21 = nv21
                            latestNv21W = crop.width(); latestNv21H = crop.height()
                            latestNv21AtMs = nowMs
                        } catch (e: Exception) { Log.e(TAG, "frame cache: ${e.message}") }
                        onFrame(img)
                    } }
                // ImageCapture stays co-bound from start(): a still then snaps straight from the bound
                // use case, avoiding the per-shot unbind/rebind that hangs the session configuration on
                // some HALs. MINIMIZE_LATENCY captures from the repeating stream instead of asking the
                // HAL to reconfigure the session for a full-sensor still surface.
                val imageCaptureBuilder = ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                    .setTargetRotation(Surface.ROTATION_0)
                // On LEGACY HALs the default (full-sensor) still surface can bust the concurrent
                // stream budget, and CameraX then silently downgrades ImageAnalysis to 640x480
                // instead of failing the bind. Cap the still at the stream size there so the
                // requested analysis resolution sticks; modern HALs keep full-res stills.
                if (legacyHardware) {
                    imageCaptureBuilder.setResolutionSelector(
                        ResolutionSelector.Builder()
                            .setAspectRatioStrategy(AspectRatioStrategy(ratio, AspectRatioStrategy.FALLBACK_RULE_AUTO))
                            .setResolutionStrategy(ResolutionStrategy(desired, ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER))
                            .build()
                    )
                }
                imageCaptureBuilder.applyPhysicalCameraId(physicalCameraId)
                imageCapture = imageCaptureBuilder.build()
                previewSurfaceProvider?.let { pv ->
                    val previewBuilder = Preview.Builder().setResolutionSelector(sel)
                        .setTargetRotation(Surface.ROTATION_0)
                    fpsRange?.let { previewBuilder.setTargetFrameRate(it) }
                    previewBuilder.applyPhysicalCameraId(physicalCameraId)
                    previewUseCase = previewBuilder.build().also { it.setSurfaceProvider(pv) }
                }
                encoderSurfaceProvider?.let { pv ->
                    val previewBuilder = Preview.Builder().setResolutionSelector(sel)
                        .setTargetRotation(Surface.ROTATION_0)
                    fpsRange?.let { previewBuilder.setTargetFrameRate(it) }
                    previewBuilder.applyPhysicalCameraId(physicalCameraId)
                    encoderUseCase = previewBuilder.build().also { it.setSurfaceProvider(pv) }
                }
                boundSelector = logicalCameraId?.toCameraSelector()
                    ?: if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
                rebind()
                ready = true
                Log.i(TAG, "bound desired ${desired.width}x${desired.height} front=$front cameraId=${cameraId ?: "default"}")
            } catch (e: Exception) { Log.e(TAG, "start: ${e.message}") }
        }, main)
    }

    /** (Re)bind the streaming use cases on the main thread. When the device cannot fit every
     *  requested use case, shed the optional ones in [CameraXBindingPolicy] order. The encoder
     *  surface is the last to go: the CPU-fed YUV fallback cannot sustain full-HD frame rates. */
    private fun rebind() {
        if (released) return
        val p = provider ?: return
        val sel = boundSelector ?: return
        val analysis = analysisUseCase ?: return
        val candidates = CameraXBindingPolicy.candidates(
            display = previewUseCase != null,
            encoder = encoderUseCase != null,
            still = imageCapture != null,
        )
        var bound: CameraXBinding? = null
        var lastException: Exception? = null
        for ((index, candidate) in candidates.withIndex()) {
            val cases = mutableListOf<androidx.camera.core.UseCase>()
            if (candidate.display) previewUseCase?.let { cases.add(it) }
            if (candidate.encoder) encoderUseCase?.let { cases.add(it) }
            cases.add(analysis)
            if (candidate.still) imageCapture?.let { cases.add(it) }
            // On slow HALs (e.g. Exynos 7420) the previous camera close() can take 400ms–6s.
            // bindToLifecycle() may fail if the HAL hasn't finished tearing down, so retry the
            // requested combination; reduced combinations are attempted once each.
            val attempts = if (index == 0) 3 else 1
            for (attempt in 1..attempts) {
                try {
                    p.unbindAll()
                    val session = SessionConfig.Builder(cases)
                        .camera2Interop {
                            repeatingCaptureCallback = analysisCaptureCallback
                            analysisFpsRange?.let {
                                setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it)
                            }
                        }
                        .build()
                    camera = p.bindToLifecycle(owner, sel, session)
                    bound = candidate
                    lastException = null
                    break
                } catch (e: Exception) {
                    lastException = e
                    // A rejected surface combination will not become valid on a retry; only slow
                    // HAL teardown benefits from waiting, so move on to the next combination.
                    val unsupported = e.message?.contains("No supported surface combination") == true
                    if (attempt < attempts && !unsupported) {
                        Log.w(TAG, "bindToLifecycle failed (attempt $attempt/$attempts): ${e.message}; retrying in 500ms...")
                        Thread.sleep(500)
                    } else break
                }
            }
            if (bound != null) break
            if (candidates.size > 1) Log.w(TAG, "bind $candidate failed: ${lastException?.message}")
        }
        if (bound == null) {
            Log.e(TAG, "bindToLifecycle failed after ${candidates.size} combinations: ${lastException?.message}")
            throw lastException ?: IllegalStateException("Could not bind the camera")
        }
        // The bound camera is the authority on exposure compensation: it can narrow the range the sensor advertises. Refresh the cached range so
        // a stored EV index is clamped to what this session actually accepts.
        camera?.cameraInfo?.exposureState?.let { state ->
            val range = state.exposureCompensationRange
            val step = state.exposureCompensationStep
            if (state.isExposureCompensationSupported) {
                ExposureCompensation.of(range.lower, range.upper, step.numerator, step.denominator)
                    ?.let { deviceExposure = it }
            }
            Log.i(TAG, "exposure state supported=${state.isExposureCompensationSupported} range=$range step=$step")
        }
        encoderSurfaceBound = bound.encoder && encoderUseCase != null
        if (encoderUseCase != null && !bound.encoder) {
            Log.w(TAG, "Could not keep the H.264 encoder surface; using software YUV encoding")
            encoderUseCase = null
            onEncoderSurfaceFallback?.invoke()
        }
        if (previewUseCase != null && !bound.display) {
            Log.w(TAG, "Could not keep the on-phone preview in this camera session")
            previewUseCase = null
        }
        if (imageCapture != null && !bound.still) {
            Log.w(TAG, "Could not keep full-resolution stills; snapshots use the analysis frame")
            imageCapture = null
        }
        Log.i(TAG, "bound use cases: display=${bound.display} encoder=${bound.encoder} still=${bound.still}; analysis=true")
        // The bound camera is the authority on exposure compensation: it can narrow the range the
        // sensor advertises. Refresh the cached range so a stored EV index is clamped to what this
        // session actually accepts.
        camera?.cameraInfo?.exposureState?.let { state ->
            val range = state.exposureCompensationRange
            val step = state.exposureCompensationStep
            if (state.isExposureCompensationSupported) {
                ExposureCompensation.of(range.lower, range.upper, step.numerator, step.denominator)
                    ?.let { deviceExposure = it }
            }
            Log.i(TAG, "exposure state supported=${state.isExposureCompensationSupported} range=$range step=$step")
        }
        // Re-apply cached controls, since rebinding replaces the camera control.
        val cc = camera?.cameraControl
        if (torchEnabled && hasFlashUnit) setTorch(true)
        zoomRatio?.let { applyZoomWithRetry(it) }
        exposureIndex?.let { requested ->
            val index = deviceExposure?.clamp(requested) ?: requested
            exposureIndex = index
            try { cc?.setExposureCompensationIndex(index) } catch (_: Exception) {}
        }
        if (focusLocked) applyFocusLock(fromRestore = true)
        else manualFocus?.let { setManualFocus(it) }
    }

    private var zoomGeneration = 0

    /**
     * Apply a zoom ratio, retrying briefly on failure. Right after a (re)bind, CameraX's reported
     * zoom range (from CONTROL_ZOOM_RATIO_RANGE) can momentarily reject an otherwise-valid ratio —
     * this mostly bites sub-1.0x (ultra-wide) ratios, since >=1.0x is almost always within the
     * camera's default range and succeeds on the first try. Without this retry, a saved sub-1.0x
     * zoom would silently fail to restore on app startup.
     */
    private fun applyZoomWithRetry(ratio: Float, attemptsLeft: Int = 10, generation: Int = ++zoomGeneration) {
        if (generation != zoomGeneration || released) return
        val cc = camera?.cameraControl ?: return
        try {
            val future = cc.setZoomRatio(ratio)
            future.addListener({
                if (generation != zoomGeneration || released) return@addListener
                try {
                    future.get()
                } catch (e: Exception) {
                    if (generation != zoomGeneration || released) return@addListener
                    if (attemptsLeft > 0) {
                        mainHandler.postDelayed({ applyZoomWithRetry(ratio, attemptsLeft - 1, generation) }, 150)
                    } else {
                        Log.e(TAG, "zoom $ratio failed after retries: ${e.message}")
                    }
                }
            }, main)
        } catch (e: Exception) {
            if (generation != zoomGeneration || released) return
            if (attemptsLeft > 0) {
                mainHandler.postDelayed({ applyZoomWithRetry(ratio, attemptsLeft - 1, generation) }, 150)
            } else {
                Log.e(TAG, "zoom $ratio rejected after retries: ${e.message}")
            }
        }
    }

    override fun captureStill(onJpeg: (ByteArray?) -> Unit) {
        if (provider == null || released) return onJpeg(null)
        val ic = imageCapture ?: return onJpeg(frameFallbackJpeg())
        // ImageCapture stays bound from start(), so a still needs no rebind — per-shot unbind/rebind
        // cycles hang the session configuration on some HALs. Just snap from the bound use case.
        main.execute {
            if (released) return@execute onJpeg(null)
            var finished = false
            fun done(result: ByteArray?) {
                if (finished) return
                finished = true
                mainHandler.removeCallbacksAndMessages(null)
                onJpeg(result)
            }
            // Watchdog: if the HAL never calls back, fall back to the live analysis frame so the
            // snapshot still succeeds.
            mainHandler.postDelayed({
                if (!finished) {
                    Log.w(TAG, "capture timeout — falling back to analysis frame")
                    done(frameFallbackJpeg())
                }
            }, CAPTURE_TIMEOUT_MS)
            val shoot = Runnable {
                if (finished) return@Runnable
                ic.takePicture(main, object : ImageCapture.OnImageCapturedCallback() {
                    override fun onCaptureSuccess(image: ImageProxy) {
                        val b = try {
                            val buf = image.planes[0].buffer
                            ByteArray(buf.remaining()).also { buf.get(it) }
                        } catch (e: Exception) { Log.e(TAG, "read: ${e.message}"); null } finally { image.close() }
                        done(b)
                    }
                    override fun onError(e: ImageCaptureException) {
                        Log.e(TAG, "capture: ${e.message}")
                        done(frameFallbackJpeg())
                    }
                })
            }
            // A fresh lock/manual restore moves the lens over several frames; taking the still
            // mid-move gives a blurry photo even though the repeating stream settles sharp a
            // moment later. Wait briefly for the lens to stop (bounded by the watchdog above).
            var settleChecks = 0
            val shootWhenSettled = object : Runnable {
                override fun run() {
                    if (finished || released) return
                    val waiting = (focusLocked || manualFocus != null) &&
                        (focusRestorePending || lastLensState == CameraMetadata.LENS_STATE_MOVING)
                    if (waiting && settleChecks < 50) {
                        settleChecks++
                        mainHandler.postDelayed(this, 100)
                    } else {
                        shoot.run()
                    }
                }
            }
            // Wait for the re-applied zoom to actually take effect, else the still would be captured
            // at the reset (1.0x) zoom.
            val zoomFuture = zoomRatio?.let { r -> try { camera?.cameraControl?.setZoomRatio(r) } catch (_: Exception) { applyZoomWithRetry(r); null } }
            if (zoomFuture != null) zoomFuture.addListener(shootWhenSettled, main) else shootWhenSettled.run()
        }
    }

    /** JPEG encoded from the latest analysis frame (if still fresh), or null. Guarantees a snapshot
     *  whenever the camera is producing frames. */
    private fun frameFallbackJpeg(): ByteArray? {
        val nv: ByteArray; val w: Int; val h: Int
        synchronized(nv21Lock) {
            val cached = latestNv21 ?: run { Log.w(TAG, "fallback: no cached frame"); return null }
            val age = System.currentTimeMillis() - latestNv21AtMs
            if (age > FRAME_FALLBACK_MAX_AGE_MS) {
                Log.w(TAG, "fallback: cached frame stale (${age}ms)")
                return null
            }
            nv = cached.copyOf()   // copy under the lock so the analyzer can't overwrite mid-encode
            w = latestNv21W; h = latestNv21H
        }
        if (w == 0 || h == 0) return null
        return try {
            val quality = DeviceMemoryHelper.mjpegJpegQuality(ctx)
            convertNV21toJPEG(nv, w, h, quality)
        } catch (e: OutOfMemoryError) {
            Log.e(TAG, "frame fallback OOM")
            try { System.gc() } catch (_: Exception) {}
            null
        } catch (e: Exception) {
            Log.e(TAG, "frame fallback: ${e.message}")
            null
        }
    }

    override fun getTorch(): Boolean = torchEnabled
    override fun setTorch(on: Boolean) {
        // Lenses without a flash unit must report OFF even when asked for ON, so the service knows
        // to route the torch through a flash-capable camera instead.
        if (on && !hasFlashUnit) {
            torchEnabled = false
            return
        }
        try {
            val future = camera?.cameraControl?.enableTorch(on) ?: return
            // enableTorch reports failure through the future, not by throwing — observe it or the
            // failure is completely silent and internal state drifts from the real LED. Do not set
            // [torchEnabled] optimistically: the service's verifier uses getTorch() to decide
            // whether the LED stuck, so an enable that lost the race against a settling camera
            // must read as off and be retried instead of looking successful.
            future.addListener({
                try {
                    future.get()
                    torchEnabled = on
                } catch (e: Exception) {
                    Log.w(TAG, "enableTorch($on): ${e.message}")
                    if (on) torchEnabled = false
                }
            }, main)
        } catch (e: Exception) {
            Log.w(TAG, "enableTorch($on): ${e.message}")
            if (on) torchEnabled = false
        }
    }
    override fun setExposure(ev: Int) {
        // Clamp to the sensor's advertised steps before CameraX sees the value: an out-of-range
        // index is rejected asynchronously and the stream silently keeps its old brightness.
        val info = deviceExposure ?: ExposureCompensation.forCamera(ctx, cameraId)
        val index = info?.clamp(ev) ?: ev
        if (info == null) {
            Log.i(TAG, "exposure compensation not supported by this camera; ignoring $ev")
        } else if (index != ev) {
            Log.w(TAG, "exposure index $ev clamped to $index (range ${info.range})")
        }
        exposureIndex = index
        try { camera?.cameraControl?.setExposureCompensationIndex(index) } catch (e: Exception) {
            Log.w(TAG, "exposure: ${e.message}")
        }
    }

    private fun createLowLight(ms: Int): LowLightExposure? =
        if (ms <= LowLightExposure.OFF) null
        else LowLightExposure.capability(ctx, cameraId)?.let { LowLightExposure(ms, it) }

    override fun setLowLightExposure(ms: Int) {
        val previous = lowLight
        lowLight = createLowLight(ms)
        lastLowLightSampleAtMs = 0L
        if (previous?.manual != null) applyLowLight(null)
        Log.i(TAG, "low-light exposure ${if (lowLight == null) "off" else "$ms ms"}")
    }

    /** Runs on the camera callback thread; request changes are posted to the main thread. */
    private fun updateLowLight(result: TotalCaptureResult) {
        val controller = lowLight ?: return
        val now = SystemClock.elapsedRealtime()
        if (now - lastLowLightSampleAtMs < LowLightExposure.SAMPLE_INTERVAL_MS) return
        lastLowLightSampleAtMs = now
        val action = if (torchEnabled) {
            controller.release(now)
        } else {
            controller.onSample(
                LowLightExposure.Sample(
                    iso = result.get(CaptureResult.SENSOR_SENSITIVITY),
                    boost = result.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST),
                    exposureNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME),
                    frameDurationNs = result.get(CaptureResult.SENSOR_FRAME_DURATION),
                    luma = CameraLightMeter.sample()?.luma,
                    autoExposure = result.get(CaptureResult.CONTROL_AE_MODE) != CameraMetadata.CONTROL_AE_MODE_OFF,
                    nowMs = now,
                )
            )
        }
        when (action) {
            LowLightExposure.Action.None -> Unit
            LowLightExposure.Action.Release -> mainHandler.post { if (lowLight === controller) applyLowLight(null) }
            is LowLightExposure.Action.Apply ->
                mainHandler.post { if (lowLight === controller) applyLowLight(action.manual) }
        }
    }

    /** Switches the running session between auto-exposure (null) and [manual] sensor values. */
    private fun applyLowLight(manual: LowLightExposure.Manual?) {
        val previousReported = CameraLightMeter.isManualLowLight()
        val generation = ++lowLightApplyGeneration
        CameraLightMeter.reportManualLowLight(manual != null)
        val cam = camera ?: run {
            if (!released && generation == lowLightApplyGeneration) {
                CameraLightMeter.reportManualLowLight(previousReported)
            }
            return
        }
        val description = manual?.let { "${it.exposureNs / 1_000_000} ms iso=${it.iso} boost=${it.boost}" }
            ?: "released to auto"
        val future = try {
            cam.cameraControl.applyCamera2InteropAsync {
                // Only touch the exposure keys: a manual or locked focus lives in the same options.
                if (manual == null) {
                    clearCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE)
                    clearCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME)
                    clearCaptureRequestOption(CaptureRequest.SENSOR_FRAME_DURATION)
                    clearCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY)
                    clearCaptureRequestOption(CaptureRequest.CONTROL_POST_RAW_SENSITIVITY_BOOST)
                } else {
                    setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
                    setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME, manual.exposureNs)
                    setCaptureRequestOption(CaptureRequest.SENSOR_FRAME_DURATION, manual.exposureNs)
                    setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, manual.iso)
                    if (manual.boost > LowLightExposure.NO_BOOST) {
                        setCaptureRequestOption(CaptureRequest.CONTROL_POST_RAW_SENSITIVITY_BOOST, manual.boost)
                    } else {
                        clearCaptureRequestOption(CaptureRequest.CONTROL_POST_RAW_SENSITIVITY_BOOST)
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "low-light exposure $description: ${e.message}")
            if (!released && generation == lowLightApplyGeneration) {
                CameraLightMeter.reportManualLowLight(previousReported)
            }
            return
        }
        future.addListener({
            try {
                future.get()
                Log.i(TAG, "low-light exposure $description")
            } catch (e: Exception) {
                Log.w(TAG, "low-light exposure $description failed: ${e.message}")
                if (!released && generation == lowLightApplyGeneration) {
                    CameraLightMeter.reportManualLowLight(previousReported)
                }
            }
        }, main)
    }

    override fun setZoom(ratio: Float) { zoomRatio = ratio; applyZoomWithRetry(ratio) }
    override fun zoomRange(): ZoomRange? = try {
        camera?.cameraInfo?.zoomState?.value?.let { ZoomRange.from(it.minZoomRatio, it.maxZoomRatio) }
    } catch (_: Exception) { null }
    override fun triggerAutoFocus() {
        focusGeneration++
        cancelFocusRestore()
        focusLocked = false
        lockedFocusDistance = null
        focusStatus = "autofocus"
        focusEvent("autofocus scan")
        try {
            val cam = camera ?: return
            // Drop any manual-focus override, else the lingering CONTROL_AF_MODE_OFF
            // defeats the AF scan below.
            manualFocus = null
            try { cam.cameraControl.cancelFocusAndMetering() } catch (_: Exception) {}
            try { cam.cameraControl.applyCamera2InteropAsync { clearAllCaptureRequestOptions() } } catch (_: Exception) {}
            appliedAfMode = CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE
            val pt = SurfaceOrientedMeteringPointFactory(1f, 1f).createPoint(0.5f, 0.5f)
            cam.cameraControl.startFocusAndMetering(
                FocusMeteringAction.Builder(pt, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE)
                    .setAutoCancelDuration(3, TimeUnit.SECONDS).build())
        } catch (e: Exception) { Log.e(TAG, "AF: ${e.message}") }
    }

    /**
     * Fixed manual focus via Camera2 interop. [distance] 0f..1f maps to LENS_FOCUS_DISTANCE
     * in diopters (0f = infinity, 1f = the lens' minimum focus distance / nearest). A negative
     * value clears the override and restores continuous autofocus.
     */
    override fun setManualFocus(distance: Float) {
        focusGeneration++
        cancelFocusRestore()
        focusLocked = false
        lockedFocusDistance = null
        val cam = camera ?: run { manualFocus = distance.takeIf { it >= 0f }; return }
        try {
            if (distance < 0f) {
                // Clear the override so CameraX resumes its own continuous AF.
                manualFocus = null
                appliedAfMode = CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                focusStatus = "autofocus"
                try { cam.cameraControl.cancelFocusAndMetering() } catch (_: Exception) {}
                cam.cameraControl.applyCamera2InteropAsync { clearAllCaptureRequestOptions() }
                return
            }
            val norm = distance.coerceIn(0f, 1f)
            manualFocus = norm
            // Nearest focus in diopters; 0f (fixed-focus lens) leaves us at infinity, which is fine.
            val minDist = cam.cameraInfo.cameraCharacteristics
                .get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
            cam.cameraControl.applyCamera2InteropAsync {
                clearAllCaptureRequestOptions()
                setCaptureRequestOption(
                    CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                setCaptureRequestOption(
                    CaptureRequest.LENS_FOCUS_DISTANCE, norm * minDist)
            }
            appliedAfMode = CameraMetadata.CONTROL_AF_MODE_OFF
            focusStatus = "manual ${norm} -> ${norm * minDist} D"
            focusEvent("manual focus $norm -> ${norm * minDist} D (AF off)")
        } catch (e: Exception) { Log.e(TAG, "manualFocus: ${e.message}") }
    }

    override fun currentFocusDistance(): Float? = lastFocusDistance

    /**
     * Apply the cached lock position. On non-LEGACY hardware [CaptureRequest.LENS_FOCUS_DISTANCE]
     * restores the exact saved position. LEGACY HALs ignore non-zero distances, so they always run
     * the scan-and-hold restore below; even when the HAL did not report a distance when the lock was
     * taken, freezing the fresh session at its default would leave the stream blurry forever.
     */
    private fun applyFocusLock(fromRestore: Boolean) {
        if (fromRestore && legacyHardware) {
            focusRestorePending = true
            scanAndHoldFocus("legacy restore")
            return
        }
        val cam = camera ?: return
        try {
            val frozen = lockedFocusDistance ?: lastFocusDistance
            var afMode: Int
            var lockDistance: Float? = null
            if (legacyHardware) {
                // LEGACY only accepts distance 0, and a lock must not move the lens anyway: AUTO
                // holds the current position until an explicit AF trigger.
                afMode = CameraMetadata.CONTROL_AF_MODE_AUTO
                appliedAfMode = afMode
                focusStatus = "locked at current position"
            } else if (frozen != null) {
                // AF OFF plus the saved value is an exact freeze. Do not set a guessed distance
                // when unavailable: AUTO holds the lens at its current position until a trigger.
                afMode = CameraMetadata.CONTROL_AF_MODE_OFF
                lockDistance = frozen
                appliedAfMode = afMode
                focusStatus = "locked at ${formatDistance(frozen)}"
            } else {
                afMode = CameraMetadata.CONTROL_AF_MODE_AUTO
                appliedAfMode = afMode
                focusStatus = "locked at current position"
            }
            cam.cameraControl.applyCamera2InteropAsync {
                clearAllCaptureRequestOptions()
                setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, afMode)
                lockDistance?.let { setCaptureRequestOption(CaptureRequest.LENS_FOCUS_DISTANCE, it) }
            }
            focusRestorePending = false
            focusEvent("focus locked: $focusStatus")
        } catch (e: Exception) {
            Log.e(TAG, "focusLock: ${e.message}")
            focusEvent("focus lock failed: ${e.message}")
        }
    }

    /**
     * LEGACY restore: run one AF scan on the fresh session and hold the result (auto-cancel
     * disabled, so CameraX does not resume continuous AF). The scan waits for the first frame,
     * retries a few times, and falls back to continuous autofocus if the HAL never accepts it.
     * Mirrors the Camera1 restore path and makes a failed restore recover without a manual unlock.
     */
    private fun scanAndHoldFocus(
        reason: String,
        attempt: Int = 1,
        generation: Int = focusGeneration,
    ) {
        if (released || generation != focusGeneration) return
        val cam = camera ?: run {
            focusRestorePending = false
            return
        }
        if (focusRestoreStartedAtMs == 0L) focusRestoreStartedAtMs = SystemClock.elapsedRealtime()
        // Starting AF before the session produces frames lets some HALs silently drop the trigger.
        val waitedMs = SystemClock.elapsedRealtime() - focusRestoreStartedAtMs
        if (!hasProducedFrame && waitedMs < FOCUS_RESTORE_FRAME_WAIT_MS) {
            focusStatus = "waiting for first frame"
            focusHandler.postDelayed({
                if (generation == focusGeneration && !released) {
                    scanAndHoldFocus(reason, attempt, generation)
                }
            }, 200)
            return
        }
        val token = ++focusScanToken
        focusRestorePending = true
        focusStatus = "$reason scan (attempt $attempt/$FOCUS_RESTORE_MAX_ATTEMPTS)"
        focusEvent("$focusStatus (saved ${formatDistance(lockedFocusDistance)})")
        try {
            try { cam.cameraControl.applyCamera2InteropAsync { clearAllCaptureRequestOptions() } } catch (_: Exception) {}
            manualFocus = null
            appliedAfMode = CameraMetadata.CONTROL_AF_MODE_AUTO
            val pt = SurfaceOrientedMeteringPointFactory(1f, 1f).createPoint(0.5f, 0.5f)
            val future = cam.cameraControl.startFocusAndMetering(
                FocusMeteringAction.Builder(pt, FocusMeteringAction.FLAG_AF)
                    .disableAutoCancel()
                    .build())
            future.addListener({
                if (token != focusScanToken || generation != focusGeneration || released) return@addListener
                val success = try { future.get().isFocusSuccessful } catch (_: Exception) { false }
                if (success) {
                    focusRestorePending = false
                    focusRestoreAttempts = 0
                    lastFocusDistance?.let { lockedFocusDistance = it }
                    focusStatus = "held at ${formatDistance(lastFocusDistance)}"
                    focusEvent("focus restore scan succeeded; $focusStatus")
                } else {
                    retryOrFallback(reason, attempt, generation, token)
                }
            }, main)
            focusHandler.postDelayed({
                if (token == focusScanToken && focusRestorePending &&
                    generation == focusGeneration && !released
                ) {
                    focusEvent("focus restore scan timed out")
                    retryOrFallback(reason, attempt, generation, token)
                }
            }, FOCUS_RESTORE_TIMEOUT_MS)
        } catch (e: Exception) {
            Log.w(TAG, "focus restore: ${e.message}")
            retryOrFallback(reason, attempt, generation, token)
        }
    }

    private fun retryOrFallback(reason: String, attempt: Int, generation: Int, token: Int) {
        if (token != focusScanToken || generation != focusGeneration || released) return
        focusScanToken++  // invalidate a late AF callback or timeout from this attempt
        if (attempt < FOCUS_RESTORE_MAX_ATTEMPTS) {
            focusRestoreAttempts = attempt
            focusStatus = "$reason scan failed; retry ${attempt + 1}/$FOCUS_RESTORE_MAX_ATTEMPTS"
            focusEvent(focusStatus)
            focusHandler.postDelayed({
                if (generation == focusGeneration && !released) {
                    scanAndHoldFocus(reason, attempt + 1, generation)
                }
            }, FOCUS_RESTORE_RETRY_DELAY_MS)
            return
        }
        focusRestorePending = false
        focusRestoreAttempts = 0
        focusStatus = "restore failed; continuous autofocus"
        focusEvent("focus restore failed after $FOCUS_RESTORE_MAX_ATTEMPTS scans; falling back to continuous autofocus")
        // This is exactly what unticking Lock Focus did: clear the interop override. Leaving it
        // frozen at the new session's default is worse than a little autofocus hunting.
        try {
            camera?.let {
                try { it.cameraControl.cancelFocusAndMetering() } catch (_: Exception) {}
                try { it.cameraControl.applyCamera2InteropAsync { clearAllCaptureRequestOptions() } } catch (_: Exception) {}
            }
        } catch (_: Exception) {}
        appliedAfMode = CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE
        startFallbackHold(generation)
    }

    /**
     * After a failed restore, let continuous AF focus and freeze the result once the lens has
     * visibly moved and then stopped. If that cannot be confirmed, keep continuous AF running:
     * the user's picture is sharp even though the old lock position was not restored.
     */
    private fun startFallbackHold(generation: Int) {
        focusFallbackSawMoving = false
        val deadline = SystemClock.elapsedRealtime() + FOCUS_FALLBACK_TIMEOUT_MS
        val poll = object : Runnable {
            override fun run() {
                if (generation != focusGeneration || released) return
                val state = lastLensState
                if (state == CameraMetadata.LENS_STATE_MOVING) focusFallbackSawMoving = true
                if (focusFallbackSawMoving && state == CameraMetadata.LENS_STATE_STATIONARY) {
                    focusStatus = "held after continuous autofocus"
                    focusEvent("focus fallback: lens settled; $focusStatus")
                    applyFocusLock(fromRestore = false)
                    return
                }
                if (SystemClock.elapsedRealtime() >= deadline) {
                    focusStatus = "continuous autofocus (fallback)"
                    focusEvent("focus fallback: lens did not settle; leaving continuous autofocus")
                    return
                }
                focusHandler.postDelayed(this, FOCUS_FALLBACK_POLL_MS)
            }
        }
        focusHandler.postDelayed(poll, FOCUS_FALLBACK_POLL_MS)
    }

    /**
     * Freeze autofocus at the lens' current position. The latest reported distance is cached so
     * the same position can be restored after the camera is reinitialised (viewer connect, a
     * resolution change, or an On-demand camera waking up).
     */
    override fun setFocusLock(locked: Boolean) {
        focusGeneration++
        cancelFocusRestore()
        focusLocked = locked
        if (!locked) {
            lockedFocusDistance = null
            val cam = camera ?: return
            try { cam.cameraControl.cancelFocusAndMetering() } catch (_: Exception) {}
            try { cam.cameraControl.applyCamera2InteropAsync { clearAllCaptureRequestOptions() } } catch (_: Exception) {}
            appliedAfMode = CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE
            focusStatus = "autofocus"
            focusEvent("focus unlocked; continuous autofocus")
            return
        }
        manualFocus = null
        lockedFocusDistance = lastFocusDistance
        focusStatus = "locking"
        focusEvent("focus lock requested at ${formatDistance(lockedFocusDistance)}")
        applyFocusLock(fromRestore = false)
    }

    override fun restoreFocusLock(distance: Float?) {
        focusGeneration++
        cancelFocusRestore()
        focusLocked = true
        manualFocus = null
        lockedFocusDistance = distance ?: lastFocusDistance
        focusRestoreStartedAtMs = SystemClock.elapsedRealtime()
        focusStatus = if (legacyHardware) "restore: waiting to scan" else "restoring"
        focusEvent("restore focus lock requested (saved ${formatDistance(distance)})")
        applyFocusLock(fromRestore = true)
    }

    override fun refocusAndHold() {
        if (!focusLocked) {
            triggerAutoFocus()
            return
        }
        focusGeneration++
        cancelFocusRestore()
        focusRestoreStartedAtMs = SystemClock.elapsedRealtime()
        focusStatus = "manual re-focus"
        focusRestorePending = true
        focusEvent("manual re-focus and hold requested")
        scanAndHoldFocus("manual re-focus")
    }

    private fun cancelFocusRestore() {
        focusScanToken++
        focusRestorePending = false
        focusRestoreAttempts = 0
    }

    private fun focusEvent(message: String) {
        try { onFocusEvent?.invoke(message) } catch (_: Exception) {}
    }

    private fun formatDistance(distance: Float?): String =
        distance?.let { String.format(java.util.Locale.US, "%.2f D", it) } ?: "unknown"

    override fun focusState(): String {
        val af = when (appliedAfMode) {
            CameraMetadata.CONTROL_AF_MODE_OFF -> "off"
            CameraMetadata.CONTROL_AF_MODE_AUTO -> "auto"
            CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE -> "continuous-picture"
            CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO -> "continuous-video"
            else -> "unknown"
        }
        val lens = when (lastLensState) {
            CameraMetadata.LENS_STATE_MOVING -> "moving"
            CameraMetadata.LENS_STATE_STATIONARY -> "stationary"
            else -> "unknown"
        }
        return "af=$af locked=$focusLocked restore=$focusRestorePending status=$focusStatus " +
            "lens=$lens distance=${formatDistance(lastFocusDistance)} saved=${formatDistance(lockedFocusDistance)} " +
            "legacy=$legacyHardware"
    }

    /** The advertised AE range that best matches the configured stream FPS. Preferring the tightest
     *  containing range keeps auto-exposure from dropping to single-digit frame rates in low light;
     *  [minFps] widens that range downwards only as far as the user allowed. */
    private fun targetFpsRange(): Range<Int>? = try {
        val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val want = if (front) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
        val id = logicalCameraId?.takeIf { it in cm.cameraIdList }
            ?: cm.cameraIdList.firstOrNull { cm.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == want }
            ?: cm.cameraIdList.first()
        val advertised = cm.getCameraCharacteristics(id)
            .get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            ?.map { FpsRange(it.lower, it.upper) }
            .orEmpty()
        if (advertised.isEmpty()) {
            // No advertised ranges: let the HAL choose rather than guessing a range it may reject.
            null
        } else {
            CaptureFps.select(advertised, requestedFps, minFps)?.let { Range(it.lower, it.upper) }
        }
    } catch (e: Exception) { Log.e(TAG, "fpsRange: ${e.message}"); null }

    override fun stop() {
        ready = false
        released = true               // block any in-flight capture callback from touching the camera
        lowLight = null
        lowLightApplyGeneration++
        CameraLightMeter.reportManualLowLight(false)
        focusGeneration++
        focusScanToken++
        focusRestorePending = false
        mainHandler.removeCallbacksAndMessages(null)
        focusHandler.removeCallbacksAndMessages(null)
        try { provider?.unbindAll() } catch (_: Exception) {}
        try { analysisExec.shutdown() } catch (_: Exception) {}
        provider = null; camera = null; imageCapture = null
    }

    companion object {
        private const val TAG = "CameraXCapture"

        /**
         * Physical camera IDs (logical:physical tokens) only exist from API 28, where
         * [androidx.camera.camera2.interop.UseCaseCamera2Interop.physicalCameraId] becomes
         * available too. Older devices never provide one, so skipping the call keeps the legacy
         * path unchanged.
         */
        private fun Preview.Builder.applyPhysicalCameraId(id: String?) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && id != null) {
                camera2Interop { physicalCameraId = id }
            }
        }

        private fun ImageAnalysis.Builder.applyPhysicalCameraId(id: String?) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && id != null) {
                camera2Interop { physicalCameraId = id }
            }
        }

        private fun ImageCapture.Builder.applyPhysicalCameraId(id: String?) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && id != null) {
                camera2Interop { physicalCameraId = id }
            }
        }

        /** Give a full-res takePicture this long before falling back to the analysis frame. */
        private const val CAPTURE_TIMEOUT_MS = 6_000L
        /** Analysis-frame fallback is only served if the cached frame is at most this old. */
        private const val FRAME_FALLBACK_MAX_AGE_MS = 6_000L
        /** How often the analyzer refreshes the NV21 frame kept for the snapshot fallback. */
        private const val FRAME_CACHE_INTERVAL_MS = 1_000L
        /** Wait this long after a restore for the fresh session to deliver its first frame. */
        private const val FOCUS_RESTORE_FRAME_WAIT_MS = 2_000L
        /** A LEGACY one-shot AF scan must complete within this window. */
        private const val FOCUS_RESTORE_TIMEOUT_MS = 5_000L
        private const val FOCUS_RESTORE_RETRY_DELAY_MS = 700L
        private const val FOCUS_RESTORE_MAX_ATTEMPTS = 3
        /** Give continuous AF this long to settle and be frozen after a failed restore. */
        private const val FOCUS_FALLBACK_TIMEOUT_MS = 6_000L
        private const val FOCUS_FALLBACK_POLL_MS = 200L
    }
}
