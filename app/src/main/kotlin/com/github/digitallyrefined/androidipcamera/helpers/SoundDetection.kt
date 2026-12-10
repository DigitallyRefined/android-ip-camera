package com.github.digitallyrefined.androidipcamera.helpers

import android.content.Context
import android.content.SharedPreferences
import androidx.preference.PreferenceManager
import kotlin.math.max
import kotlin.math.sqrt

/** The seam behind sound classification: the PCM tap and the label it last produced. */
interface SoundClassifier {
    fun feed(pcm16: ByteArray, length: Int, sampleRateHz: Int)
    fun close()
}

/** Persisted sound-detection settings. */
object SoundDetectionSettings {
    const val PREF_ENABLED = "sound_detection_enabled"
    const val PREF_THRESHOLD = "sound_threshold"
    const val PREF_ADAPTIVE = "sound_adaptive_floor"
    const val PREF_COOLDOWN = "sound_cooldown_seconds"
    const val PREF_CLASSIFY = "sound_classification_enabled"
    const val PREF_CONFIDENCE = "sound_confidence"

    const val DEFAULT_THRESHOLD = 30
    const val DEFAULT_COOLDOWN = 60
    const val DEFAULT_CONFIDENCE = 50

    fun enabled(prefs: SharedPreferences): Boolean = prefs.getBoolean(PREF_ENABLED, false)

    fun threshold(prefs: SharedPreferences): Int =
        (prefs.getString(PREF_THRESHOLD, DEFAULT_THRESHOLD.toString())?.toIntOrNull()
            ?: DEFAULT_THRESHOLD).coerceIn(0, 100)

    fun adaptive(prefs: SharedPreferences): Boolean = prefs.getBoolean(PREF_ADAPTIVE, false)

    fun cooldown(prefs: SharedPreferences): Int =
        (prefs.getString(PREF_COOLDOWN, DEFAULT_COOLDOWN.toString())?.toIntOrNull()
            ?: DEFAULT_COOLDOWN).coerceIn(0, 3600)

    fun classification(prefs: SharedPreferences): Boolean = prefs.getBoolean(PREF_CLASSIFY, false)

    fun confidence(prefs: SharedPreferences): Int =
        (prefs.getString(PREF_CONFIDENCE, DEFAULT_CONFIDENCE.toString())?.toIntOrNull()
            ?: DEFAULT_CONFIDENCE).coerceIn(0, 100)

    fun enabled(context: Context): Boolean = enabled(prefs(context))
    fun threshold(context: Context): Int = threshold(prefs(context))
    fun adaptive(context: Context): Boolean = adaptive(prefs(context))
    fun cooldown(context: Context): Int = cooldown(prefs(context))
    fun classification(context: Context): Boolean = classification(prefs(context))

    private fun prefs(context: Context): SharedPreferences =
        PreferenceManager.getDefaultSharedPreferences(context)
}

/** RMS → trigger verdict with cooldown and an optional adaptive noise floor. */
object SoundDetectionPolicy {
    const val ADAPTIVE_HEADROOM_PERCENT = 8.0

    fun rmsPercent(pcm16: ByteArray, length: Int): Double {
        if (length < 2) return 0.0
        var sumSquares = 0.0
        var samples = 0
        var i = 0
        val limit = length.coerceAtMost(pcm16.size) - 1
        while (i < limit) {
            val low = pcm16[i].toInt() and 0xFF
            val high = pcm16[i + 1].toInt()
            val sample = (high shl 8) or low
            sumSquares += (sample * sample).toDouble()
            samples++
            i += 2
        }
        if (samples == 0) return 0.0
        return sqrt(sumSquares / samples) / 327.68
    }

    fun effectiveThreshold(
        thresholdPercent: Double,
        noiseFloorPercent: Double?,
        headroomPercent: Double = ADAPTIVE_HEADROOM_PERCENT,
    ): Double = if (noiseFloorPercent == null) thresholdPercent else max(thresholdPercent, noiseFloorPercent + headroomPercent)

    data class Verdict(val fire: Boolean, val rms: Double)

    fun evaluate(
        rmsPercent: Double,
        thresholdPercent: Double,
        nowMs: Long,
        lastFireMs: Long,
        cooldownMs: Long,
    ): Verdict {
        if (thresholdPercent <= 0.0) return Verdict(false, rmsPercent)
        if (rmsPercent < thresholdPercent) return Verdict(false, rmsPercent)
        if (nowMs - lastFireMs < cooldownMs) return Verdict(false, rmsPercent)
        return Verdict(true, rmsPercent)
    }
}

