package com.github.digitallyrefined.androidipcamera.helpers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FtpUploadPolicyTest {

    @Test
    fun `remote file keeps the recording folder structure`() {
        assertEquals(
            "/AndroidIPCamera/2026/12/06/clip.mp4",
            FtpUploadPolicy.remoteFile("/AndroidIPCamera", "2026/12/06/clip.mp4"),
        )
        assertEquals(
            "/camera/2026/12/06/clip.mp4",
            FtpUploadPolicy.remoteFile("/camera/", "/2026/12/06/clip.mp4"),
        )
        assertEquals(
            "/AndroidIPCamera/clip.mp4",
            FtpUploadPolicy.remoteFile("", "clip.mp4"),
        )
    }

    @Test
    fun `directories are returned root first`() {
        assertEquals(
            listOf("/AndroidIPCamera", "/AndroidIPCamera/2026", "/AndroidIPCamera/2026/12", "/AndroidIPCamera/2026/12/06"),
            FtpUploadPolicy.remoteDirectories("/AndroidIPCamera", "2026/12/06/clip.mp4"),
        )
    }

    @Test
    fun `work names are stable and path-specific`() {
        val a = FtpUploadPolicy.workName("2026/12/06/a.mp4")
        val b = FtpUploadPolicy.workName("2026/12/06/a.mp4")
        val c = FtpUploadPolicy.workName("2026/12/06/b.mp4")
        assertEquals(a, b)
        assertTrue(a != c)
        assertTrue(a.startsWith("ftp-"))
    }
}
