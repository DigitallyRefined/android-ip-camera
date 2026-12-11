package com.github.digitallyrefined.androidipcamera.helpers

import android.util.Log
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetector
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.android.gms.tasks.Tasks
import java.util.concurrent.TimeUnit

/** Detects face presence on-device; it does not identify or retain faces. */
class FacePresenceDetectionEngine {
    sealed interface Classification {
        data class Success(val present: Boolean) : Classification
        data object Unavailable : Classification
    }

    private val lock = Any()
    private val detectorOptions = FaceDetectorOptions.Builder()
        .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
        .build()
    private var detector: FaceDetector? = null
    @Volatile private var closed = false
    private var lastWarnMs = 0L

    fun classify(frame: AnalysisFrame): Classification {
        if (closed) return Classification.Unavailable
        val bitmap = try {
            decodeScaledAnalysisFrame(frame)
        } catch (e: Exception) {
            warnOnce("Frame decode failed: ${e.message}")
            return Classification.Unavailable
        } ?: return Classification.Unavailable

        return try {
            val faceDetector = detectorOrNull() ?: return Classification.Unavailable
            val faces = Tasks.await(
                faceDetector.process(InputImage.fromBitmap(bitmap, 0)),
                INFERENCE_TIMEOUT_SECONDS,
                TimeUnit.SECONDS,
            )
            Classification.Success(faces.isNotEmpty())
        } catch (e: Exception) {
            warnOnce("Face detection unavailable: ${e.message}")
            Classification.Unavailable
        } finally {
            bitmap.recycle()
        }
    }

    fun close() {
        closed = true
        synchronized(lock) {
            detector?.close()
            detector = null
        }
    }

    private fun detectorOrNull(): FaceDetector? = synchronized(lock) {
        if (closed) return@synchronized null
        detector?.let { return@synchronized it }
        try {
            FaceDetection.getClient(detectorOptions).also { detector = it }
        } catch (e: Exception) {
            warnOnce("Face detector initialization failed: ${e.message}")
            null
        }
    }

    private fun warnOnce(message: String) {
        val now = System.currentTimeMillis()
        if (now - lastWarnMs < 60_000) return
        lastWarnMs = now
        Log.w(TAG, message)
    }

    private companion object {
        const val TAG = "FacePresence"
        const val INFERENCE_TIMEOUT_SECONDS = 5L
    }
}
