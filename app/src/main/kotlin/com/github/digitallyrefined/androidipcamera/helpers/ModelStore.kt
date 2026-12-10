package com.github.digitallyrefined.androidipcamera.helpers

import android.content.Context
import android.util.Log
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min

/** One downloadable model file. */
data class ModelSpec(
    val fileName: String,
    val url: String,
    val sha256: String,
    val bytes: Long,
    val label: String,
)

/**
 * On-demand model home: downloads a model once, verifies its SHA-256 and exact size, and keeps the
 * verified file in app-private no-backup storage. Models are not bundled in the APK.
 */
class ModelStore(
    context: Context,
    private val spec: ModelSpec,
    private val onState: (ModelState) -> Unit = {},
) {
    private val appContext = context.applicationContext
    private val dir = File(appContext.noBackupFilesDir, "models")
    private val file = File(dir, spec.fileName)
    private val partFile = File(dir, "${spec.fileName}.part")
    private val downloading = AtomicBoolean(false)
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ModelDownload-${spec.fileName}").apply { isDaemon = true }
    }

    @Volatile private var state: ModelState = ModelState.NotDownloaded(spec)
    val currentState: ModelState get() = state

    init {
        executor.execute {
            val ready = verifyInstalled()
            publish(if (ready != null) ModelState.Ready(spec, ready) else ModelState.NotDownloaded(spec))
        }
    }

    /** The verified model file, or null while missing/corrupt. */
    fun resolve(): File? = verifyInstalled()

    /** Start (or restart) the download. Idempotent while a download is in flight. */
    fun download() {
        if (!downloading.compareAndSet(false, true)) return
        publish(ModelState.Downloading(spec, -1f))
        executor.execute {
            try {
                downloadNow()
            } catch (e: Exception) {
                Log.w(TAG, "model download failed: ${e.message}")
                publish(ModelState.Failed(spec, e.message ?: "download failed"))
            } finally {
                downloading.set(false)
            }
        }
    }

    fun close() {
        executor.shutdownNow()
    }

    private fun downloadNow() {
        verifyInstalled()?.let {
            publish(ModelState.Ready(spec, it))
            return
        }
        dir.mkdirs()
        partFile.delete()
        val connection = (URL(spec.url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 30_000
            instanceFollowRedirects = true
            requestMethod = "GET"
        }
        try {
            val total = connection.contentLength.toLong().takeIf { it > 0 }
            connection.inputStream.buffered().use { input ->
                partFile.outputStream().buffered().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var readTotal = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        readTotal += read
                        if (total != null) {
                            publish(ModelState.Downloading(spec, (readTotal.toFloat() / total).coerceIn(0f, 1f)))
                        }
                    }
                }
            }
            val verdict = verifyDownloadedPart()
            if (verdict == null) {
                partFile.delete()
                publish(ModelState.Failed(spec, "integrity check failed"))
                return
            }
            file.delete()
            if (!partFile.renameTo(file)) {
                partFile.copyTo(file, overwrite = true)
                partFile.delete()
            }
            publish(ModelState.Ready(spec, file))
        } finally {
            connection.disconnect()
        }
    }

    private fun verifyInstalled(): File? {
        if (!file.isFile) return null
        if (file.length() != spec.bytes) {
            Log.w(TAG, "installed model has wrong size; quarantining")
            file.delete()
            return null
        }
        val digest = sha256(file)
        if (!digest.equals(spec.sha256, ignoreCase = true)) {
            Log.w(TAG, "installed model failed the SHA-256 check; quarantining")
            file.delete()
            return null
        }
        return file
    }

    private fun verifyDownloadedPart(): File? {
        if (!partFile.isFile) return null
        if (partFile.length() != spec.bytes) return null
        if (!sha256(partFile).equals(spec.sha256, ignoreCase = true)) return null
        return partFile
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun publish(next: ModelState) {
        state = next
        onState(next)
    }

    companion object {
        private const val TAG = "ModelStore"

        val OBJECT_DETECTION = ModelSpec(
            fileName = "lite-model_efficientdet_lite0_detection_metadata_1.tflite",
            url = "https://storage.googleapis.com/download.tensorflow.org/models/tflite/task_library/object_detection/android/" +
                "lite-model_efficientdet_lite0_detection_metadata_1.tflite",
            sha256 = "2e04c53bfeac0ac2a30c057c7e2a777594ce39baaac35a92f74fb1e8c4fc4e0b",
            bytes = 4_563_519L,
            label = "EfficientDet-Lite0",
        )

        val YAMNET = ModelSpec(
            fileName = "lite-model_yamnet_classification_tflite_1.tflite",
            url = "https://storage.googleapis.com/download.tensorflow.org/models/tflite/task_library/audio_classification/android/" +
                "lite-model_yamnet_classification_tflite_1.tflite",
            sha256 = "10c95ea3eb9a7bb4cb8bddf6feb023250381008177ac162ce169694d05c317de",
            bytes = 4_126_810L,
            label = "YAMNet",
        )
    }
}

sealed interface ModelState {
    val spec: ModelSpec

    data class NotDownloaded(override val spec: ModelSpec) : ModelState
    data class Downloading(override val spec: ModelSpec, val progress: Float) : ModelState
    data class Ready(override val spec: ModelSpec, val file: File) : ModelState
    data class Failed(override val spec: ModelSpec, val reason: String) : ModelState

    val statusName: String
        get() = when (this) {
            is NotDownloaded -> "not_downloaded"
            is Downloading -> "downloading"
            is Ready -> "ready"
            is Failed -> "failed"
        }
}

/** Cross-thread ML status for /info.json and the web UI. */
object MlDetectionState {
    @Volatile var objectModel: ModelState = ModelState.NotDownloaded(ModelStore.OBJECT_DETECTION)
    @Volatile var soundModel: ModelState = ModelState.NotDownloaded(ModelStore.YAMNET)
    @Volatile var lastLabels: List<String> = emptyList()
    @Volatile var lastSoundLabel: String? = null

    fun objectStatus(): String = objectModel.statusName
    fun objectProgress(): Float = (objectModel as? ModelState.Downloading)?.progress ?: -1f
    fun soundStatus(): String = soundModel.statusName
    fun soundProgress(): Float = (soundModel as? ModelState.Downloading)?.progress ?: -1f
}
