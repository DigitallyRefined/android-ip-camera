package com.github.digitallyrefined.androidipcamera.helpers

import android.content.Context
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.Size
import android.view.Surface
import androidx.camera.camera2.interop.camera2Interop
import androidx.camera.camera2.interop.toCameraSelector
import androidx.camera.core.AspectRatio
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.SessionConfig
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.extensions.ExtensionMode
import androidx.camera.extensions.ExtensionSessionConfig
import androidx.camera.extensions.ExtensionsManager
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** A night still plus the CameraX rotation needed to map it back to the sensor-space stream. */
data class NightStill(val jpeg: ByteArray, val rotationDegrees: Int = 0)

/**
 * Common interface for a still-only night session. Two implementations exist: CameraX for OEM
 * extension/scene modes, and a direct Camera2 session for manual long exposure (CameraX applies
 * capture-request options to its metering repeating request, which some HALs reject for long
 * exposures).
 */
interface NightStillCapture {
    val isReady: Boolean

    /** True when this session supplies a day-referenced preview/analysis sample for Camera AE. */
    val hasDayMetering: Boolean

    fun start(onReady: (Boolean) -> Unit)
    fun capture(onStill: (NightStill?) -> Unit)
    fun stop()

    /**
     * Drives the torch through this still session. `CameraManager.setTorchMode` is refused with
     * `CAMERA_IN_USE` while the still session holds the camera, so a lit torch during night mode
     * has to go through the session itself. Returns false when this capture cannot control it.
     */
    fun setTorch(on: Boolean): Boolean = false

    /** Last requested torch state for this still session. */
    fun getTorch(): Boolean = false
}

/**
 * A still-only camera session used while the web UI's Night mode checkbox is on.
 *
 * Video capture has no night mode: the camera pipelines that brighten dark scenes need to merge
 * several long exposures into one photo. This class therefore binds an [ImageCapture] use case (and
 * no analysis/preview use cases), asks the OEM Camera Extension for [ExtensionMode.NIGHT] when the
 * device has it, and falls back to the Camera2 night scene mode or the low-light AE boost. The
 * service repeatedly calls [capture] and pushes the JPEGs into the normal streaming encoders.
 */
