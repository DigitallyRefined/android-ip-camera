package com.github.digitallyrefined.androidipcamera.helpers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.Date

class RecordingsHelperTest {
    @Test
    fun `accepts plain recording file names`() {
        assertTrue(RecordingsHelper.isValidFileName("ipcam_20260821_093000.mp4"))
        assertTrue(RecordingsHelper.isValidFileName("clip (1).mp4"))
        assertTrue(RecordingsHelper.isValidFileName("a+b&c.mp4"))
    }

    @Test
    fun `rejects path traversal and separators`() {
        assertFalse(RecordingsHelper.isValidFileName("../secret.txt"))
        assertFalse(RecordingsHelper.isValidFileName("foo/bar.mp4"))
        assertFalse(RecordingsHelper.isValidFileName("foo\\bar.mp4"))
        assertFalse(RecordingsHelper.isValidFileName("/etc/passwd"))
        assertFalse(RecordingsHelper.isValidFileName(".."))
        assertFalse(RecordingsHelper.isValidFileName("."))
    }

    @Test
    fun `rejects blank names and control characters`() {
        assertFalse(RecordingsHelper.isValidFileName(""))
        assertFalse(RecordingsHelper.isValidFileName("   "))
        assertFalse(RecordingsHelper.isValidFileName("bad\u0000name.mp4"))
        assertFalse(RecordingsHelper.isValidFileName("bad\r\nInjected-Header: 1"))
    }

    @Test
    fun `normalizes nested recording paths`() {
        assertEquals("", RecordingsHelper.normalizeRelativePath(null))
        assertEquals("", RecordingsHelper.normalizeRelativePath(""))
        assertEquals("2026", RecordingsHelper.normalizeRelativePath("2026"))
        assertEquals("2026/11/09", RecordingsHelper.normalizeRelativePath("2026/11/09"))
        assertEquals("2026/11/09", RecordingsHelper.normalizeRelativePath("2026/11/09/"))
        assertEquals("2026/11/09/clip.mp4", RecordingsHelper.normalizeRelativePath("2026/11/09/clip.mp4"))
    }

    @Test
    fun `rejects unsafe relative paths`() {
        assertNull(RecordingsHelper.normalizeRelativePath("/2026/11/09"))
        assertNull(RecordingsHelper.normalizeRelativePath("../secret.mp4"))
        assertNull(RecordingsHelper.normalizeRelativePath("2026/../../secret.mp4"))
        assertNull(RecordingsHelper.normalizeRelativePath("2026\\11\\09\\clip.mp4"))
        assertNull(RecordingsHelper.normalizeRelativePath("2026/11/09/bad\u0000name.mp4"))
    }

    @Test
    fun `storage cleanup leaves space below the limit alone`() {
        // 100 GB drive, 20 GB free: 80% used, below the default 90% limit.
        assertEquals(0L, RecordingsHelper.bytesToFree(100_000_000_000, 20_000_000_000, 90))
        assertFalse(RecordingsHelper.shouldTrim(100_000_000_000, 20_000_000_000, 90))
    }

    @Test
    fun `storage cleanup targets the free space needed at the limit`() {
        // 100 GB drive, 5 GB free at 95% used: keep 10 GB free, so free 5 GB.
        assertEquals(5_000_000_000L, RecordingsHelper.bytesToFree(100_000_000_000, 5_000_000_000, 90))
        assertTrue(RecordingsHelper.shouldTrim(100_000_000_000, 5_000_000_000, 90))
    }

    @Test
    fun `storage cleanup treats a full drive as needing all recordings gone`() {
        assertEquals(10_000_000_000L, RecordingsHelper.bytesToFree(100_000_000_000, 0, 90))
        assertEquals(0L, RecordingsHelper.bytesToFree(0, 0, 90))
    }

