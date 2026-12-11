package com.github.digitallyrefined.androidipcamera.helpers

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.YuvImage
import android.util.Log
import androidx.core.graphics.createBitmap
import androidx.preference.PreferenceManager
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min
import kotlin.math.roundToInt

/** One camera frame retained for object detection (NV21 or a still JPEG). */
class AnalysisFrame(
    val nv21: ByteArray? = null,
    val width: Int,
    val height: Int,
    val jpeg: ByteArray? = null,
)

/**
 * Independent notification switches: raw motion plus one switch per object class. The switches
 * only decide which detections notify; the global Notify on event switch still gates delivery.
 * Raw motion alerts are on by default; the object classes are opt-in.
 */
data class MlNotificationConfig(
    val motion: Boolean = true,
    val people: Boolean = false,
    val animals: Boolean = false,
    val vehicles: Boolean = false,
) {
    /** True when any object class has notifications enabled (so the model must run). */
    val classNotifications: Boolean get() = people || animals || vehicles

    /** Classes whose detections notify, in stable COCO order. */
    val allowList: List<String>
        get() = DetectionClassPolicy.allowList(people, animals, vehicles)

    fun classLabels(
        detections: List<DetectionClassPolicy.Detection>,
        minScorePercent: Int,
    ): List<String> = DetectionClassPolicy.filter(detections, minScorePercent, allowList)
}

/** Persisted ML object-detection settings. */
object MlDetectionSettings {
    /** "Notify on motion": raw motion notifications, no object detection required. */
    const val PREF_NOTIFY_MOTION = "ml_detection_enabled"

    /** Legacy name for [PREF_NOTIFY_MOTION]; kept so existing settings keep working. */
    const val PREF_ENABLED = PREF_NOTIFY_MOTION

    const val PREF_CONFIDENCE = "ml_confidence"
    const val PREF_PEOPLE = "ml_people"
    const val PREF_ANIMALS = "ml_animals"
    const val PREF_VEHICLES = "ml_vehicles"

    const val DEFAULT_CONFIDENCE = 50

    fun notifyMotion(prefs: SharedPreferences): Boolean =
        prefs.getBoolean(PREF_NOTIFY_MOTION, true)

    fun confidence(prefs: SharedPreferences): Int =
        (prefs.getString(PREF_CONFIDENCE, DEFAULT_CONFIDENCE.toString())?.toIntOrNull()
            ?: DEFAULT_CONFIDENCE).coerceIn(0, 100)

    fun people(prefs: SharedPreferences): Boolean = prefs.getBoolean(PREF_PEOPLE, false)
    fun animals(prefs: SharedPreferences): Boolean = prefs.getBoolean(PREF_ANIMALS, false)
    fun vehicles(prefs: SharedPreferences): Boolean = prefs.getBoolean(PREF_VEHICLES, false)

    fun notifications(prefs: SharedPreferences): MlNotificationConfig = MlNotificationConfig(
        motion = notifyMotion(prefs),
        people = people(prefs),
        animals = animals(prefs),
        vehicles = vehicles(prefs),
    )

    fun needsObjectDetection(prefs: SharedPreferences): Boolean =
        notifications(prefs).classNotifications

    fun needsObjectDetection(context: Context): Boolean = needsObjectDetection(prefs(context))

    private fun prefs(context: Context): SharedPreferences =
        PreferenceManager.getDefaultSharedPreferences(context)
}

/** The COCO class allow-list behind the ML gate. */
object DetectionClassPolicy {
    private val PERSON_CLASSES = listOf("person")
    private val PET_CLASSES = listOf("cat", "dog", "bird", "horse", "sheep", "cow")
    private val VEHICLE_CLASSES = listOf("bicycle", "car", "motorcycle", "bus", "truck")

    val ALLOWED_CLASSES: List<String> = PERSON_CLASSES + PET_CLASSES + VEHICLE_CLASSES

    fun allowList(includePeople: Boolean, includeAnimals: Boolean, includeVehicles: Boolean): List<String> =
        ALLOWED_CLASSES.filter { label ->
            when {
                label in PERSON_CLASSES -> includePeople
                label in PET_CLASSES -> includeAnimals
                else -> includeVehicles
            }
        }

    /** Maps a COCO label to the coarse event category used by recording triggers and filenames. */
    fun categoryFor(label: String): RecordingEventCategory? {
        val key = label.lowercase()
        return when {
            key in PERSON_CLASSES -> RecordingEventCategory.PERSON
            key in PET_CLASSES -> RecordingEventCategory.ANIMAL
            key in VEHICLE_CLASSES -> RecordingEventCategory.VEHICLE
            else -> null
        }
    }