class NightModeCapture(
    private val context: Context,
    private val owner: LifecycleOwner,
    private val front: Boolean,
    private val cameraId: String?,
    private val desired: Size,
    private val initialExposureMs: Long? = null,
    private val initialIso: Int? = null,
    private val onLog: (String) -> Unit = {},
) : NightStillCapture {
    private val main = ContextCompat.getMainExecutor(context)
    private val mainHandler = Handler(Looper.getMainLooper())
    // Shared across NightModeCapture instances: CameraX may deliver a still-capture result after
    // the session is stopped, and shutting this executor down then crashes the app with a
    // RejectedExecutionException from TakePictureRequest.onResult().
    private val captureExec = CAPTURE_EXECUTOR

    private var provider: ProcessCameraProvider? = null
    private var imageCapture: ImageCapture? = null
    private var boundCamera: Camera? = null
    @Volatile private var released = false
    @Volatile override var isReady = false
        private set
    @Volatile override var hasDayMetering = false
        private set
    @Volatile private var torchOn = false
    @Volatile private var manualExposureMs = 0L
    @Volatile private var manualIso = 0
    /** CameraX only supports one outstanding takePicture; a snapshot and the still loop can race. */
    private val captureInFlight = AtomicBoolean(false)
    @Volatile private var captureTimeout: Runnable? = null

    /** Binds the still session. [onReady] is called on the main thread once it can capture. */
    override fun start(onReady: (Boolean) -> Unit) {
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            if (released) return@addListener onReady(false)
            try {
                val p = future.get()
                provider = p
                val selector = cameraSelector()
                val mode = NightMode.captureMode(cameraManager(), cameraId)
                if (mode == NightMode.CaptureMode.EXTENSION) {
                    val extensionsFuture = ExtensionsManager.getInstanceAsync(context, p)
                    extensionsFuture.addListener({
                        if (released) return@addListener onReady(false)
                        val extensions = try {
                            extensionsFuture.get()
                        } catch (e: Exception) {
                            Log.w(TAG, "ExtensionsManager failed: ${e.message}")
                            null
                        }
                        if (extensions != null && extensions.isExtensionAvailable(selector, ExtensionMode.NIGHT)) {
                            try {
                                bind(p, selector, NightMode.CaptureMode.EXTENSION, onReady, extensions)
                                return@addListener
                            } catch (e: Exception) {
                                Log.w(TAG, "Night extension bind failed: ${e.message}")
                            }
                        }
                        bindFallback(p, selector, onReady)
                    }, main)
                } else {
                    bindWithMode(p, selector, mode, onReady)
                }
            } catch (e: Exception) {
                Log.e(TAG, "start: ${e.message}")
                onReady(false)
            }
        }, main)
    }

    /*
     * Requests one still. [onStill] is called exactly once, possibly with null.
     */
    override fun capture(onStill: (NightStill?) -> Unit) {
        val ic = imageCapture
        if (ic == null || released || !isReady) {
            onStill(null)
            return
        }
        if (!captureInFlight.compareAndSet(false, true)) {
            // The still loop and /video/snapshot can both ask while a capture is running.
            Log.w(TAG, "capture skipped: previous capture still in flight")
            onStill(null)
            return
        }
        val done = AtomicBoolean(false)
        fun finish(result: NightStill?) {
            if (!done.compareAndSet(false, true)) return
            // A successful capture used to leave its 15 s watchdog queued; it fired later and
            // logged "capture timed out" even though the JPEG had already been delivered.
            captureTimeout?.let { mainHandler.removeCallbacks(it) }
            captureTimeout = null
            captureInFlight.set(false)
            onStill(result)
        }
        val timeout = Runnable {
            Log.w(TAG, "capture timed out")
            finish(null)
        }
        captureTimeout = timeout
        mainHandler.postDelayed(timeout, CAPTURE_TIMEOUT_MS)
        try {
            ic.takePicture(captureExec, object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureSuccess(image: ImageProxy) {
                    val rotation = image.imageInfo.rotationDegrees
                    val bytes = try {
                        val buffer = image.planes[0].buffer
                        ByteArray(buffer.remaining()).also { buffer.get(it) }
                    } catch (e: Exception) {
                        Log.e(TAG, "read jpeg: ${e.message}")
                        null
                    } finally {
                        image.close()
                    }
                    finish(bytes?.let { NightStill(it, rotation) })
                }

                override fun onError(exception: ImageCaptureException) {
                    Log.w(TAG, "capture failed: ${exception.message}")
                    finish(null)
                }
            })
        } catch (e: Exception) {
            Log.e(TAG, "takePicture: ${e.message}")
            finish(null)
        }
    }

    override fun stop() {
        released = true
        isReady = false
        hasDayMetering = false
        imageCapture = null
        captureTimeout = null
        captureInFlight.set(false)
        if (torchOn) {
            try { boundCamera?.cameraControl?.enableTorch(false) } catch (_: Exception) {}
            torchOn = false
        }
        boundCamera = null
        try { mainHandler.removeCallbacksAndMessages(null) } catch (_: Exception) {}
        try { provider?.unbindAll() } catch (_: Exception) {}
        provider = null
    }

    override fun setTorch(on: Boolean): Boolean {
        val camera = boundCamera ?: return false
        if (on && !camera.cameraInfo.hasFlashUnit()) return false
        return try {
            camera.cameraControl.enableTorch(on)
            torchOn = on
            true
        } catch (e: Exception) {
            Log.w(TAG, "enableTorch($on): ${e.message}")
            false
        }
    }

    override fun getTorch(): Boolean = torchOn

    private fun cameraManager(): CameraManager =
        context.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    private fun cameraSelector(): CameraSelector {
        val logicalId = NightMode.resolveLogicalId(cameraManager(), cameraId)
        return logicalId?.toCameraSelector()
            ?: if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
    }

    private fun bindFallback(
        p: ProcessCameraProvider,
        selector: CameraSelector,
        onReady: (Boolean) -> Unit,
    ) {
        val cm = cameraManager()
        val logicalId = NightMode.resolveLogicalId(cm, cameraId)
        val ch = NightMode.characteristics(cm, cameraId, logicalId)
        val logicalCh = try {
            logicalId?.let { cm.getCameraCharacteristics(it) }
        } catch (_: Exception) {
            null
        }
        val fallback = when {
            NightMode.manualExposure(cm, cameraId) != null -> NightMode.CaptureMode.MANUAL
            NightMode.sceneModeSupported(ch) || NightMode.sceneModeSupported(logicalCh) ->
                NightMode.CaptureMode.SCENE
            NightMode.lowLightBoostSupported(ch) || NightMode.lowLightBoostSupported(logicalCh) ->
                NightMode.CaptureMode.LOW_LIGHT_BOOST
            else -> NightMode.CaptureMode.NONE
        }
        bindWithMode(p, selector, fallback, onReady)
    }

    private fun bindWithMode(
        p: ProcessCameraProvider,
        selector: CameraSelector,
        mode: NightMode.CaptureMode,
        onReady: (Boolean) -> Unit,
    ) {
        if (mode == NightMode.CaptureMode.NONE) {
            onLog("Night mode is not available on this camera")
            onReady(false)
            return
        }
        if (mode == NightMode.CaptureMode.MANUAL) {
            val manual = NightMode.manualExposure(cameraManager(), cameraId)
            if (manual == null) {
                bindFallback(p, selector, onReady)
                return
            }
            manualExposureMs = if (manualExposureMs > 0) {
                manualExposureMs.coerceIn(manual.minExposureMs, manual.maxExposureMs)
            } else {
                (initialExposureMs ?: manual.defaultExposureMs)
                    .coerceIn(manual.minExposureMs, manual.maxExposureMs)
            }
            manualIso = if (manualIso > 0) {
                manualIso.coerceIn(manual.minIso, manual.maxIso)
            } else {
                (initialIso ?: manual.defaultIso)
                    .coerceIn(manual.minIso, manual.maxIso)
            }
        }
        bind(p, selector, mode, onReady)
    }

    @Suppress("InlinedApi")
    private fun bind(
        p: ProcessCameraProvider,
        selector: CameraSelector,
        mode: NightMode.CaptureMode,
        onReady: (Boolean) -> Unit,
        extensionsManager: ExtensionsManager? = null,
    ) {
        if (released) return onReady(false)
        try {
            val builder = ImageCapture.Builder()
                // Night mode benefits from the highest-quality still pipeline rather than the
                // low-latency video snapshot path used by the regular streaming session.
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                // CameraX defaults to AUTO flash, which adds an AE pre-capture task and can
                // override manual exposure. Night mode must never fire the flash.
                .setFlashMode(ImageCapture.FLASH_MODE_OFF)
                .setTargetRotation(Surface.ROTATION_0)
                .setResolutionSelector(resolutionSelector())
            when (mode) {
                NightMode.CaptureMode.EXTENSION -> Unit // the extension selector enables the pipeline
                NightMode.CaptureMode.MANUAL -> {
                    // Manual long exposure: the HAL must be told auto-exposure is off, otherwise it
                    // ignores SENSOR_EXPOSURE_TIME/SENSOR_SENSITIVITY. SENSOR_FRAME_DURATION has to
                    // cover the exposure too or frame-rate limits clip it back to video speed.
                    val exposureNs = manualExposureMs * 1_000_000L
                    builder.camera2Interop {
                        setStillCaptureRequestOption(
                            CaptureRequest.CONTROL_AE_MODE,
                            CameraMetadata.CONTROL_AE_MODE_OFF,
                        )
                        setStillCaptureRequestOption(
                            CaptureRequest.SENSOR_EXPOSURE_TIME,
                            exposureNs,
                        )
                        setStillCaptureRequestOption(
                            CaptureRequest.SENSOR_SENSITIVITY,
                            manualIso,
                        )
                        setStillCaptureRequestOption(
                            CaptureRequest.SENSOR_FRAME_DURATION,
                            frameDurationNs(exposureNs),
                        )
                        setStillCaptureRequestOption(
                            CaptureRequest.FLASH_MODE,
                            CameraMetadata.FLASH_MODE_OFF,
                        )
                    }
                }
                NightMode.CaptureMode.SCENE -> {
                    builder.camera2Interop {
                        setStillCaptureRequestOption(
                            CaptureRequest.CONTROL_MODE,
                            CameraMetadata.CONTROL_MODE_USE_SCENE_MODE,
                        )
                        setStillCaptureRequestOption(
                            CaptureRequest.CONTROL_SCENE_MODE,
                            CameraMetadata.CONTROL_SCENE_MODE_NIGHT,
                        )
                        setStillCaptureRequestOption(
                            CaptureRequest.FLASH_MODE,
                            CameraMetadata.FLASH_MODE_OFF,
                        )
                    }
                }
                NightMode.CaptureMode.LOW_LIGHT_BOOST -> {
                    builder.camera2Interop {
                        setStillCaptureRequestOption(
                            CaptureRequest.CONTROL_AE_MODE,
                            CameraMetadata.CONTROL_AE_MODE_ON_LOW_LIGHT_BOOST_BRIGHTNESS_PRIORITY,
                        )
                    }
                }
                NightMode.CaptureMode.NONE -> {
                    onReady(false)
                    return
                }
            }
            val ic = builder.build()
            // Extension sessions are night-processed end to end, so they have no trustworthy
            // day-referenced stream to meter. Scene/low-light sessions can keep a normal AE
            // analysis use case alongside the still capture.
            val analysis = if (mode != NightMode.CaptureMode.EXTENSION) buildAnalysis() else null
            val analysisSession = analysis?.let {
                SessionConfig.Builder(ic, it)
                    .camera2Interop {
                        repeatingCaptureCallback = analysisCaptureCallback(sensorIsoMax())
                    }
                    .build()
            }
            p.unbindAll()
            if (mode == NightMode.CaptureMode.EXTENSION && extensionsManager != null) {
                val extensionConfig = ExtensionSessionConfig.Builder(ExtensionMode.NIGHT, extensionsManager)
                    .addUseCase(ic)
                    .build()
                boundCamera = p.bindToLifecycle(owner, selector, extensionConfig)
                hasDayMetering = false
            } else if (analysis != null && analysisSession != null) {
                try {
                    boundCamera = p.bindToLifecycle(owner, selector, analysisSession)
                    hasDayMetering = true
                } catch (e: Exception) {
                    Log.w(TAG, "ImageAnalysis metering unavailable, using stills only: ${e.message}")
                    try { analysis.clearAnalyzer() } catch (_: Exception) {}
                    p.unbindAll()
                    boundCamera = p.bindToLifecycle(owner, selector, ic)
                    hasDayMetering = false
                }
            } else {
                boundCamera = p.bindToLifecycle(owner, selector, ic)
                hasDayMetering = false
            }
            imageCapture = ic
            isReady = true
            Log.i(TAG, "night still session ready mode=$mode metering=$hasDayMetering ${desired.width}x${desired.height} exposure=${manualExposureMs}ms iso=$manualIso")
            onReady(true)
        } catch (e: Exception) {
            Log.e(TAG, "bind $mode failed: ${e.message}")
            onLog("Night mode could not start: ${e.message}")
            imageCapture = null
            hasDayMetering = false
            isReady = false
            onReady(false)
        }
    }

    private fun buildAnalysis(): ImageAnalysis {
        val builder = ImageAnalysis.Builder()
            .setTargetRotation(Surface.ROTATION_0)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
        return builder.build().also { analysis ->
            analysis.setAnalyzer(ANALYSIS_EXECUTOR) { image ->
                try {
                    CameraLightMeter.reportYuvLuma(
                        image,
                        source = CameraLightMeter.Source.NIGHT_ANALYSIS,
                    )
                } finally {
                    image.close()
                }
            }
        }
    }

    private fun analysisCaptureCallback(isoMax: Int?): CameraCaptureSession.CaptureCallback =
        object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(
                session: CameraCaptureSession,
                request: CaptureRequest,
                result: android.hardware.camera2.TotalCaptureResult,
            ) {
                CameraLightMeter.reportAe(
                    result.get(android.hardware.camera2.CaptureResult.SENSOR_SENSITIVITY),
                    isoMax,
                    result.get(android.hardware.camera2.CaptureResult.SENSOR_EXPOSURE_TIME),
                    result.get(android.hardware.camera2.CaptureResult.SENSOR_FRAME_DURATION),
                    source = CameraLightMeter.Source.NIGHT_ANALYSIS,
                )
            }
        }

    private fun sensorIsoMax(): Int? = try {
        val cm = cameraManager()
        val logicalId = NightMode.resolveLogicalId(cm, cameraId)
        NightMode.characteristics(cm, cameraId, logicalId)
            ?.get(android.hardware.camera2.CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            ?.upper
    } catch (_: Exception) {
        null
    }

    private fun frameDurationNs(exposureNs: Long): Long =
        maxOf(exposureNs, 33_333_333L)

    private fun resolutionSelector(): ResolutionSelector {
        val ratio = if (desired.width.toDouble() / desired.height >= 1.5) {
            AspectRatio.RATIO_16_9
        } else {
            AspectRatio.RATIO_4_3
        }
        return ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy(ratio, AspectRatioStrategy.FALLBACK_RULE_AUTO))
            .setResolutionStrategy(
                ResolutionStrategy(desired, ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)
            )
            .setAllowedResolutionMode(ResolutionSelector.PREFER_HIGHER_RESOLUTION_OVER_CAPTURE_RATE)
            .build()
    }

    private companion object {
        private const val TAG = "NightModeCapture"

        /** A night exposure merges several frames, so give it much longer than a video snapshot. */
        private const val CAPTURE_TIMEOUT_MS = 15_000L

        /** Never shut down: CameraX can deliver a pending result after the session is released. */
        private val CAPTURE_EXECUTOR = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "NightModeCapture").apply { isDaemon = true }
        }

        /** Analysis frames run off the main thread; never shut down for the same reason. */
        private val ANALYSIS_EXECUTOR = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "NightModeAnalysis").apply { isDaemon = true }
        }
    }
}
