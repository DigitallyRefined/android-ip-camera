package com.github.digitallyrefined.androidipcamera.helpers

import android.content.Context
import android.os.Build
import android.util.Log
import com.google.mediapipe.tasks.audio.audioclassifier.AudioClassifier
import com.google.mediapipe.tasks.audio.core.RunningMode
import com.google.mediapipe.tasks.components.containers.AudioData
import com.google.mediapipe.tasks.core.BaseOptions
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * MediaPipe YAMNet sound classifier over 0.96 s / 16 kHz mono windows. Annotate-only: any
 * failure (missing model, API, inference) simply produces no label and never blocks the RMS path.
 */
class SoundClassificationEngine(
    private val context: Context,
    private val modelFileProvider: () -> File?,
    private val listener: (label: String?, scorePercent: Float) -> Unit,
) : SoundClassifier {
    private val lock = Any()
    private var classifier: AudioClassifier? = null
    private val initStarted = AtomicBoolean(false)
    private var initFailed = false
    @Volatile private var closed = false
    private var lastWarnMs = 0L

    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "SoundClassification").apply { isDaemon = true }
    }
    private val classifying = AtomicBoolean(false)
    private var pending = ByteArray(0)

    override fun feed(pcm16: ByteArray, length: Int, sampleRateHz: Int) {
        if (closed || length < 2) return
        val channelCount = 1
        val bytesPerFrame = channelCount * 2
        val samples = (length / bytesPerFrame).coerceAtLeast(0)
        if (samples == 0) return
        val windowFrames = (WINDOW_SAMPLES.toLong() * sampleRateHz / TARGET_SAMPLE_RATE_HZ).toInt()
        val windowBytes = windowFrames * bytesPerFrame
        val aligned = if (length % bytesPerFrame == 0) length else length - (length % bytesPerFrame)
        val chunk = pcm16.copyOfRange(0, aligned)
        val window = synchronized(lock) {
            pending = pending + chunk
            when {
                pending.size < windowBytes -> null
                !classifying.compareAndSet(false, true) -> {
                    // Backpressure: keep only the newest window; inference never delays the detector.
                    pending = pending.copyOfRange(pending.size - windowBytes, pending.size)
                    null
                }
                else -> {
                    val out = pending.copyOf(windowBytes)
                    pending = pending.copyOfRange(windowBytes, pending.size)
                    out
                }
            }
        } ?: return
        worker.execute {
            try {
                classifyWindow(window, sampleRateHz)
            } finally {
                classifying.set(false)
            }
        }
    }

    override fun close() {
        closed = true
        synchronized(lock) { pending = ByteArray(0) }
        worker.execute {
            synchronized(lock) {
                classifier?.close()
                classifier = null
            }
        }
    }

    private fun classifyWindow(window: ByteArray, sampleRateHz: Int) {
        try {
            val classifier = classifierOrNull() ?: run {
                listener(null, 0f)
                return
            }
            val floats = toMonoFloat16k(window, sampleRateHz)
            val data = AudioData.create(FORMAT, floats.size)
            data.load(floats)
            val result = classifier.classify(data)
            val top = result.classificationResults()
                .firstOrNull()
                ?.classifications()
                ?.firstOrNull()
                ?.categories()
                ?.maxByOrNull { it.score() }
            val label = top?.let { YamnetLabels.labelFor(it.index()) ?: it.categoryName() }
            listener(label, (top?.score() ?: 0f) * 100f)
        } catch (e: Exception) {
            warnOnce("Sound classification window failed: ${e.message}")
            listener(null, 0f)
        }
    }

    private fun classifierOrNull(): AudioClassifier? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return null
        if (initFailed) return null
        synchronized(lock) { classifier?.let { return it } }
        if (!initStarted.compareAndSet(false, true)) return null
        val model = modelFileProvider() ?: run {
            warnOnce("Sound model not downloaded; sound events pass through unlabeled")
            initStarted.set(false)
            return null
        }
        return try {
            val options = AudioClassifier.AudioClassifierOptions.builder()
                .setBaseOptions(BaseOptions.builder().setModelAssetBuffer(readModelBuffer(model)).build())
                .setRunningMode(RunningMode.AUDIO_CLIPS)
                .build()
            val created = AudioClassifier.createFromOptions(context, options)
            synchronized(lock) { classifier = created }
            Log.i(TAG, "YAMNet classifier ready (${model.name})")
            created
        } catch (e: Throwable) {
            initFailed = true
            warnOnce("Sound classifier unavailable (${e.javaClass.simpleName}: ${e.message})")
            null
        }
    }

    private fun readModelBuffer(file: File): ByteBuffer {
        file.inputStream().use { input ->
            val buffer = ByteBuffer.allocateDirect(file.length().toInt())
            val channel = java.nio.channels.Channels.newChannel(input)
            while (buffer.hasRemaining()) {
                if (channel.read(buffer) == -1) break
            }
            if (buffer.hasRemaining()) throw IllegalStateException("model truncated")
            buffer.rewind()
            return buffer
        }
    }

    private fun warnOnce(message: String) {
        val now = System.currentTimeMillis()
        if (now - lastWarnMs < 60_000) return
        lastWarnMs = now
        Log.w(TAG, message)
    }

    companion object {
        private const val TAG = "SoundClassification"
        const val WINDOW_SAMPLES = 15_360
        const val TARGET_SAMPLE_RATE_HZ = 16_000

        private val FORMAT: AudioData.AudioDataFormat =
            AudioData.AudioDataFormat.builder()
                .setSampleRate(TARGET_SAMPLE_RATE_HZ.toFloat())
                .setNumOfChannels(1)
                .build()

        /** Linear resample of mono PCM16 to 16 kHz floats. */
        fun toMonoFloat16k(pcm16: ByteArray, sampleRateHz: Int, outSamples: Int = WINDOW_SAMPLES): FloatArray {
            val inSamples = pcm16.size / 2
            if (inSamples <= 0) return FloatArray(outSamples)
            val out = FloatArray(outSamples)
            val step = sampleRateHz.toDouble() / TARGET_SAMPLE_RATE_HZ
            for (i in 0 until outSamples) {
                val pos = i * step
                val i0 = pos.toInt().coerceIn(0, inSamples - 1)
                val i1 = (i0 + 1).coerceAtMost(inSamples - 1)
                val frac = (pos - i0).toFloat()
                val s0 = sampleAt(pcm16, i0)
                val s1 = sampleAt(pcm16, i1)
                out[i] = (s0 + (s1 - s0) * frac) / 32768f
            }
            return out
        }

        private fun sampleAt(pcm16: ByteArray, index: Int): Float {
            val i = index * 2
            if (i + 1 >= pcm16.size) return 0f
            val low = pcm16[i].toInt() and 0xFF
            val high = pcm16[i + 1].toInt()
            return (((high shl 8) or low).toShort()).toFloat()
        }
    }
}