    @Test
    fun `storage limit is clamped to a sane range`() {
        // Below 1% clamps to 1 (keep 99% free); above 99 clamps to 99 (keep 1% free).
        assertEquals(98L, RecordingsHelper.bytesToFree(100, 1, -5))
        assertEquals(1L, RecordingsHelper.bytesToFree(100, 0, 200))
    }

    @Test
    fun `parses retention days`() {
        assertEquals(0, RecordingsHelper.parseRetentionDays("0"))
        assertEquals(30, RecordingsHelper.parseRetentionDays(" 30 "))
        assertEquals(3650, RecordingsHelper.parseRetentionDays("3650"))
        assertNull(RecordingsHelper.parseRetentionDays(null))
        assertNull(RecordingsHelper.parseRetentionDays(""))
        assertNull(RecordingsHelper.parseRetentionDays("-1"))
        assertNull(RecordingsHelper.parseRetentionDays("3651"))
        assertNull(RecordingsHelper.parseRetentionDays("7 days"))
    }

    private fun localDate(year: Int, month: Int, day: Int, hour: Int = 12): Date =
        Calendar.getInstance().apply {
            clear()
            set(year, month - 1, day, hour, 0)
        }.time

    @Test
    fun `retention cutoff keeps the last N days`() {
        // 30 days before Nov 17: the Oct 18 folder is kept, Oct 17 and older go.
        assertEquals("20261018", RecordingsHelper.retentionCutoff(localDate(2026, 11, 17), 30))
        assertEquals("20261116", RecordingsHelper.retentionCutoff(localDate(2026, 11, 17, 0), 1))
    }

    @Test
    fun `retention cutoff crosses month and year boundaries`() {
        assertEquals("20261225", RecordingsHelper.retentionCutoff(localDate(2027, 1, 1), 7))
        assertEquals("20280229", RecordingsHelper.retentionCutoff(localDate(2028, 3, 1), 1))
    }

    @Test
    fun `expired day folders use the fake clock and skip the active clip`() {
        // Fake clock: Nov 18 2026 with one day kept means only Nov 17 is the cutoff.
        val cutoff = RecordingsHelper.retentionCutoff(localDate(2026, 11, 18), 1)
        assertEquals("20261117", cutoff)

        val tree = mapOf(
            "2025" to mapOf("12" to listOf("31")),
            "2026" to mapOf("11" to listOf("09", "10", "16", "17", "18")),
            "notes" to mapOf("11" to listOf("01")),
        )
        assertEquals(
            listOf("2025/12/31", "2026/11/09", "2026/11/10", "2026/11/16"),
            RecordingsHelper.expiredDayFolders(tree, cutoff),
        )
        // The active continuous-recording segment protects its whole day folder.
        assertEquals(
            listOf("2025/12/31", "2026/11/09", "2026/11/16"),
            RecordingsHelper.expiredDayFolders(tree, cutoff, keepPath = "2026/11/10/clip-continuous.mp4"),
        )
        // Passing the day folder itself has the same effect.
        assertEquals(
            listOf("2025/12/31", "2026/11/09", "2026/11/16"),
            RecordingsHelper.expiredDayFolders(tree, cutoff, keepPath = "2026/11/10"),
        )
    }

