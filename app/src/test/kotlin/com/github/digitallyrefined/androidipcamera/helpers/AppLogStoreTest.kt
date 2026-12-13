package com.github.digitallyrefined.androidipcamera.helpers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch

class AppLogStoreTest {
    @get:Rule
    val folder = TemporaryFolder()

    private var nowMs = 0L

    private fun store(maxEntries: Int = AppLogStore.MAX_ENTRIES, maxTotalChars: Int = AppLogStore.MAX_TOTAL_CHARS) =
        AppLogStore(maxEntries, maxTotalChars, wallClockMs = { nowMs })

    private fun AppLogStore.texts() = page(null).entries.map { it.text }

    private fun AppLogStore.sequences() = page(null).entries.map { it.sequence }

    @Test
    fun `numbers lines in the order they are recorded`() {
        val store = store()
        store.record(AppLogSource.HTTP, "one")
        store.record(AppLogSource.RTSP, "two")
        store.record(AppLogSource.ONVIF, "three")
        val page = store.page(null)
        assertEquals(listOf(1L, 2L, 3L), page.entries.map { it.sequence })
        assertEquals(listOf("one", "two", "three"), page.entries.map { it.text })
        assertEquals(3L, page.lastSequence)
    }

    @Test
    fun `drops the oldest lines beyond the line limit`() {
        val store = store(maxEntries = 3)
        (1..5).forEach { store.record(AppLogSource.APP, "line $it") }
        assertEquals(listOf(3L, 4L, 5L), store.sequences())
        assertEquals(5L, store.page(null).lastSequence)
    }

    @Test
    fun `drops the oldest lines beyond the character limit`() {
        val store = store(maxTotalChars = 25)
        store.record(AppLogSource.APP, "a".repeat(10))
        store.record(AppLogSource.APP, "b".repeat(10))
        store.record(AppLogSource.APP, "c".repeat(10))
        assertEquals(listOf("b".repeat(10), "c".repeat(10)), store.texts())
    }

    @Test
    fun `keeps the newest line even when it alone passes the character limit`() {
        val store = store(maxTotalChars = 5)
        store.record(AppLogSource.APP, "a".repeat(10))
        assertEquals(listOf("a".repeat(10)), store.texts())
        store.record(AppLogSource.APP, "b".repeat(10))
        assertEquals(listOf("b".repeat(10)), store.texts())
    }

    @Test
    fun `cuts an overlong line to the line limit`() {
        val store = store()
        val longText = "word ".repeat(1_000)
        store.record(AppLogSource.APP, longText)
        val text = store.texts().single()
        assertEquals(AppLogStore.MAX_LINE_CHARS, text.length)
        assertTrue(text.endsWith("…"))
        assertEquals(longText.take(AppLogStore.MAX_LINE_CHARS - 1), text.dropLast(1))
    }

    @Test
    fun `drops the word the first cut splits, so no part of a cut-off password survives`() {
        val store = store()
        // Removing the long query shortens the line enough to bring the cut-off password within the line limit.
        val textBeforePadding = "ONVIF push subscription 0123456789abcdef -> http://nvr:8080/notify?sid="
        val textEndingAtCut = "#rtsp://admin:Secre"
        val padding = "q".repeat(AppLogStore.MAX_REDACTION_INPUT_CHARS - textBeforePadding.length - textEndingAtCut.length)
        store.record(AppLogSource.ONVIF, textBeforePadding + padding + textEndingAtCut + "t123@cam/live")
        assertEquals(listOf("ONVIF push subscription 0123456789abcdef ->…"), store.texts())
    }

    @Test
    fun `turns line breaks and tabs into spaces so one message stays one line`() {
        val store = store()
        store.record(AppLogSource.APP, "a\r\nb\tc d")
        store.record(AppLogSource.APP, "x\u0085y\u2028z\u2029w\u007Fv\u0000u")
        assertEquals(listOf("a  b c d", "x y z w v u"), store.texts())
    }

    @Test
    fun `reduces the source to letters and digits`() {
        val store = store()
        store.record("R T/SP", "first")
        store.record("", "second")
        store.record("A".repeat(40), "third")
        assertEquals(listOf("RTSP", AppLogSource.APP, "A".repeat(AppLogStore.MAX_SOURCE_CHARS)), store.page(null).entries.map { it.source })
    }

    @Test
    fun `never keeps a password, even in the memory buffer`() {
        val store = store()
        store.record(AppLogSource.HTTP, "GET /?ftp_password=Secret123&ts=1")
        val texts = store.texts()
        assertEquals(listOf("GET /?ftp_password=***&ts=1"), texts)
        assertFalse(texts.any { "Secret123" in it })
    }

