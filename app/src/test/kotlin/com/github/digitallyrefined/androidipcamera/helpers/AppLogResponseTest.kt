package com.github.digitallyrefined.androidipcamera.helpers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.TimeZone

class AppLogResponseTest {
    private val utc = TimeZone.getTimeZone("UTC")
    private var nowMs = 0L
    private val store = AppLogStore(wallClockMs = { nowMs }, sessionId = "1765500000000")

    private fun recordTwoLines() {
        nowMs = 1_000
        store.record(AppLogSource.RTSP, "first")
        nowMs = 2_500
        store.record(AppLogSource.HTTP, "second")
    }

    @Test
    fun `formats each line with time, source and text`() {
        assertEquals(
            "1970-01-01 00:00:00.000 [RTSP] hello\n",
            appLogText(listOf(AppLogEntry(1, 0, AppLogSource.RTSP, "hello")), utc)
        )
    }

    @Test
    fun `full read returns every line with session and last sequence headers`() {
        recordTwoLines()
        val response = appLogResponse(store, "GET", null, utc)
        assertEquals("200 OK", response.status)
        assertEquals("1970-01-01 00:00:01.000 [RTSP] first\n1970-01-01 00:00:02.500 [HTTP] second\n", response.body)
        assertTrue(response.extraHeaders, response.extraHeaders.contains("X-Log-Session: 1765500000000\r\n"))
        assertTrue(response.extraHeaders, response.extraHeaders.contains("X-Log-Last-Sequence: 2\r\n"))
    }

    @Test
    fun `incremental read returns only newer lines`() {
        recordTwoLines()
        val response = appLogResponse(store, "GET", "1", utc)
        assertEquals("200 OK", response.status)
        assertEquals("1970-01-01 00:00:02.500 [HTTP] second\n", response.body)
        assertTrue(response.extraHeaders, response.extraHeaders.contains("X-Log-Last-Sequence: 2\r\n"))
        assertEquals("", appLogResponse(store, "GET", "2", utc).body)
    }

    @Test
    fun `rejects an after value that is not a whole number of zero or more`() {
        recordTwoLines()
        listOf("x", "-1", "1.5", "").forEach { after ->
            val response = appLogResponse(store, "GET", after, utc)
            assertEquals("after=$after", "400 Bad Request", response.status)
            assertEquals("Bad Request: after must be a whole number of 0 or more\r\n", response.body)
        }
    }

    @Test
    fun `refuses methods other than GET`() {
        listOf("HEAD", "POST").forEach { method ->
            val response = appLogResponse(store, method, null, utc)
            assertEquals(method, "405 Method Not Allowed", response.status)
            assertTrue(response.extraHeaders, response.extraHeaders.contains("Allow: GET\r\n"))
        }
    }

    @Test
    fun `is never cached and never sniffed as html`() {
        recordTwoLines()
        listOf(
            appLogResponse(store, "GET", null, utc),
            appLogResponse(store, "GET", "x", utc),
            appLogResponse(store, "POST", null, utc),
        ).forEach { response ->
            assertTrue(response.extraHeaders, response.extraHeaders.contains("Cache-Control: no-store\r\n"))
            assertTrue(response.extraHeaders, response.extraHeaders.contains("X-Content-Type-Options: nosniff\r\n"))
            assertTrue(response.contentType, response.contentType.startsWith("text/plain"))
            assertTrue(response.extraHeaders, !response.extraHeaders.contains("Access-Control-Allow-Origin"))
        }
    }
}