    @Test
    fun `retention only matches app-created recording names`() {
        assertTrue(RecordingsHelper.isRetentionRecording("2026-11-17-101500-manual.mp4"))
        assertTrue(RecordingsHelper.isRetentionRecording("2026-11-17-101500-motion-person-dog.mp4"))
        assertTrue(RecordingsHelper.isRetentionRecording("2026-11-17-101500-continuous.mp4"))
        assertTrue(RecordingsHelper.isRetentionRecording("2026-11-17-101500-scheduled.mp4"))
        assertTrue(RecordingsHelper.isRetentionRecording("2026-11-17-101500-manual (1).mp4"))
        assertTrue(RecordingsHelper.isRetentionRecording("ipcam_20261117_101500.mp4"))
        assertTrue(RecordingsHelper.isRetentionRecording("IPCAM_20261117_101500.MP4"))

        // User files, foreign videos and malformed names must never be auto-deleted.
        assertFalse(RecordingsHelper.isRetentionRecording("clip.mp4"))
        assertFalse(RecordingsHelper.isRetentionRecording("holiday-2026-11-17-101500-manual.mp4"))
        assertFalse(RecordingsHelper.isRetentionRecording("2026-11-17-101500-other.mp4"))
        assertFalse(RecordingsHelper.isRetentionRecording("2026-11-17-101500-manual.txt"))
        assertFalse(RecordingsHelper.isRetentionRecording("2026-11-17-101500-manual.mp4.bak"))
        assertFalse(RecordingsHelper.isRetentionRecording("notes.txt"))
        assertFalse(RecordingsHelper.isRetentionRecording("../2026-11-17-101500-manual.mp4"))
    }

    @Test
    fun `retention selection skips directories, user files, active and pending clips`() {
        val entries = listOf(
            RecordingsHelper.RecordingEntry("2026-11-17-101500-manual.mp4", 10, 0, false),
            RecordingsHelper.RecordingEntry("2026-11-17-101501-motion.mp4", 10, 0, false),
            RecordingsHelper.RecordingEntry("2026-11-17-101502-continuous.mp4", 10, 0, false),
            RecordingsHelper.RecordingEntry("my-photo.jpg", 10, 0, false),
            RecordingsHelper.RecordingEntry("clip.mp4", 10, 0, false),
            RecordingsHelper.RecordingEntry("2026-11-17-101503-manual.mp4", 0, 0, true),
            RecordingsHelper.RecordingEntry("nested-dir", 0, 0, true),
        )
        val selection = RecordingsHelper.selectRetentionClips(
            entries = entries,
            dayPath = "2026/11/17",
            activePath = "2026/11/17/2026-11-17-101501-motion.mp4",
            isPendingUpload = { it == "2026/11/17/2026-11-17-101502-continuous.mp4" },
        )
        assertEquals(listOf("2026/11/17/2026-11-17-101500-manual.mp4"), selection.delete)
        assertEquals(
            listOf(
                "2026/11/17/2026-11-17-101501-motion.mp4",
                "2026/11/17/2026-11-17-101502-continuous.mp4",
            ),
            selection.kept,
        )
    }

    @Test
    fun `empty expired day folder is removable only when empty and inactive`() {
        assertTrue(RecordingsHelper.canRemoveEmptyDayFolder(emptyList(), "2026/11/10", null))
        assertTrue(
            RecordingsHelper.canRemoveEmptyDayFolder(
                emptyList(), "2026/11/10", "2026/11/11/2026-11-11-101500-manual.mp4"
            )
        )
        assertFalse(
            RecordingsHelper.canRemoveEmptyDayFolder(
                emptyList(), "2026/11/10", "2026/11/10/2026-11-10-101500-manual.mp4"
            )
        )
        assertFalse(RecordingsHelper.canRemoveEmptyDayFolder(emptyList(), "2026/11/10", "2026/11/10"))
        assertFalse(
            RecordingsHelper.canRemoveEmptyDayFolder(
                listOf(RecordingsHelper.RecordingEntry("photo.jpg", 1, 0, false)),
                "2026/11/10",
                null,
            )
        )
        assertFalse(RecordingsHelper.canRemoveEmptyDayFolder(null, "2026/11/10", null))
    }

    @Test
    fun `expired day folders ignore names that are not dates`() {
        val tree = mapOf(
            "2026" to mapOf(
                "11" to listOf("09", "9", "backup"),
                "1" to listOf("01"),
            ),
            "tmp" to mapOf("11" to listOf("01")),
            "2027" to mapOf("01" to listOf("01")),
        )
        assertEquals(
            listOf("2026/11/09"),
            RecordingsHelper.expiredDayFolders(tree, cutoff = "20261117"),
        )
    }
}
