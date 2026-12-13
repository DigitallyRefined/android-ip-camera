package com.github.digitallyrefined.androidipcamera.helpers

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Records H.264 access units from the streaming encoder, together with AAC audio from the shared
 * microphone capture, into a local MP4 file.
 *
 * Thread safety: [feedFrame]/[feedAudioFrame] run on the encoder and audio capture threads;
 * [stop] runs on the main/service thread. All muxer access is serialized via [muxerLock], and a
 * volatile [released] flag provides a fast-path exit for the feed methods after [stop] completes.
 *
 * Storage: When a custom folder is configured (settings, e.g. an SD card) recordings go
 * there through the Storage Access Framework. Otherwise: MediaStore on API 29+ (scoped
 * storage, no permissions needed) and legacy file I/O on API 24–28 (requires
 * WRITE_EXTERNAL_STORAGE).
 */
class LocalRecorder(
    private val context: Context,
    val width: Int,
    val height: Int,
    val trigger: Trigger = Trigger.MANUAL,
    /** Shared microphone capture; null when audio is unavailable (e.g. no RECORD_AUDIO permission). */
    private val audio: RecordingAudioSource? = null,
    /** Called after a clip finalizes successfully, with its path relative to the recordings root. */
    private val onFinalized: ((String) -> Unit)? = null,
) {
    enum class Trigger(val suffix: String) {
        MANUAL("manual"),
        MOTION("motion"),
        CONTINUOUS("continuous"),
        SCHEDULED("scheduled"),
    }

    companion object {
        private const val TAG = "LocalRecorder"
        /** Subfolder of the public Movies directory where recordings are stored. */
        const val SUBDIR = "AndroidIPCamera"
    }

    // --- Public state (read from any thread) ---
    @Volatile var isRecording: Boolean = false
        private set
    @Volatile var recordingStartTimeMs: Long = 0L
        private set
    /** Last time an encoded video access unit arrived, used to detect a stalled encoder/camera. */
    @Volatile var lastFrameAtMs: Long = 0L
        private set
    /** First video/container write failure for this clip, surfaced instead of only logged. */
    @Volatile var lastWriteError: String? = null
        private set
    /** True once the first keyframe supplied SPS/PPS and the MP4 track started. */
    @Volatile var trackStarted: Boolean = false
        private set

    // --- Muxer state (guarded by muxerLock) ---
    private val muxerLock = Any()
    @Volatile private var released = false
    private var muxer: MediaMuxer? = null
    private var trackIndex = -1
    private var audioTrackIndex = -1
    private var muxerStarted = false

    // --- Output references ---
    private var mediaStoreUri: Uri? = null
    private var outputUri: Uri? = null
    private var outputFile: File? = null
    private var pfd: ParcelFileDescriptor? = null
    /** Cache file used to mux a custom-folder clip on API 24-25 (MediaMuxer(FileDescriptor) is API 26+). */
    private var pendingCopyFile: File? = null
    /** Path inside the recordings root while a clip is being written (YYYY/MM/DD/name.mp4). */
    @Volatile private var relativePath: String = ""
    /** ML detection labels to append to the filename when the clip is finalized. */
    @Volatile private var detectionTags: List<String> = emptyList()

    // --- Timestamp tracking ---
    /** Video/audio timestamps may use different clocks; both map onto one nanoTime timeline. */
    private val videoClock = RtpMediaClock(bootClockNanos = SystemClock::elapsedRealtimeNanos)
    private val audioClock = RtpMediaClock(bootClockNanos = SystemClock::elapsedRealtimeNanos)
    /** First video keyframe on the shared timeline; every track is normalized against it. */
    private var firstClockNs = Long.MIN_VALUE
    /** Last written video presentation timestamp, enforcing strict monotonicity for MediaMuxer. */
    private var lastPtsUs = -1L
    /** Last written audio presentation timestamp, enforcing strict monotonicity for MediaMuxer. */
    private var lastAudioPtsUs = -1L
    private val audioInfo = MediaCodec.BufferInfo()

    /** Receives the shared microphone capture while this clip is being written. */
    private val audioListener = audio?.let {
        AudioAccessUnitListener { data, ptsUs -> feedAudioFrame(data, ptsUs) }
    }

    /**
     * Create the output file and MediaMuxer. No tracks are added here — the muxer first needs
     * the video keyframe's SPS/PPS, which arrives in [feedFrame].
     */
    fun start() {
        synchronized(muxerLock) {
            check(!isRecording) { "Already recording" }
            released = false
            firstClockNs = Long.MIN_VALUE
            lastPtsUs = -1L
            lastAudioPtsUs = -1L
            audioTrackIndex = -1
            detectionTags = emptyList()
            lastWriteError = null
            trackStarted = false
            val now = Date()
            val folder = generateFolder(now)
            val filename = generateFilename(now)
            relativePath = "$folder/$filename"

            try {
                if (RecordingsHelper.customRoot(context) != null) {
                    // User-chosen folder (SAF tree, possibly on an SD card)
                    val customFolder = RecordingsHelper.ensureCustomDirectory(context, folder)
                        ?: throw IllegalStateException("Failed to create recording folder in custom storage")
                    val document = customFolder.createFile("video/mp4", filename)
                        ?: throw IllegalStateException("Failed to create file in custom folder")
                    val uri = document.uri
                    val fd = context.contentResolver.openFileDescriptor(uri, "rw")
                        ?: throw IllegalStateException("Failed to open file descriptor for $uri")
                    outputUri = uri
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        pfd = fd
                        muxer = MediaMuxer(fd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                    } else {
                        // MediaMuxer(FileDescriptor, ...) needs API 26. On API 24-25 mux into a
                        // cache file and copy it into the SAF document once the clip is final.
                        fd.close()
                        val temp = File.createTempFile("recording-", ".mp4", context.cacheDir)
                        pendingCopyFile = temp
                        muxer = MediaMuxer(temp.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                    }
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    // API 29+: MediaStore (scoped storage)
                    val values = ContentValues().apply {
                        put(MediaStore.Video.Media.DISPLAY_NAME, filename)
                        put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                        put(MediaStore.Video.Media.RELATIVE_PATH, "${RecordingsHelper.DEFAULT_RELATIVE_PATH}/$folder")
                        put(MediaStore.Video.Media.IS_PENDING, 1)
                    }
                    val uri = context.contentResolver.insert(
                        MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values
                    ) ?: throw IllegalStateException("MediaStore insert failed")
                    val fd = context.contentResolver.openFileDescriptor(uri, "rw")
                        ?: throw IllegalStateException("Failed to open file descriptor for $uri")
                    mediaStoreUri = uri
                    pfd = fd
                    muxer = MediaMuxer(fd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                } else {
                    // API 24-28: Legacy file I/O
                    @Suppress("DEPRECATION")
                    val dir = File(
                        File(
                            Environment.getExternalStoragePublicDirectory(RecordingsHelper.DEFAULT_PUBLIC_DIR),
                            SUBDIR
                        ),
                        folder
                    )
                    dir.mkdirs()
                    val file = File(dir, filename)
                    outputFile = file
                    muxer = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                }

                isRecording = true
                recordingStartTimeMs = System.currentTimeMillis()
                lastFrameAtMs = SystemClock.elapsedRealtime()
                audioListener?.let { listener ->
                    try {
                        audio?.attach(listener)
                    } catch (e: Exception) {
                        Log.e(TAG, "attach audio: ${e.message}")
                    }
                }
                Log.i(TAG, "Recording initialized: ${recordingLocation()}")
            } catch (e: Exception) {
                cleanupOutput()
                throw e
            }
        }
    }

    /**
     * Feed one H.264 access unit from the encoder drain loop.
     *
     * Called on the encoder thread at frame rate (~30 fps). The first keyframe initializes
     * the muxer track (SPS/PPS extraction). Non-keyframes before the first keyframe are dropped.
     *
     * @param annexB  Annex-B byte array (4-byte start codes) from H264ParameterSetCache
     * @param isKeyframe  true if this access unit contains an IDR slice
     * @param ptsUs  presentation timestamp in microseconds from MediaCodec.BufferInfo
     */
    fun feedFrame(annexB: ByteArray, isKeyframe: Boolean, ptsUs: Long) {
        if (released) return                        // fast volatile check, no lock
        lastFrameAtMs = SystemClock.elapsedRealtime()
        synchronized(muxerLock) {
            if (released) return                    // double-check after acquiring lock
            if (!muxerStarted) {
                if (!isKeyframe) return             // wait for the first keyframe
                if (!initTrack(annexB)) return     // wait for a keyframe that contains SPS/PPS
            }
            writeFrame(annexB, isKeyframe, ptsUs)
        }
    }

    /** Feed one AAC access unit from the shared microphone capture. */
    private fun feedAudioFrame(accessUnit: ByteArray, ptsUs: Long) {
        if (released) return
        synchronized(muxerLock) {
            if (released || !muxerStarted || audioTrackIndex < 0) return
            writeAudioFrame(accessUnit, ptsUs)
        }
    }

    /**
     * Stop recording, finalize the MP4 file, and make it visible in Gallery/Files.
     * Safe to call from any thread. Blocks until any in-flight [feedFrame] completes.
     * If stopped before any keyframe was written, cleans up the empty file.
     */
    fun stop() {
        // Stop the audio feed first: detaching can wait for an in-flight callback on the
        // capture thread, which must not be blocked behind the muxer lock.
        audioListener?.let { listener ->
            try {
                audio?.detach(listener)
            } catch (e: Exception) {
                Log.e(TAG, "detach audio: ${e.message}")
            }
        }
        var wasMuxerStarted = false
        synchronized(muxerLock) {
            released = true                         // blocks future feed methods
            wasMuxerStarted = muxerStarted
            if (muxerStarted) {
                try { muxer?.stop() } catch (e: Exception) {
                    Log.e(TAG, "muxer.stop(): ${e.message}")
                }
            }
            try { muxer?.release() } catch (e: Exception) {
                Log.e(TAG, "muxer.release(): ${e.message}")
            }
            muxer = null
            muxerStarted = false
            trackIndex = -1
            audioTrackIndex = -1
            firstClockNs = Long.MIN_VALUE
            lastPtsUs = -1L
            lastAudioPtsUs = -1L
            isRecording = false
        }

        if (wasMuxerStarted) {
            finalizeOutput()
            Log.i(TAG, "Recording stopped & saved: ${recordingLocation()}")
            val path = relativePath
            if (path.isNotBlank()) {
                try {
                    onFinalized?.invoke(path)
                } catch (e: Exception) {
                    Log.w(TAG, "onFinalized failed: ${e.message}")
                }
            }
        } else {
            cleanupOutput()
            Log.w(TAG, "Recording stopped before any keyframe arrived; deleted empty output.")
        }
    }

    /** Returns a display-friendly location (content:// URI or file path). */
    fun recordingLocation(): String = when {
        outputUri != null -> outputUri.toString()
        mediaStoreUri != null -> mediaStoreUri.toString()
        outputFile != null -> outputFile!!.absolutePath
        else -> ""
    }

    /** Path relative to the recordings root while a clip is being written (null when idle). */
    fun currentRelativePath(): String? = relativePath.takeIf { isRecording }

    /**
     * Appends the given ML object labels to the final file name. Tags are merged and applied when
     * the clip stops, so the likely-name stays stable while MediaStore/SAF still has it pending.
     */
    fun addDetectionTags(labels: List<String>) {
        if (trigger != Trigger.MOTION) return
        val tags = RecordingFilename.tags(labels)
        if (tags.isEmpty()) return
        synchronized(muxerLock) {
            if (released || !isRecording) return
            detectionTags = (detectionTags + tags).distinct()
        }
    }

    /** JSON representation of the recorder's current state, without the service-level fields. */
    fun statusObject(): JSONObject = JSONObject().apply {
        val loc = recordingLocation()
        put("recording", isRecording)
        put("uri", loc)
        put("durationMs", if (isRecording) System.currentTimeMillis() - recordingStartTimeMs else 0)
        put("width", width)
        put("height", height)
    }

    /** JSON representation of the current recording status. */
    fun statusJson(): String = statusObject().toString()

    // ---- Private implementation ----

    /**
     * Extract SPS/PPS from the first keyframe, build a MediaFormat, and start the muxer.
     * Must be called inside synchronized(muxerLock).
     * Returns true if track was successfully initialized, false if SPS/PPS missing.
     */
    private fun initTrack(annexB: ByteArray): Boolean {
        val ranges = H264Bitstream.nalRanges(annexB)
        val spsRange = ranges.firstOrNull { it.type == 7 }
        val ppsRange = ranges.firstOrNull { it.type == 8 }

        if (spsRange == null || ppsRange == null) {
            Log.w(TAG, "Keyframe missing SPS or PPS (SPS=${spsRange != null}, PPS=${ppsRange != null}); waiting for next keyframe")
            return false
        }

        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)

        // csd-0 (SPS) and csd-1 (PPS) include their Annex-B start codes
        val spsBytes = annexB.copyOfRange(spsRange.startCodeStart, spsRange.end)
        format.setByteBuffer("csd-0", ByteBuffer.wrap(spsBytes))

        val ppsBytes = annexB.copyOfRange(ppsRange.startCodeStart, ppsRange.end)
        format.setByteBuffer("csd-1", ByteBuffer.wrap(ppsBytes))

        val m = muxer ?: return false
        trackIndex = m.addTrack(format)
        addAudioTrack(m)
        m.start()
        muxerStarted = true
        trackStarted = true
        Log.i(TAG, "Muxer track added: ${width}x${height}, SPS=${spsBytes.size}B, PPS=${ppsBytes.size}B")
        return true
    }

    /**
     * Add the AAC audio track before the muxer starts. The AAC parameters are known up front, so
     * unlike the video track this needs no first sample. A failure only costs the audio track;
     * the video recording still proceeds.
     * Must be called inside synchronized(muxerLock).
     */
    private fun addAudioTrack(m: MediaMuxer) {
        val source = audio ?: return
        val aac = source.format
        try {
            val format = MediaFormat.createAudioFormat(
                MediaFormat.MIMETYPE_AUDIO_AAC,
                aac.sampleRate,
                aac.channels
            ).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setByteBuffer("csd-0", ByteBuffer.wrap(aac.audioSpecificConfigBytes()))
            }
            audioTrackIndex = m.addTrack(format)
            Log.i(TAG, "Muxer audio track added: AAC-LC ${aac.sampleRate}Hz ${aac.channels}ch")
        } catch (e: Exception) {
            audioTrackIndex = -1
            Log.e(TAG, "add audio track: ${e.message}")
        }
    }

    /**
     * Convert one access unit from Annex-B to AVCC and write it to the muxer.
     * Strips SPS/PPS/AUD NALs from the frame data (they belong only in csd-0/csd-1).
     * Must be called inside synchronized(muxerLock).
     */
    private fun writeFrame(annexB: ByteArray, isKeyframe: Boolean, ptsUs: Long) {
        val m = muxer ?: return
        if (trackIndex < 0) return

        // Normalize PTS so the MP4 starts at 0 on the timeline shared with audio.
        val clockNs = videoClock.toClockNs(ptsUs)
        if (firstClockNs == Long.MIN_VALUE) firstClockNs = clockNs
        var normalizedPts = (clockNs - firstClockNs) / 1000
        if (normalizedPts < 0) return

        // Strict monotonicity check for MediaMuxer stability
        if (normalizedPts <= lastPtsUs) {
            normalizedPts = lastPtsUs + 1_000L // Bump by 1 ms
        }
        lastPtsUs = normalizedPts

        // Strip non-VCL NALs (SPS/PPS/AUD) but keep Annex-B start codes intact.
        // MediaMuxer handles Annex-B → AVCC conversion internally for MP4.
        val stripped = stripNonVclNals(annexB)
        if (stripped.isEmpty()) return

        val buf = ByteBuffer.wrap(stripped)
        val info = MediaCodec.BufferInfo().apply {
            offset = 0
            size = stripped.size
            presentationTimeUs = normalizedPts
            flags = if (isKeyframe) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
        }

        try {
            m.writeSampleData(trackIndex, buf, info)
        } catch (e: Exception) {
            lastWriteError = "video write failed: ${e.message ?: e::class.java.simpleName}"
            Log.e(TAG, "writeSampleData: ${e.message}")
        }
    }

    /**
     * Write one raw AAC access unit on the shared video/audio timeline.
     * Audio captured before the first video keyframe is dropped.
     * Must be called inside synchronized(muxerLock).
     */
    private fun writeAudioFrame(accessUnit: ByteArray, ptsUs: Long) {
        val m = muxer ?: return
        if (audioTrackIndex < 0 || firstClockNs == Long.MIN_VALUE) return

        var normalizedPts = (audioClock.toClockNs(ptsUs) - firstClockNs) / 1000
        if (normalizedPts < 0) return
        if (normalizedPts <= lastAudioPtsUs) {
            normalizedPts = lastAudioPtsUs + 1_000L
        }
        lastAudioPtsUs = normalizedPts

        audioInfo.set(0, accessUnit.size, normalizedPts, 0)
        try {
            m.writeSampleData(audioTrackIndex, ByteBuffer.wrap(accessUnit), audioInfo)
        } catch (e: Exception) {
            Log.e(TAG, "writeSampleData(audio): ${e.message}")
        }
    }

    /**
     * Strip SPS (7), PPS (8), and AUD (9) NALs from Annex-B data, keeping start codes intact.
     * Only VCL NALs (types 1–5) and SEI (type 6) are retained for sample data.
     * SPS/PPS belong in the track's MediaFormat csd-0/csd-1, not in sample buffers.
     * MediaMuxer handles the Annex-B → AVCC conversion internally when writing MP4.
     */
    private fun stripNonVclNals(annexB: ByteArray): ByteArray {
        val ranges = H264Bitstream.nalRanges(annexB)
        // Keep only VCL slices (1–5) and SEI (6)
        val vclRanges = ranges.filter { it.type in 1..6 }
        if (vclRanges.isEmpty()) return ByteArray(0)

        // If all NALs are VCL, return the input as-is (common fast path)
        if (vclRanges.size == ranges.size) return annexB

        val out = ByteArrayOutputStream(annexB.size)
        for (range in vclRanges) {
            // Include the Annex-B start code + NAL data
            out.write(annexB, range.startCodeStart, range.end - range.startCodeStart)
        }
        return out.toByteArray()
    }

    /** Make the completed MP4 visible in Gallery / file managers. */
    private fun finalizeOutput() {
        try {
            pfd?.close()
            pfd = null
        } catch (e: Exception) {
            Log.e(TAG, "close pfd: ${e.message}")
        }

        renameOutputWithDetectionTags()

        if (outputUri != null) {
            // Custom SAF folder: the file is already visible through the folder picker
            // (and any file manager browsing that folder); no MediaStore / scan needed.
            // On API 24-25 the clip was muxed into a cache file, so copy it across now.
            pendingCopyFile?.let { temp ->
                try {
                    context.contentResolver.openOutputStream(outputUri!!)?.use { output ->
                        temp.inputStream().use { it.copyTo(output) }
                    } ?: throw IllegalStateException("Unable to open output stream for $outputUri")
                    Log.i(TAG, "Copied recording into custom folder: $outputUri")
                } catch (e: Exception) {
                    Log.e(TAG, "copy to custom folder: ${e.message}")
                } finally {
                    temp.delete()
                    pendingCopyFile = null
                }
            }
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // Clear IS_PENDING to make the file visible
            mediaStoreUri?.let { uri ->
                try {
                    val values = ContentValues().apply {
                        put(MediaStore.Video.Media.IS_PENDING, 0)
                    }
                    context.contentResolver.update(uri, values, null, null)
                } catch (e: Exception) {
                    Log.e(TAG, "finalize MediaStore: ${e.message}")
                }
            }
        } else {
            // Scan the file so it appears in Gallery
            outputFile?.let { file ->
                MediaScannerConnection.scanFile(
                    context,
                    arrayOf(file.absolutePath),
                    arrayOf("video/mp4"),
                    null
                )
            }
        }
    }

    /** Adds ML detection tags to the real output name before it becomes visible. */
    private fun renameOutputWithDetectionTags() {
        val tags = detectionTags
        if (tags.isEmpty()) return
        val currentName = relativePath.substringAfterLast('/')
        val newName = RecordingFilename.append(currentName, tags)
        if (newName == currentName) return
        val renamed = when {
            outputUri != null -> renameCustomOutput(newName)
            mediaStoreUri != null -> renameMediaStoreOutput(newName)
            outputFile != null -> renameLegacyOutput(newName)
            else -> false
        }
        if (renamed) {
            val folder = relativePath.substringBeforeLast('/', "")
            relativePath = if (folder.isEmpty()) newName else "$folder/$newName"
            Log.i(TAG, "Recording tagged with detection labels: $relativePath")
        } else {
            Log.w(TAG, "Could not append detection labels to $currentName")
        }
    }

    private fun renameCustomOutput(newName: String): Boolean {
        val uri = outputUri ?: return false
        return try {
            val renamed = DocumentsContract.renameDocument(context.contentResolver, uri, newName)
            if (renamed != null) {
                outputUri = renamed
                true
            } else {
                false
            }
        } catch (e: Exception) {
            Log.w(TAG, "rename custom recording: ${e.message}")
            false
        }
    }

    private fun renameMediaStoreOutput(newName: String): Boolean {
        val uri = mediaStoreUri ?: return false
        return try {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, newName)
            }
            context.contentResolver.update(uri, values, null, null) > 0
        } catch (e: Exception) {
            Log.w(TAG, "rename MediaStore recording: ${e.message}")
            false
        }
    }

    private fun renameLegacyOutput(newName: String): Boolean {
        val file = outputFile ?: return false
        return try {
            val renamed = File(file.parentFile, newName)
            if (!file.renameTo(renamed)) return false
            outputFile = renamed
            true
        } catch (e: Exception) {
            Log.w(TAG, "rename legacy recording: ${e.message}")
            false
        }
    }

    /** Clean up and delete incomplete or aborted files/URIs. */
    private fun cleanupOutput() {
        try {
            pfd?.close()
            pfd = null
        } catch (e: Exception) {
            Log.e(TAG, "close pfd in cleanup: ${e.message}")
        }

        if (outputUri != null) {
            outputUri?.let { uri ->
                try {
                    DocumentFile.fromSingleUri(context, uri)?.delete()
                } catch (e: Exception) {
                    Log.e(TAG, "cleanup SAF file: ${e.message}")
                }
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            mediaStoreUri?.let { uri ->
                try {
                    context.contentResolver.delete(uri, null, null)
                } catch (e: Exception) {
                    Log.e(TAG, "cleanup MediaStore: ${e.message}")
                }
            }
        } else {
            outputFile?.let { file ->
                try {
                    if (file.exists()) file.delete()
                } catch (e: Exception) {
                    Log.e(TAG, "cleanup legacy file: ${e.message}")
                }
            }
        }
        pendingCopyFile?.let { temp ->
            try { if (temp.exists()) temp.delete() } catch (e: Exception) {
                Log.e(TAG, "cleanup temp file: ${e.message}")
            }
        }
        mediaStoreUri = null
        outputUri = null
        outputFile = null
        pendingCopyFile = null
    }

    /** Recordings are grouped by year, month and day: YYYY/MM/DD. */
    private fun generateFolder(date: Date): String =
        SimpleDateFormat("yyyy/MM/dd", Locale.US).format(date)

    /** File name inside the folder: YYYY-MM-DD-HHMMSS-<manual|motion|continuous>.mp4. */
    private fun generateFilename(date: Date): String =
        SimpleDateFormat("yyyy-MM-dd-HHmmss", Locale.US).format(date) + "-${trigger.suffix}.mp4"
}