/** Slow ambient-noise tracker with asymmetric rise/fall. */
class AdaptiveNoiseFloor(initialPercent: Double = 0.0) {
    @Volatile var floorPercent: Double = initialPercent
        private set

    fun update(rmsPercent: Double): Double {
        val alpha = if (rmsPercent > floorPercent) RISE_ALPHA else FALL_ALPHA
        floorPercent = if (floorPercent <= 0.0) rmsPercent else floorPercent + alpha * (rmsPercent - floorPercent)
        return floorPercent
    }

    fun reset() {
        floorPercent = 0.0
    }

    companion object {
        const val RISE_ALPHA = 0.15
        const val FALL_ALPHA = 0.02
    }
}

/** Cross-thread sound status for /info.json and the web UI. */
object SoundDetectionState {
    @Volatile var lastLabel: String? = null
    @Volatile var lastRms: Double = 0.0
    @Volatile var active: Boolean = false
}

/**
 * Owns the PCM tap and decides when a sound event fires. Classification is annotate-only: a
 * missing/broken model never suppresses or delays the RMS event.
 */
internal class SoundMonitor(
    private val context: Context,
    private val microphone: MicrophoneAudio,
    private val classifierFactory: (onLabel: (String?, Float) -> Unit) -> SoundClassifier?,
    private val onSound: (rmsPercent: Double, label: String?, confidence: Float) -> Unit,
) : PcmAudioListener {
    private val listener = PcmAudioListener { data, length, sampleRate -> onPcm(data, length, sampleRate) }
    private var classifier: SoundClassifier? = null
    private var attached = false
    private var noiseFloor = AdaptiveNoiseFloor()
    private var lastFireMs = 0L
    private var lastLabel: String? = null
    private var lastLabelAtMs = 0L
    private var lastScore = 0f
    @Volatile private var eventClassificationNeeded =
        RecordingEventConfig.read(context).needsSoundClassification()

    private fun classificationNeeded(): Boolean =
        SoundDetectionSettings.classification(context) || eventClassificationNeeded

    fun onSettingsChanged() {
        eventClassificationNeeded = RecordingEventConfig.read(context).needsSoundClassification()
        refresh()
    }

    fun refresh() {
        val enabled = SoundDetectionSettings.enabled(context)
        if (enabled && !attached) {
            microphone.attachPcm(listener)
            attached = true
        } else if (!enabled && attached) {
            microphone.detachPcm(listener)
            attached = false
        }
        if (!classificationNeeded()) {
            classifier?.close()
            classifier = null
            lastLabel = null
        }
        if (!enabled) {
            lastLabel = null
            SoundDetectionState.active = false
        }
    }

    fun start() {
        refresh()
    }

    fun stop() {
        if (attached) {
            microphone.detachPcm(listener)
            attached = false
        }
        classifier?.close()
        classifier = null
        SoundDetectionState.active = false
    }

    override fun onPcm(data: ByteArray, length: Int, sampleRateHz: Int) {
        if (!SoundDetectionSettings.enabled(context)) return
        try {
            if (classificationNeeded()) {
                classifierOrNull()?.feed(data, length, sampleRateHz)
            }
            val rms = SoundDetectionPolicy.rmsPercent(data, length)
            val floor = if (SoundDetectionSettings.adaptive(context)) noiseFloor.update(rms) else null
            val threshold = SoundDetectionPolicy.effectiveThreshold(
                SoundDetectionSettings.threshold(context).toDouble(),
                floor,
            )
            val now = System.currentTimeMillis()
            val verdict = SoundDetectionPolicy.evaluate(
                rms,
                threshold,
                now,
                lastFireMs,
                SoundDetectionSettings.cooldown(context) * 1000L,
            )
            SoundDetectionState.lastRms = rms
            if (!verdict.fire) return
            lastFireMs = now
            val label = if (now - lastLabelAtMs <= LABEL_FRESHNESS_MS) lastLabel else null
            SoundDetectionState.active = true
            SoundDetectionState.lastLabel = label
            onSound(rms, label, if (label != null) lastScore else 0f)
        } catch (_: Exception) {
        }
    }

    private fun classifierOrNull(): SoundClassifier? {
        classifier?.let { return it }
        val created = classifierFactory { label, score ->
            lastLabel = label
            lastLabelAtMs = System.currentTimeMillis()
            lastScore = score
        } ?: return null
        classifier = created
        return created
    }

    companion object {
        private const val LABEL_FRESHNESS_MS = 3_000L
    }
}
