package com.github.digitallyrefined.androidipcamera.helpers

import android.util.Log
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * LiteRT YAMNet sound classifier over 0.975 s / 16 kHz mono windows. Annotate-only: any failure
 * (missing model, API, inference) simply produces no label and never blocks the RMS path.
 */
class SoundClassificationEngine(
    private val modelFileProvider: () -> File?,
    private val listener: (label: String?, scorePercent: Float) -> Unit,
) : SoundClassifier {
    private class Session(
        val interpreter: Interpreter,
        val input: ByteBuffer,
        val output: ByteBuffer,
    )

    private val lock = Any()
    private var session: Session? = null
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
                session?.interpreter?.close()
                session = null
            }
        }
    }

    private fun classifyWindow(window: ByteArray, sampleRateHz: Int) {
        try {
            val session = sessionOrNull() ?: run {
                listener(null, 0f)
                return
            }
            val floats = toMonoFloat16k(window, sampleRateHz)
            session.input.rewind()
            session.input.asFloatBuffer().put(floats)
            session.input.rewind()
            session.output.rewind()
            session.interpreter.run(session.input, session.output)
            session.output.rewind()

            val scores = FloatArray(OUTPUT_CLASSES)
            session.output.asFloatBuffer().get(scores)
            var bestIndex = -1
            var bestScore = 0f
            for (i in scores.indices) {
                if (scores[i] > bestScore) {
                    bestScore = scores[i]
                    bestIndex = i
                }
            }
            val label = if (bestIndex >= 0) YamnetLabels.labelFor(bestIndex) else null
            listener(label, bestScore * 100f)
        } catch (e: Exception) {
            warnOnce("Sound classification window failed: ${e.message}")
            listener(null, 0f)
        }
    }

    private fun sessionOrNull(): Session? {
        if (initFailed) return null
        synchronized(lock) { session?.let { return it } }
        if (!initStarted.compareAndSet(false, true)) return null
        val model = modelFileProvider() ?: run {
            warnOnce("Sound model not downloaded; sound events pass through unlabeled")
            initStarted.set(false)
            return null
        }
        var interpreter: Interpreter? = null
        return try {
            val createdInterpreter = Interpreter(
                model,
                Interpreter.Options()
                    .setNumThreads(1)
                    .setUseXNNPACK(true),
            )
            interpreter = createdInterpreter
            createdInterpreter.allocateTensors()

            val inputTensor = createdInterpreter.getInputTensor(0)
            require(inputTensor.dataType() == DataType.FLOAT32) {
                "unexpected sound input type ${inputTensor.dataType()}"
            }
            require(inputTensor.shape().contentEquals(INPUT_SHAPE)) {
                "unexpected sound input shape ${inputTensor.shape().contentToString()}"
            }
            val outputTensor = createdInterpreter.getOutputTensor(0)
            require(outputTensor.dataType() == DataType.FLOAT32) {
                "unexpected sound output type ${outputTensor.dataType()}"
            }
            require(outputTensor.shape().contentEquals(OUTPUT_SHAPE)) {
                "unexpected sound output shape ${outputTensor.shape().contentToString()}"
            }

            val input = ByteBuffer.allocateDirect(inputTensor.numBytes())
                .order(ByteOrder.nativeOrder())
            val output = ByteBuffer.allocateDirect(outputTensor.numBytes())
                .order(ByteOrder.nativeOrder())
            val created = Session(createdInterpreter, input, output)
            synchronized(lock) { session = created }
            Log.i(TAG, "LiteRT YAMNet classifier ready (${model.name})")
            created
        } catch (e: Throwable) {
            interpreter?.close()
            initFailed = true
            warnOnce("Sound classifier unavailable (${e.javaClass.simpleName}: ${e.message})")
            null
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
        const val WINDOW_SAMPLES = 15_600
        const val TARGET_SAMPLE_RATE_HZ = 16_000
        private const val OUTPUT_CLASSES = 521

        private val INPUT_SHAPE = intArrayOf(WINDOW_SAMPLES)
        private val OUTPUT_SHAPE = intArrayOf(1, OUTPUT_CLASSES)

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
