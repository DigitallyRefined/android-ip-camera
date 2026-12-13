package com.github.digitallyrefined.androidipcamera.helpers

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Source column of an app log line. Letters and digits only, at most 16 characters. */
internal object AppLogSource {
    const val APP = "App"
    const val SERVICE = "Service"
    const val PAUSE = "Pause"
    const val HTTP = "HTTP"
    const val RTSP = "RTSP"
    const val ONVIF = "ONVIF"
    const val H264 = "H264"
    const val MJPEG = "MJPEG"
    const val AUDIO = "Audio"
    const val CAMERA = "Camera"
    const val RECORDING = "Recording"
}

/** One kept log line. sequence 0 = recorded by an earlier process and loaded from disk. */
internal data class AppLogEntry(val sequence: Long, val wallTimeMs: Long, val source: String, val text: String)

/**
 * What /log serves: the lines, plus the cursor the next incremental read passes as `after`.
 * [isHistoryLoaded] is false only for a full read that gave up waiting for earlier processes' lines.
 */
internal data class AppLogPage(
    val sessionId: String,
    val lastSequence: Long,
    val entries: List<AppLogEntry>,
    val isHistoryLoaded: Boolean = true,
)

/**
 * The app log in memory: the newest lines of this process, after any lines loaded from earlier
 * processes, bounded by line count and total characters.
 *
 * Lines are cleaned and redacted on the caller's thread, then kept under a lock held for
 * microseconds. Saving happens on one writer thread, so a camera, encoder or network thread never
 * waits for the disk.
 */
