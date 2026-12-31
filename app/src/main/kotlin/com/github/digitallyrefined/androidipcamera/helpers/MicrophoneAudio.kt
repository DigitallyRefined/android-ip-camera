package com.github.digitallyrefined.androidipcamera.helpers

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat

/** Receives AAC access units with their presentation time in microseconds. */
fun interface AudioAccessUnitListener {
    fun onAccessUnit(data: ByteArray, ptsUs: Long)
}

/** Receives raw PCM16 for the duration of the call (copy it if it must outlive the callback). */
fun interface PcmAudioListener {
    fun onPcm(data: ByteArray, length: Int, sampleRateHz: Int)
}

/** Microphone audio for a recording; the same capture can also feed RTSP sessions. */
interface RecordingAudioSource {
    /** AAC-LC parameters produced by the capture. */
    val format: AacFormat
    fun attach(listener: AudioAccessUnitListener)
    fun detach(listener: AudioAccessUnitListener)
}

/**
 * One microphone capture shared by every audio consumer: the RTSP audio track and local
 * recordings. Capture runs only while at least one listener is attached, so an idle camera
 * never holds the microphone.
 */
internal class MicrophoneAudio(
    context: Context,
    private val onLog: (String) -> Unit
) : RecordingAudioSource {
    private val context = context.applicationContext
    private val lock = Any()
    private val listeners = LinkedHashSet<AudioAccessUnitListener>()
    private val pcmListeners = LinkedHashSet<PcmAudioListener>()
    private var source: AacAudioSource? = null
    private var generation = 0

    override val format: AacFormat = AacAudioSource.FORMAT

    /** True when the microphone may be used. */
    fun isAvailable(): Boolean = hasMicrophonePermission()

    /** RTSP audio source backed by the shared capture, or null without microphone permission. */
    fun createRtspSource(onAccessUnit: (ByteArray, Long) -> Unit): RtspAudioSource? {
        if (!hasMicrophonePermission()) return null
        val listener = AudioAccessUnitListener { data, ptsUs -> onAccessUnit(data, ptsUs) }
        return object : RtspAudioSource {
            override fun start() = attach(listener)
            override fun stop() = detach(listener)
        }
    }

    override fun attach(listener: AudioAccessUnitListener) {
        synchronized(lock) {
            if (!listeners.add(listener)) return
            if (source == null && hasMicrophonePermission()) startCaptureLocked()
        }
    }

    override fun detach(listener: AudioAccessUnitListener) {
        val stopSource: AacAudioSource?
        synchronized(lock) {
            listeners.remove(listener)
            stopSource = if (listeners.isEmpty() && pcmListeners.isEmpty()) {
                source?.also {
                    source = null
                    generation++
                }
            } else {
                null
            }
        }
        // Joining the capture thread can wait for a listener callback, so never hold the lock.
        stopSource?.stop()
    }

    /** Attach a raw PCM tap; the shared capture starts if no other consumer is using the mic. */
    fun attachPcm(listener: PcmAudioListener) {
        synchronized(lock) {
            if (!pcmListeners.add(listener)) return
            if (source == null && hasMicrophonePermission()) startCaptureLocked()
        }
    }

    fun detachPcm(listener: PcmAudioListener) {
        val stopSource: AacAudioSource?
        synchronized(lock) {
            pcmListeners.remove(listener)
            stopSource = if (listeners.isEmpty() && pcmListeners.isEmpty()) {
                source?.also {
                    source = null
                    generation++
                }
            } else {
                null
            }
        }
        stopSource?.stop()
    }

    /** Restart the shared capture after the selected microphone changes. */
    fun onMicrophoneChanged() {
        val stopSource: AacAudioSource?
        var restart = false
        synchronized(lock) {
            stopSource = source
            if (stopSource != null) {
                source = null
                generation++
                restart = listeners.isNotEmpty() || pcmListeners.isNotEmpty()
            }
        }
        stopSource?.stop()
        if (restart) {
            synchronized(lock) {
                if (source == null && (listeners.isNotEmpty() || pcmListeners.isNotEmpty()) && hasMicrophonePermission()) {
                    startCaptureLocked()
                }
            }
        }
    }

    /** Must be called inside synchronized(lock). */
    private fun startCaptureLocked() {
        val captureGeneration = ++generation
        source = AacAudioSource(
            context,
            onLog,
            onAccessUnit = { data, ptsUs ->
                val targets = synchronized(lock) {
                    if (captureGeneration == generation) listeners.toList() else emptyList()
                }
                targets.forEach { it.onAccessUnit(data, ptsUs) }
            },
            onPcm = { data, length, sampleRate ->
                val targets = synchronized(lock) {
                    if (captureGeneration == generation) pcmListeners.toList() else emptyList()
                }
                targets.forEach { it.onPcm(data, length, sampleRate) }
            },
        ).also { it.start() }
    }

    private fun hasMicrophonePermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
}
