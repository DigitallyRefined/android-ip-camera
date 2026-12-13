package com.github.digitallyrefined.androidipcamera.helpers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AppLogFileTest {
    @get:Rule
    val folder = TemporaryFolder()

    private fun entry(index: Int, source: String = AppLogSource.RTSP) =
        AppLogEntry(0, 1_000L + index, source, "line $index")

    private fun lineByteCount(entry: AppLogEntry) = "${entry.wallTimeMs}\t${entry.source}\t${entry.text}\n".toByteArray(Charsets.UTF_8).size

    @Test
    fun `reads back appended lines in order`() {
        val directory = File(folder.root, "log")
        val file = AppLogFile(directory)
        file.append(listOf(entry(1), entry(2, AppLogSource.HTTP)))
        file.append(listOf(entry(3, AppLogSource.CAMERA)))
        assertEquals(listOf(entry(1), entry(2, AppLogSource.HTTP), entry(3, AppLogSource.CAMERA)), file.storedEntries())
        assertEquals(
            "1001\tRTSP\tline 1\n1002\tHTTP\tline 2\n1003\tCamera\tline 3\n",
            File(directory, AppLogFile.CURRENT_FILE_NAME).readText()
        )
    }

    @Test
    fun `starts a new file when the current one would pass the size limit`() {
        val directory = folder.newFolder("log")
        val file = AppLogFile(directory, maxFileBytes = 200)
        // About 18 bytes a line: 15 lines pass 200 bytes.
        (1..15).forEach { file.append(listOf(entry(it))) }
        assertTrue(File(directory, AppLogFile.ROTATED_FILE_NAME).isFile)
        assertTrue(File(directory, AppLogFile.CURRENT_FILE_NAME).length() <= 200)
    }

    @Test
    fun `keeps at most two files, each within the size limit`() {
        val directory = folder.newFolder("log")
        val file = AppLogFile(directory, maxFileBytes = 200)
        val appendedEntries = (1..100).map { entry(it) }
        appendedEntries.chunked(3).forEach { file.append(it) }
        val names = directory.listFiles()!!.map { it.name }.sorted()
        assertEquals(listOf(AppLogFile.ROTATED_FILE_NAME, AppLogFile.CURRENT_FILE_NAME).sorted(), names)
        directory.listFiles()!!.forEach { assertTrue("${it.name} is ${it.length()} bytes", it.length() <= 200) }
        val storedEntries = file.storedEntries()
        assertTrue(storedEntries.size > 1)
        assertEquals(appendedEntries.takeLast(storedEntries.size), storedEntries)
    }

    @Test
    fun `skips a partial last line and malformed lines`() {
        val directory = folder.newFolder("log")
        File(directory, AppLogFile.CURRENT_FILE_NAME).writeText(
            "1000\tRTSP\tgood one\n" +
                "abc\tRTSP\tx\n" +
                "1\tR T\tx\n" +
                "1\tRTSP\n" +
                "1\tABCDEFGHIJKLMNOPQ\tx\n" +
                "\n" +
                "2000\tHTTP\tgood\ttwo\n" +
                "3000\tRTSP\tcut off"
        )
        assertEquals(
            listOf(AppLogEntry(0, 1_000, "RTSP", "good one"), AppLogEntry(0, 2_000, "HTTP", "good\ttwo")),
            AppLogFile(directory).storedEntries()
        )
    }

    @Test
    fun `reads only the newest bytes of an oversized file`() {
        val directory = folder.newFolder("log")
        val currentFile = File(directory, AppLogFile.CURRENT_FILE_NAME)
        // Lines of different lengths, so the cut lands inside a line.
        val writtenEntries = (1..60).map { AppLogEntry(0, it.toLong(), AppLogSource.APP, "x".repeat(it % 7)) }
        currentFile.writeText(writtenEntries.joinToString("") { "${it.wallTimeMs}\t${it.source}\t${it.text}\n" })
        assertTrue(currentFile.length() >= 3 * 100)
        val storedEntries = AppLogFile(directory, maxFileBytes = 100).storedEntries()
        assertTrue(storedEntries.isNotEmpty())
        assertTrue(storedEntries.sumOf { lineByteCount(it) } <= 100)
        assertEquals(writtenEntries.takeLast(storedEntries.size), storedEntries)

        // A cut that lands exactly on a line start keeps that whole line.
        val equalLengthEntries = (10..39).map { AppLogEntry(0, it.toLong(), AppLogSource.APP, "even-line") }
        currentFile.writeText(equalLengthEntries.joinToString("") { "${it.wallTimeMs}\t${it.source}\t${it.text}\n" })
        val equalLineByteCount = lineByteCount(equalLengthEntries.first())
        assertEquals(equalLengthEntries.takeLast(10), AppLogFile(directory, maxFileBytes = 10L * equalLineByteCount).storedEntries())
    }

    @Test
    fun `reads nothing when no file exists yet`() {
        assertEquals(emptyList<AppLogEntry>(), AppLogFile(File(folder.root, "missing")).storedEntries())
    }
}