    @Test
    fun `collapses a repeated line into one count line`() {
        val store = store()
        repeat(4) { store.record(AppLogSource.RTSP, "A") }
        store.record(AppLogSource.HTTP, "B")
        val entries = store.page(null).entries
        assertEquals(listOf("A", "(previous line repeated 3 more times)", "B"), entries.map { it.text })
        assertEquals(listOf(AppLogSource.RTSP, AppLogSource.RTSP, AppLogSource.HTTP), entries.map { it.source })
        assertEquals(listOf(1L, 2L, 3L), entries.map { it.sequence })
    }

    @Test
    fun `says time, not times, for a single repeat`() {
        val store = store()
        repeat(2) { store.record(AppLogSource.RTSP, "A") }
        store.record(AppLogSource.RTSP, "B")
        assertEquals(listOf("A", "(previous line repeated 1 more time)", "B"), store.texts())
    }

    @Test
    fun `records a repeated line again after the repeat window`() {
        val store = store()
        store.record(AppLogSource.RTSP, "A")
        nowMs = 1
        store.record(AppLogSource.RTSP, "A")
        nowMs = AppLogStore.REPEAT_WINDOW_MS + 1
        store.record(AppLogSource.RTSP, "A")
        assertEquals(listOf("A", "(previous line repeated 1 more time)", "A"), store.texts())
    }

    @Test
    fun `a clock set back does not stretch the repeat window`() {
        val store = store()
        nowMs = 600_000
        store.record(AppLogSource.RTSP, "A")
        nowMs = 1_000
        store.record(AppLogSource.RTSP, "A")
        assertEquals(listOf("A", "A"), store.texts())
    }

    @Test
    fun `the same text from another source is not a repeat`() {
        val store = store()
        store.record(AppLogSource.RTSP, "A")
        store.record(AppLogSource.HTTP, "A")
        assertEquals(listOf(AppLogSource.RTSP, AppLogSource.HTTP), store.page(null).entries.map { it.source })
    }

    @Test
    fun `returns only lines newer than the given sequence`() {
        val store = store()
        (1..5).forEach { store.record(AppLogSource.APP, "line $it") }
        val page = store.page(2)
        assertEquals(listOf(3L, 4L, 5L), page.entries.map { it.sequence })
        assertEquals(5L, page.lastSequence)
        assertTrue(store.page(5).entries.isEmpty())
    }

    @Test
    fun `a full page lists earlier processes' lines before this process's lines`() {
        val store = store()
        store.record(AppLogSource.APP, "current")
        store.addPreviousEntries(listOf(previousEntry("old one"), previousEntry("old two")))
        val entries = store.page(null).entries
        assertEquals(listOf("old one", "old two", "current"), entries.map { it.text })
        assertEquals(listOf(0L, 0L, 1L), entries.map { it.sequence })
        // An incremental read never returns them again.
        assertTrue(store.page(0).entries.all { it.sequence > 0 })
    }

    @Test
    fun `earlier processes' lines never push out this process's lines`() {
        val store = store(maxEntries = 3)
        store.record(AppLogSource.APP, "current one")
        store.record(AppLogSource.APP, "current two")
        store.addPreviousEntries((1..5).map { previousEntry("old $it") })
        assertEquals(listOf("old 5", "current one", "current two"), store.texts())
    }

    @Test
    fun `earlier processes' lines give way first when the buffer is full`() {
        val store = store(maxEntries = 3)
        store.addPreviousEntries(listOf(previousEntry("old")))
        store.record(AppLogSource.APP, "current one")
        store.record(AppLogSource.APP, "current two")
        assertEquals(listOf("old", "current one", "current two"), store.texts())
        store.record(AppLogSource.APP, "current three")
        assertEquals(listOf("current one", "current two", "current three"), store.texts())
    }

    @Test
    fun `many threads recording at once lose no line and share no sequence number`() {
        val store = store(maxEntries = 10_000)
        val startLatch = CountDownLatch(1)
        val threads = (0 until 8).map { threadIndex ->
            Thread {
                startLatch.await()
                repeat(1_000) { store.record(AppLogSource.APP, "thread $threadIndex line $it") }
            }.apply { start() }
        }
        startLatch.countDown()
        threads.forEach { it.join(10_000) }
        val entries = store.page(null).entries
        assertEquals(8_000, entries.size)
        assertEquals(8_000, entries.map { it.text }.toSet().size)
        assertTrue(entries.zipWithNext().all { (earlier, later) -> later.sequence > earlier.sequence })
        assertEquals(8_000L, store.page(null).lastSequence)
    }

