package com.github.digitallyrefined.androidipcamera.helpers

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ViewOnlyAccessTest {
    @Test
    fun `view-only can load the page and stream`() {
        assertTrue(viewOnlyAllowsRequest("GET", "/"))
        assertTrue(viewOnlyAllowsRequest("GET", ""))
        assertTrue(viewOnlyAllowsRequest("GET", "/ui/strings.json"))
        assertTrue(viewOnlyAllowsRequest("GET", "/info.json"))
        assertTrue(viewOnlyAllowsRequest("GET", "/video/mjpeg"))
        assertTrue(viewOnlyAllowsRequest("GET", "/video/mjpeg?cacheBust=123"))
        assertTrue(viewOnlyAllowsRequest("GET", "/video/h264"))
        assertTrue(viewOnlyAllowsRequest("GET", "/video/h264?cacheBust=123"))
        assertTrue(viewOnlyAllowsRequest("GET", "/video/snapshot"))
        assertTrue(viewOnlyAllowsRequest("GET", "/video/snapshot?camera=0"))
        assertTrue(viewOnlyAllowsRequest("GET", "/video/snapshot?camera=0&cacheBust=123"))
        assertTrue(viewOnlyAllowsRequest("GET", "/audio"))
        assertTrue(viewOnlyAllowsRequest("GET", "/audio?cacheBust=123"))
        assertTrue(viewOnlyAllowsRequest("GET", "/audio/raw"))
        assertTrue(viewOnlyAllowsRequest("GET", "/record/status"))
        assertTrue(viewOnlyAllowsRequest("GET", "/info.json?cacheBust=123"))
        assertTrue(viewOnlyAllowsRequest("GET", "/ui/strings.json?cacheBust=123"))
    }

    @Test
    fun `view-only can browse play and download recordings`() {
        assertTrue(viewOnlyAllowsRequest("GET", "/files"))
        assertTrue(viewOnlyAllowsRequest("GET", "/files.json?dir="))
        assertTrue(viewOnlyAllowsRequest("GET", "/files.json?dir=2026-12-11"))
        assertTrue(viewOnlyAllowsRequest("GET", "/files/video.mp4"))
        assertTrue(viewOnlyAllowsRequest("HEAD", "/files/video.mp4"))
        assertTrue(viewOnlyAllowsRequest("GET", "/files/2026-12-11/video.mp4"))
    }

    @Test
    fun `view-only cannot send control queries or change methods`() {
        assertFalse(viewOnlyAllowsRequest("GET", "/?zoom=2"))
        assertFalse(viewOnlyAllowsRequest("GET", "/?resetCamera=0"))
        assertFalse(viewOnlyAllowsRequest("POST", "/video/mjpeg"))
        assertFalse(viewOnlyAllowsRequest("POST", "/audio/upload"))
        assertFalse(viewOnlyAllowsRequest("GET", "/control/start"))
        assertFalse(viewOnlyAllowsRequest("GET", "/control/stop"))
    }

    @Test
    fun `view-only cannot start stop or delete recordings`() {
        assertFalse(viewOnlyAllowsRequest("POST", "/record/start"))
        assertFalse(viewOnlyAllowsRequest("POST", "/record/stop"))
        assertFalse(viewOnlyAllowsRequest("DELETE", "/files"))
        assertFalse(viewOnlyAllowsRequest("DELETE", "/files.json?dir="))
        assertFalse(viewOnlyAllowsRequest("DELETE", "/files/video.mp4"))
        assertFalse(viewOnlyAllowsRequest("POST", "/files/video.mp4"))
    }

    @Test
    fun `view-only cannot read the app log`() {
        // Refused before routing, so a view-only login gets 403 from /log.
        assertFalse(viewOnlyAllowsRequest("GET", "/log"))
        assertFalse(viewOnlyAllowsRequest("GET", "/log?after=3"))
    }
}