    /** The detector classes needed for the selected event categories. */
    fun classesFor(categories: Set<RecordingEventCategory>): List<String> =
        ALLOWED_CLASSES.filter { categoryFor(it) in categories }

    data class Detection(val label: String, val score: Float)

    fun filter(
        detections: List<Detection>,
        minScorePercent: Int,
        allowedClasses: List<String> = ALLOWED_CLASSES,
    ): List<String> {
        val minScore = minScorePercent / 100f
        return allowedClasses.mapNotNull { allowed ->
            detections
                .filter { it.label.lowercase() == allowed && it.score >= minScore }
                .maxByOrNull { it.score }
        }.map { it.label }
    }
}

/**
 * LiteRT EfficientDet-Lite0 object detector. Runs on a caller-owned worker; a missing model,
 * a broken init or an inference error is reported as [Classification.Unavailable] so the caller
 * can fail open and never lose an alert.
 */
class ObjectDetectionEngine(
    private val modelFileProvider: () -> File?,
) {
    sealed interface Classification {
        data class Success(val detections: List<DetectionClassPolicy.Detection>) : Classification
        data object Unavailable : Classification
    }

    private class Session(
        val interpreter: Interpreter,
        val input: ByteBuffer,
        val outputs: Map<Int, ByteBuffer>,
        val countIndex: Int,
        val scoresIndex: Int,
        val classesIndex: Int,
    )

    private val lock = Any()
    private val initStarted = AtomicBoolean(false)
    private var session: Session? = null
    private var initFailed = false
    @Volatile private var closed = false
    private var lastWarnMs = 0L

    fun classify(frame: AnalysisFrame): Classification {
        if (closed) return Classification.Unavailable
        val session = sessionOrNull() ?: return Classification.Unavailable
        val source = try {
            decodeScaled(frame)
        } catch (e: Exception) {
            warnOnce("Frame decode failed: ${e.message}")
            return Classification.Unavailable
        } ?: return Classification.Unavailable
        val bitmap = try {
            letterbox(source, INPUT_SIZE)
        } catch (e: Exception) {
            source.recycle()
            warnOnce("Frame resize failed: ${e.message}")
            return Classification.Unavailable
        }
        return try {
            fillInput(session.input, bitmap)
            session.input.rewind()
            session.outputs.values.forEach { it.rewind() }
            session.interpreter.runForMultipleInputsOutputs(
                arrayOf<Any>(session.input),
                session.outputs,
            )
            decodeDetections(session)
        } catch (e: Exception) {
            warnOnce("Inference failed: ${e.message}")
            Classification.Unavailable
        } finally {
            bitmap.recycle()
            source.recycle()
        }
    }

    fun close() {
        closed = true
        synchronized(lock) {
            session?.interpreter?.close()
            session = null
        }
    }

    private fun sessionOrNull(): Session? {
        if (initFailed) return null
        synchronized(lock) { session?.let { return it } }
        if (!initStarted.compareAndSet(false, true)) return null
        val model = modelFileProvider() ?: run {
            warnOnce("Detection model not downloaded yet; ML gate passes events through")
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
            require(inputTensor.dataType() == DataType.UINT8) {
                "unexpected object-detection input type ${inputTensor.dataType()}"
            }
            require(inputTensor.shape().contentEquals(INPUT_SHAPE)) {
                "unexpected object-detection input shape ${inputTensor.shape().contentToString()}"
            }

            var countIndex = -1
            var scoresIndex = -1
            var classesIndex = -1
            val outputs = LinkedHashMap<Int, ByteBuffer>()
            for (i in 0 until createdInterpreter.getOutputTensorCount()) {
                val tensor = createdInterpreter.getOutputTensor(i)
                require(tensor.dataType() == DataType.FLOAT32) {
                    "unexpected object-detection output type ${tensor.dataType()} for ${tensor.name()}"
                }
                val bytes = tensorBytes(tensor.numBytes(), tensor.shape(), tensor.dataType())
                outputs[i] = ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder())
                when {
                    tensor.name().endsWith(":0") -> countIndex = i
                    tensor.name().endsWith(":1") -> scoresIndex = i
                    tensor.name().endsWith(":2") -> classesIndex = i
                }
            }
            // The EfficientDet graph emits [boxes, classes, scores, count] in this order.
            if (countIndex < 0 || scoresIndex < 0 || classesIndex < 0) {
                require(outputs.size >= 4) { "unexpected object-detection outputs" }
                countIndex = 3
                scoresIndex = 2
                classesIndex = 1
            }

            val input = ByteBuffer.allocateDirect(inputTensor.numBytes())
                .order(ByteOrder.nativeOrder())
            val created = Session(createdInterpreter, input, outputs, countIndex, scoresIndex, classesIndex)
            synchronized(lock) { session = created }
            Log.i(TAG, "LiteRT object detector ready (${model.name})")
            created
        } catch (e: Throwable) {
            interpreter?.close()
            initFailed = true
            warnOnce("Object detector unavailable (${e.javaClass.simpleName}: ${e.message}); gate disabled", e)
            null
        }
    }

    private fun decodeDetections(session: Session): Classification {
        val scores = readFloats(session.outputs[session.scoresIndex]!!)
        val classes = readFloats(session.outputs[session.classesIndex]!!)
        val detected = readFloat(session.outputs[session.countIndex]!!, 0)
            .toInt()
            .coerceIn(0, min(scores.size, classes.size))
        val detections = ArrayList<DetectionClassPolicy.Detection>(detected)
        for (i in 0 until detected) {
            val label = CocoLabels.labelFor(classes[i].toInt()) ?: continue
            val score = scores[i]
            if (score > 0f) {
                detections += DetectionClassPolicy.Detection(label = label, score = score)
            }
        }
        return Classification.Success(detections)
    }

    private fun fillInput(buffer: ByteBuffer, bitmap: Bitmap) {
        val pixels = IntArray(INPUT_SIZE * INPUT_SIZE)
        bitmap.getPixels(pixels, 0, INPUT_SIZE, 0, 0, INPUT_SIZE, INPUT_SIZE)
        buffer.rewind()
        for (pixel in pixels) {
            buffer.put(((pixel shr 16) and 0xFF).toByte())
            buffer.put(((pixel shr 8) and 0xFF).toByte())
            buffer.put((pixel and 0xFF).toByte())
        }
        buffer.rewind()
    }

    /**
     * Fit the frame into the model input without stretching it, padding the unused area with
     * black. This mirrors the aspect-preserving preprocessing used by the TFLite task examples.
     */
    private fun letterbox(source: Bitmap, size: Int): Bitmap {
        val output = createBitmap(size, size)
        val canvas = Canvas(output)
        canvas.drawColor(Color.BLACK)
        val scale = min(size.toFloat() / source.width, size.toFloat() / source.height)
        val width = (source.width * scale).roundToInt().coerceAtLeast(1)
        val height = (source.height * scale).roundToInt().coerceAtLeast(1)
        val left = (size - width) / 2
        val top = (size - height) / 2
        canvas.drawBitmap(
            source,
            null,
            Rect(left, top, left + width, top + height),
            Paint(Paint.FILTER_BITMAP_FLAG),
        )
        return output
    }

    internal fun decodeScaled(frame: AnalysisFrame): Bitmap? {
        val bytes = frame.jpeg ?: run {
            val nv21 = frame.nv21 ?: return null
            val yuv = YuvImage(nv21, ImageFormat.NV21, frame.width, frame.height, null)
            val jpeg = ByteArrayOutputStream()
            yuv.compressToJpeg(Rect(0, 0, frame.width, frame.height), 85, jpeg)
            jpeg.toByteArray()
        }
        val options = BitmapFactory.Options().apply {
            var sample = 1
            while (frame.width / sample > 640 || frame.height / sample > 640) sample *= 2
            inSampleSize = sample
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    }

    private fun readFloat(buffer: ByteBuffer, index: Int): Float {
        buffer.rewind()
        return buffer.asFloatBuffer().get(index)
    }

    private fun readFloats(buffer: ByteBuffer): FloatArray {
        buffer.rewind()
        val floats = buffer.asFloatBuffer()
        val values = FloatArray(floats.remaining())
        floats.get(values)
        return values
    }

    private fun tensorBytes(numBytes: Int, shape: IntArray, type: DataType): Int {
        if (numBytes > 0) return numBytes
        val elements = shape.fold(1) { total, dimension -> total * dimension }
        return elements * type.byteSize()
    }

    private fun warnOnce(message: String, error: Throwable? = null) {
        val now = System.currentTimeMillis()
        if (now - lastWarnMs < 60_000) return
        lastWarnMs = now
        if (error != null) Log.w(TAG, message, error) else Log.w(TAG, message)
    }

    companion object {
        private const val TAG = "ObjectDetection"
        private const val INPUT_SIZE = 320
        private val INPUT_SHAPE = intArrayOf(1, INPUT_SIZE, INPUT_SIZE, 3)
    }
}