internal class AppLogStore(
    private val maxEntries: Int = MAX_ENTRIES,
    private val maxTotalChars: Int = MAX_TOTAL_CHARS,
    private val wallClockMs: () -> Long = System::currentTimeMillis,
    /** Changes with every process, so a client can tell that the app restarted. */
    val sessionId: String = wallClockMs().toString(),
    private val historyLoadWaitMs: Long = HISTORY_LOAD_WAIT_MS,
    /** How often the idle writer checks for a repeat count whose window has ended. */
    private val repeatSummaryCheckMs: Long = REPEAT_SUMMARY_CHECK_MS,
) {
    private val lock = Any()
    /** Earlier processes' lines first, then this process's lines in sequence order. Guarded by [lock]. */
    private val entries = ArrayDeque<AppLogEntry>()
    private var totalChars = 0
    private var lastSequence = 0L
    private var lastRecordedSource: String? = null
    private var lastRecordedText: String? = null
    /** Repeats of the last recorded line that were not stored; the next different line reports the count. */
    private var repeatCount = 0
    private var repeatWindowStartMs = 0L

    /** Lines waiting for the writer. Bounded: when the disk falls behind, a line stays in memory only. */
    private val pendingDiskEntries = LinkedBlockingQueue<AppLogEntry>(MAX_PENDING_DISK_ENTRIES)
    private val isWriterStarted = AtomicBoolean(false)
    @Volatile private var isHistoryLoading = false
    private val historyLoadLatch = CountDownLatch(1)
    @Volatile private var hasReportedDiskFailure = false

    /** Cleans, redacts and keeps one line, then queues it for the disk writer. Never blocks on disk, never throws. */
    fun record(source: String, text: String) {
        // A log line must never break the camera, encoder or network thread that wrote it.
        try {
            val lineSource = cleanedSource(source)
            val lineText = cleanedText(text)
            val nowMs = wallClockMs()
            synchronized(lock) {
                // Negative after the wall clock was set back. That counts as outside the window, or the
                // window would last as long as the step.
                val repeatWindowAgeMs = nowMs - repeatWindowStartMs
                if (lineSource == lastRecordedSource && lineText == lastRecordedText &&
                    repeatWindowAgeMs in 0 until REPEAT_WINDOW_MS
                ) {
                    repeatCount++
                    return
                }
                addRepeatSummary(nowMs)
                lastRecordedSource = lineSource
                lastRecordedText = lineText
                repeatWindowStartMs = nowMs
                addEntry(lineSource, lineText, nowMs)
            }
        } catch (_: Exception) {
        }
    }

    /**
     * Adds the "(previous line repeated N more times)" line once the repeat window has ended. Without
     * this, a run of repeats followed by silence keeps its count only in memory until the next
     * different line, which may never come before the process is frozen or killed.
     */
    fun addRepeatSummaryIfWindowEnded() {
        try {
            val nowMs = wallClockMs()
            synchronized(lock) {
                if (repeatCount == 0 || nowMs - repeatWindowStartMs in 0 until REPEAT_WINDOW_MS) return
                addRepeatSummary(nowMs)
                // The count is written, so the next identical line starts a new run instead of adding to it.
                lastRecordedSource = null
                lastRecordedText = null
            }
        } catch (_: Exception) {
        }
    }

    /** Lines with sequence > [afterSequence]. Null returns every line in memory, earlier processes' lines first. */
    fun page(afterSequence: Long?): AppLogPage {
        // A full read that arrives while the writer is still loading earlier lines would miss them
        // and never see them later, because incremental reads skip sequence 0. It waits a moment,
        // and reports when the lines are still not in, so the caller can ask the client to retry.
        var isHistoryLoaded = true
        if (afterSequence == null && isHistoryLoading) {
            isHistoryLoaded = try {
                historyLoadLatch.await(historyLoadWaitMs, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
        }
        synchronized(lock) {
            val pageEntries = if (afterSequence == null) {
                entries.toList()
            } else {
                // New lines are at the end, so walk back only as far as the caller has not seen.
                var firstNewIndex = entries.size
                while (firstNewIndex > 0 && entries[firstNewIndex - 1].sequence > afterSequence) firstNewIndex--
                entries.subList(firstNewIndex, entries.size).toList()
            }
            return AppLogPage(sessionId, lastSequence, pageEntries, isHistoryLoaded)
        }
    }

    /** Puts lines from earlier processes in front of this process's lines, as sequence 0. Never evicts a current line. */
    fun addPreviousEntries(entries: List<AppLogEntry>) {
        synchronized(lock) {
            var freeCount = maxEntries - this.entries.size
            var freeChars = maxTotalChars - totalChars
            // Newest first, so the lines kept are the ones just before this process started.
            for (index in entries.indices.reversed()) {
                val entry = entries[index]
                if (freeCount <= 0 || entry.text.length > freeChars) break
                this.entries.addFirst(entry.copy(sequence = 0))
                totalChars += entry.text.length
                freeCount--
                freeChars -= entry.text.length
            }
        }
    }

    /** Starts the single disk writer thread. It loads [file]'s earlier lines, then saves every recorded line. Idempotent. */
    fun startWriter(file: AppLogFile) {
        if (!isWriterStarted.compareAndSet(false, true)) return
        isHistoryLoading = true
        Thread({ runWriter(file) }, "AppLogWriter").apply { isDaemon = true; start() }
    }

    /**
     * Body of the writer thread. Holds no wake lock: it sleeps in poll() until a line arrives or the
     * repeat check is due, on a clock that stops while the device sleeps.
     */
    private fun runWriter(file: AppLogFile) {
        try {
            // Cleaned again, so lines saved before a redaction rule existed lose their secrets too.
            // Only the newest maxEntries can be kept, so the older ones are not cleaned at all.
            addPreviousEntries(file.storedEntries().takeLast(maxEntries).map { it.copy(text = cleanedText(it.text)) })
        } catch (_: Exception) {
        } finally {
            isHistoryLoading = false
            historyLoadLatch.countDown()
        }
        try {
            file.endPartialLastLine()
        } catch (_: Exception) {
        }
        val batch = ArrayList<AppLogEntry>(MAX_WRITE_BATCH_ENTRIES)
        while (true) {
            val firstEntry = try {
                pendingDiskEntries.poll(repeatSummaryCheckMs, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                return
            }
            // A summary added here is queued like any line and saved on the next pass.
            addRepeatSummaryIfWindowEnded()
            if (firstEntry == null) continue
            batch.add(firstEntry)
            pendingDiskEntries.drainTo(batch, MAX_WRITE_BATCH_ENTRIES - 1)
            try {
                file.append(batch)
            } catch (e: Exception) {
                // An uncaught exception here would crash the app, so a disk problem only drops the batch.
                if (!hasReportedDiskFailure) {
                    hasReportedDiskFailure = true
                    record(AppLogSource.APP, "App log could not be saved: ${e.message}")
                }
            }
            batch.clear()
        }
    }

    /** Adds the count line for the repeats of the last recorded line, if any. Caller holds [lock]. */
    private fun addRepeatSummary(nowMs: Long) {
        if (repeatCount == 0) return
        val timesText = if (repeatCount == 1) "time" else "times"
        addEntry(lastRecordedSource ?: AppLogSource.APP, "(previous line repeated $repeatCount more $timesText)", nowMs)
        repeatCount = 0
    }

    /** Stores one line as the newest entry and queues it for the disk. Caller holds [lock]. */
    private fun addEntry(source: String, text: String, wallTimeMs: Long) {
        lastSequence++
        val entry = AppLogEntry(lastSequence, wallTimeMs, source, text)
        entries.addLast(entry)
        totalChars += text.length
        // Earlier processes' lines sit at the front, so they go first; the newest line always stays.
        while ((entries.size > maxEntries || totalChars > maxTotalChars) && entries.size > 1) {
            totalChars -= entries.removeFirst().text.length
        }
        // Offered inside the lock, so the disk order is the sequence order. Never blocks.
        pendingDiskEntries.offer(entry)
    }

    companion object {
        const val MAX_ENTRIES = 5_000
        const val MAX_TOTAL_CHARS = 512 * 1024
        const val MAX_LINE_CHARS = 1_000
        const val MAX_REDACTION_INPUT_CHARS = 4_000
        const val MAX_SOURCE_CHARS = 16
        const val MAX_PENDING_DISK_ENTRIES = 1_000
        const val MAX_WRITE_BATCH_ENTRIES = 500
        const val REPEAT_WINDOW_MS = 60_000L
        const val REPEAT_SUMMARY_CHECK_MS = 10_000L
        const val HISTORY_LOAD_WAIT_MS = 2_000L

        /** [source] reduced to letters and digits and cut to [MAX_SOURCE_CHARS], or [AppLogSource.APP] when nothing is left. */
        private fun cleanedSource(source: String): String =
            source.filter { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' }
                .take(MAX_SOURCE_CHARS)
                .ifEmpty { AppLogSource.APP }

        /**
         * [text] as one redacted line of at most [MAX_LINE_CHARS] characters. Line breaks and other
         * control characters become spaces, so one message stays one line and a client-controlled
         * string cannot forge a line. Redacting before the final cut means that cut never splits a
         * secret into a fragment the patterns miss. The first cut, at [MAX_REDACTION_INPUT_CHARS],
         * can: it may end a URL password before its @. Redaction can then shorten the text enough to
         * bring that fragment within the final cut, so the cut-off last word is dropped whole.
         */
        private fun cleanedText(text: String): String {
            val isTextCut = text.length > MAX_REDACTION_INPUT_CHARS
            val oneLineText = buildString(minOf(text.length, MAX_REDACTION_INPUT_CHARS)) {
                for (char in text.take(MAX_REDACTION_INPUT_CHARS)) append(if (isLineBreakOrControl(char)) ' ' else char)
            }
            // Control characters are spaces by now, so a space is the only word break the patterns see.
            val redactionInput = if (isTextCut) oneLineText.substringBeforeLast(' ', missingDelimiterValue = "") else oneLineText
            val redactedText = LogRedaction.redactedText(redactionInput)
            return if (isTextCut || redactedText.length > MAX_LINE_CHARS) redactedText.take(MAX_LINE_CHARS - 1) + "…" else redactedText
        }

        private fun isLineBreakOrControl(char: Char): Boolean =
            char < ' ' || char == '\u007F' || char == '\u0085' || char == '\u2028' || char == '\u2029'
    }
}

/** The app log on disk: one current and one rotated file, each at most [maxFileBytes]. Open so tests can slow the history load. */
internal open class AppLogFile(private val directory: File, private val maxFileBytes: Long = MAX_FILE_BYTES) {
    private val currentFile = File(directory, CURRENT_FILE_NAME)
    private val rotatedFile = File(directory, ROTATED_FILE_NAME)

    /** Lines saved by earlier processes, from the rotated file and then the current one. Lines that do not parse are skipped. */
    open fun storedEntries(): List<AppLogEntry> =
        listOf(rotatedFile, currentFile).filter { it.isFile }.flatMap { storedEntriesIn(it) }

    /**
     * Appends [entries], starting a new file before a line would take the current one past [maxFileBytes].
     * The bytes reach the kernel page cache, so they survive a process kill. There is no fsync.
     */
    fun append(entries: List<AppLogEntry>) {
        if (entries.isEmpty()) return
        directory.mkdirs()
        var currentLength = currentFile.length()
        // Lines between rotations go out in one write.
        val pendingBytes = ByteArrayOutputStream()
        for (entry in entries) {
            val lineBytes = "${entry.wallTimeMs}\t${entry.source}\t${entry.text}\n".toByteArray(Charsets.UTF_8)
            if (currentLength > 0 && currentLength + lineBytes.size > maxFileBytes) {
                appendToCurrentFile(pendingBytes)
                rotate()
                currentLength = 0
            }
            pendingBytes.write(lineBytes)
            currentLength += lineBytes.size
        }
        appendToCurrentFile(pendingBytes)
    }

    /** Ends a last line that a killed process left without its newline, so the next line does not join it. */
    fun endPartialLastLine() {
        if (!currentFile.isFile || currentFile.length() == 0L) return
        val lastByte = RandomAccessFile(currentFile, "r").use { file ->
            file.seek(file.length() - 1)
            file.read()
        }
        if (lastByte != '\n'.code) FileOutputStream(currentFile, true).use { it.write('\n'.code) }
    }

    private fun appendToCurrentFile(pendingBytes: ByteArrayOutputStream) {
        if (pendingBytes.size() == 0) return
        FileOutputStream(currentFile, true).use { pendingBytes.writeTo(it) }
        pendingBytes.reset()
    }

    private fun rotate() {
        rotatedFile.delete()
        if (!currentFile.renameTo(rotatedFile)) throw IOException("Could not rename $CURRENT_FILE_NAME to $ROTATED_FILE_NAME")
    }

    /** The complete lines in the newest [maxFileBytes] of [file]. */
    private fun storedEntriesIn(file: File): List<AppLogEntry> {
        val newestBytes = RandomAccessFile(file, "r").use { input ->
            val length = input.length()
            if (length <= maxFileBytes) {
                ByteArray(length.toInt()).also { input.readFully(it) }
            } else {
                // One byte more than the limit shows whether the cut lands on a line start.
                input.seek(length - maxFileBytes - 1)
                val tailBytes = ByteArray((maxFileBytes + 1).toInt()).also { input.readFully(it) }
                // Drop up to the first newline: a cut line would parse into a wrong time or source.
                tailBytes.copyOfRange(tailBytes.indexOf('\n'.code.toByte()) + 1, tailBytes.size)
            }
        }
        // The last segment has no newline after it: empty after a clean write, a partial line after a kill.
        return String(newestBytes, Charsets.UTF_8).split('\n').dropLast(1).mapNotNull { entryFromLine(it) }
    }

    private fun entryFromLine(line: String): AppLogEntry? {
        val fields = line.split('\t', limit = 3)
        if (fields.size != 3) return null
        val wallTimeMs = fields[0].toLongOrNull() ?: return null
        if (!SOURCE_PATTERN.matches(fields[1])) return null
        return AppLogEntry(0, wallTimeMs, fields[1], fields[2])
    }

    companion object {
        const val MAX_FILE_BYTES = 512L * 1024
        const val CURRENT_FILE_NAME = "app-log.tsv"
        const val ROTATED_FILE_NAME = "app-log.1.tsv"
        private val SOURCE_PATTERN = Regex("^[A-Za-z0-9]{1,16}$")
    }
}

internal data class AppLogHttpResponse(val status: String, val contentType: String, val body: String, val extraHeaders: String)

private const val APP_LOG_CONTENT_TYPE = "text/plain; charset=utf-8"
/** On every /log response: the log must not sit in a cache, and a browser must never render it as HTML. */
private const val APP_LOG_COMMON_HEADERS = "Cache-Control: no-store\r\nX-Content-Type-Options: nosniff\r\n"

/** [entries] as text, one per line: `yyyy-MM-dd HH:mm:ss.SSS [Source] text`, in [timeZone]. */
internal fun appLogText(entries: List<AppLogEntry>, timeZone: TimeZone): String {
    // SimpleDateFormat is not thread-safe, so one per call. minSdk 24 has no java.time without desugaring.
    val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).apply { this.timeZone = timeZone }
    return buildString {
        for (entry in entries) {
            append(dateFormat.format(Date(entry.wallTimeMs))).append(" [").append(entry.source).append("] ")
                .append(entry.text).append('\n')
        }
    }
}

/** The full /log response for [httpMethod] and the raw `after` query value (null when absent). */
internal fun appLogResponse(store: AppLogStore, httpMethod: String, afterParameter: String?, timeZone: TimeZone): AppLogHttpResponse {
    if (httpMethod != "GET") {
        return AppLogHttpResponse(
            "405 Method Not Allowed", APP_LOG_CONTENT_TYPE, "Method Not Allowed\r\n",
            APP_LOG_COMMON_HEADERS + "Allow: GET\r\n"
        )
    }
    val afterSequence = afterParameter?.toLongOrNull()?.takeIf { it >= 0 }
    if (afterParameter != null && afterSequence == null) {
        return AppLogHttpResponse(
            "400 Bad Request", APP_LOG_CONTENT_TYPE, "Bad Request: after must be a whole number of 0 or more\r\n",
            APP_LOG_COMMON_HEADERS
        )
    }
    val page = store.page(afterSequence)
    if (!page.isHistoryLoaded) {
        // Answering without the earlier processes' lines would lose them for good: the client's
        // next reads are incremental and never include them.
        return AppLogHttpResponse(
            "503 Service Unavailable", APP_LOG_CONTENT_TYPE,
            "The lines from earlier app runs are still loading. Retry in a moment.\r\n",
            APP_LOG_COMMON_HEADERS + "Retry-After: 2\r\n"
        )
    }
    return AppLogHttpResponse(
        "200 OK", APP_LOG_CONTENT_TYPE, appLogText(page.entries, timeZone),
        APP_LOG_COMMON_HEADERS + "X-Log-Session: ${page.sessionId}\r\nX-Log-Last-Sequence: ${page.lastSequence}\r\n"
    )
}

/** The process-wide app log. It lives as long as the process, so a recreated service keeps its history. */
internal object AppLog {
    const val DIRECTORY_NAME = "app-log"
    val store = AppLogStore()
    private val isWriterStarted = AtomicBoolean(false)
    val isStarted: Boolean get() = isWriterStarted.get()

    /** Starts the disk writer on [directory]. Only the first call has an effect. */
    fun start(directory: File) {
        if (isWriterStarted.compareAndSet(false, true)) store.startWriter(AppLogFile(directory))
    }

    fun record(source: String, text: String) = store.record(source, text)
}