    @Test
    fun `writer loads earlier lines and saves new lines after them`() {
        val directory = folder.newFolder("log")
        AppLogFile(directory).append(
            listOf(AppLogEntry(0, 1_000, AppLogSource.RTSP, "old one"), AppLogEntry(0, 2_000, AppLogSource.HTTP, "old two"))
        )
        val store = store()
        store.startWriter(AppLogFile(directory))
        store.record(AppLogSource.APP, "new")
        assertEquals(listOf("old one", "old two", "new"), store.texts())
        val currentFile = File(directory, AppLogFile.CURRENT_FILE_NAME)
        waitFor { currentFile.readText().contains("\tApp\tnew\n") }
        assertEquals(
            listOf("old one", "old two", "new"),
            AppLogFile(directory).storedEntries().map { it.text }
        )
    }

    @Test
    fun `full read waits for earlier lines while they load`() {
        val directory = folder.newFolder("log")
        AppLogFile(directory).append((1..200).map { AppLogEntry(0, it.toLong(), AppLogSource.CAMERA, "old $it") })
        val store = store()
        store.startWriter(AppLogFile(directory))
        val entries = store.page(null).entries
        assertEquals((1..200).map { "old $it" }, entries.map { it.text })
    }

    @Test
    fun `earlier lines are redacted again when they load`() {
        val directory = folder.newFolder("log")
        File(directory, AppLogFile.CURRENT_FILE_NAME).writeText("1000\tHTTP\tGET /?ftp_password=Secret123\n")
        val store = store()
        store.startWriter(AppLogFile(directory))
        assertEquals(listOf("GET /?ftp_password=***"), store.texts())
    }

    @Test
    fun `writer ends a partial last line before appending`() {
        val directory = folder.newFolder("log")
        val currentFile = File(directory, AppLogFile.CURRENT_FILE_NAME)
        currentFile.writeText("1000\tRTSP\tcomplete\n2000\tRTSP\tpartial")
        nowMs = 5_000
        val store = store()
        store.startWriter(AppLogFile(directory))
        store.record(AppLogSource.APP, "new")
        waitFor { currentFile.readText().contains("\tApp\tnew\n") }
        assertEquals("1000\tRTSP\tcomplete\n2000\tRTSP\tpartial\n5000\tApp\tnew\n", currentFile.readText())
        // The partial line was never complete, so it is not loaded either.
        assertEquals(listOf("complete", "new"), store.texts())
    }

    @Test
    fun `a repeat count is added once the repeat window ends, even when no other line follows`() {
        val store = store()
        val failureText = "SECURITY: Failed authentication attempt from 192.168.1.9"
        repeat(4) { store.record(AppLogSource.HTTP, failureText) }
        nowMs = AppLogStore.REPEAT_WINDOW_MS - 1
        store.addRepeatSummaryIfWindowEnded()
        assertEquals(listOf(failureText), store.texts())
        nowMs = AppLogStore.REPEAT_WINDOW_MS
        store.addRepeatSummaryIfWindowEnded()
        assertEquals(listOf(failureText, "(previous line repeated 3 more times)"), store.texts())
        assertEquals(AppLogSource.HTTP, store.page(null).entries.last().source)
        // Counting starts over: the next identical line is kept, not added to a count already written.
        store.record(AppLogSource.HTTP, failureText)
        assertEquals(listOf(failureText, "(previous line repeated 3 more times)", failureText), store.texts())
    }

    @Test
    fun `the writer adds a pending repeat count and saves it without a new line`() {
        val directory = folder.newFolder()
        val store = AppLogStore(wallClockMs = { nowMs }, repeatSummaryCheckMs = 20)
        store.startWriter(AppLogFile(directory))
        repeat(3) { store.record(AppLogSource.RTSP, "SECURITY: Refused RTSP request from blocked IP 192.168.1.9") }
        nowMs = AppLogStore.REPEAT_WINDOW_MS
        waitFor { store.texts().lastOrNull() == "(previous line repeated 2 more times)" }
        waitFor { File(directory, AppLogFile.CURRENT_FILE_NAME).readText().contains("\tRTSP\t(previous line repeated 2 more times)\n") }
    }

    private fun previousEntry(text: String) = AppLogEntry(sequence = 7, wallTimeMs = 1_000, source = AppLogSource.APP, text = text)

    private fun waitFor(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!condition() && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertTrue("condition not met in time", condition())
    }
}
