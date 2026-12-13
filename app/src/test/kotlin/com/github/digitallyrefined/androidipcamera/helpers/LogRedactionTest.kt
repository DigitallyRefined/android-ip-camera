package com.github.digitallyrefined.androidipcamera.helpers

import org.junit.Assert.assertEquals
import org.junit.Test

class LogRedactionTest {
    @Test
    fun `hides user and password in urls`() {
        assertEquals(
            "rtsp://***@192.168.1.5:8554/live",
            LogRedaction.redactedText("rtsp://admin:Secret123@192.168.1.5:8554/live")
        )
        // A password that contains @ must not leave its tail behind.
        assertEquals("http://***@nvr.local/notify", LogRedaction.redactedText("http://u:p@ss@nvr.local/notify"))
    }

    @Test
    fun `hides query strings in urls`() {
        assertEquals("http://nvr/x?***", LogRedaction.redactedText("http://nvr/x?token=abc&id=1"))
    }

    @Test
    fun `hides authorization header values`() {
        assertEquals("Authorization: ***", LogRedaction.redactedText("Authorization: Basic YWRtaW46U2VjcmV0MTIz"))
        assertEquals("proxy-authorization=***", LogRedaction.redactedText("proxy-authorization=Basic YWRtaW46U2VjcmV0MTIz"))
        // As a quoted JSON key, even with a value too short for the Basic rule.
        assertEquals("\"Authorization\":***", LogRedaction.redactedText("\"Authorization\":\"Basic dTpw\""))
        assertEquals("{\"authorization\": ***", LogRedaction.redactedText("{\"authorization\": \"basic dTpwYXNz\"}"))
    }

    @Test
    fun `hides basic and bearer credentials`() {
        assertEquals("Bearer ***", LogRedaction.redactedText("Bearer eyJhbGciOiJIUzI1NiJ9.abc"))
        assertEquals("sent Basic ***", LogRedaction.redactedText("sent Basic YWRtaW46U2VjcmV0MTIz"))
    }

    @Test
    fun `hides short and lowercase basic and bearer credentials`() {
        assertEquals("Bearer ***", LogRedaction.redactedText("Bearer abc123"))
        assertEquals("sent bearer ***", LogRedaction.redactedText("sent bearer abcdefghijkl"))
        assertEquals("BASIC ***", LogRedaction.redactedText("BASIC dTpw"))
    }

    @Test
    fun `hides quoted values with escaped quotes or no closing quote`() {
        // An escaped quote must not end the value early and leave the rest of the password behind.
        assertEquals("{\"password\":***}", LogRedaction.redactedText("{\"password\":\"ab\\\"Secret123\"}"))
        assertEquals("secret=*** next", LogRedaction.redactedText("secret='it\\'s hidden' next"))
        // A value cut off before its closing quote is hidden to the end of the line.
        assertEquals("password=***", LogRedaction.redactedText("password=\"abc def ghi"))
        assertEquals("token=***", LogRedaction.redactedText("token='abc def"))
    }

    @Test
    fun `a quoted value made of escapes up to the input limit is still redacted`() {
        // Each escape repeats a group once: this is the worst case for that group, at the longest
        // input a line can reach.
        val text = "password=\"" + "\\\"".repeat((AppLogStore.MAX_REDACTION_INPUT_CHARS - 10) / 2)
        assertEquals("password=***", LogRedaction.redactedText(text))
    }

    @Test
    fun `hides digest parameters`() {
        assertEquals(
            "Digest ***",
            LogRedaction.redactedText("Digest username=\"admin\", nonce=\"5f2a9c\", response=\"0d1e2f3a4b5c\"")
        )
    }

    @Test
    fun `hides password, secret and token values`() {
        assertEquals("/?ftp_password=***&ts=1", LogRedaction.redactedText("/?ftp_password=hunter2&ts=1"))
        assertEquals("{\"password\":***}", LogRedaction.redactedText("{\"password\":\"x\"}"))
        assertEquals("access_token: ***", LogRedaction.redactedText("access_token: abc"))
        assertEquals("api-key=***", LogRedaction.redactedText("api-key=abc"))
        assertEquals("signature=***", LogRedaction.redactedText("signature=abc"))
        assertEquals("session_id=***", LogRedaction.redactedText("session_id=abc"))
        assertEquals("FTP_PASS=***", LogRedaction.redactedText("FTP_PASS=hunter2"))
        assertEquals("pass=***", LogRedaction.redactedText("pass=hunter2"))
        assertEquals("passphrase=***", LogRedaction.redactedText("passphrase=hunter2"))
        // A key that only starts with "pass" is not a secret.
        assertEquals("ftp_passive=true", LogRedaction.redactedText("ftp_passive=true"))
        // The whole key stays readable, whatever comes before the secret word.
        assertEquals("onvif.client_secret=*** ok", LogRedaction.redactedText("onvif.client_secret=abc ok"))
    }

    @Test
    fun `hides pem blocks`() {
        assertEquals(
            "key [PEM block removed] loaded",
            LogRedaction.redactedText("key -----BEGIN PRIVATE KEY----- MIIEvQIBADANBg -----END PRIVATE KEY----- loaded")
        )
        // A block cut off before its END line is removed to the end of the text.
        assertEquals("[PEM block removed]", LogRedaction.redactedText("-----BEGIN CERTIFICATE----- MIIDdzCCAl"))
    }

    @Test
    fun `keeps the app's ordinary log lines unchanged`() {
        listOf(
            "SECURITY: Failed RTSP authentication attempt from 192.168.1.20",
            "RTSP client 192.168.1.20 playing (video over TCP)",
            "Server started on port 4444 (HTTPS)",
            "Certificate loading failed: keystore password was incorrect",
            "SECURITY: RTSP connection rejected - authentication credentials not configured",
            "ONVIF GetProfiles from 192.168.1.30",
            "ONVIF PullMessages from 192.168.1.30 timeout=10000ms waited=10002ms -> 0 []",
            "File download aborted (2026/11/09/2026-11-09-093000-manual.mp4): Broken pipe",
            "Camera 0 zoom info: CONTROL_ZOOM_RATIO_RANGE=[1.0,10.0], LENS_INFO_AVAILABLE_FOCAL_LENGTHS=4.38, " +
                "effectiveFocal=0.6, groupMaxEffectiveFocal=0.6, focalDerivedMin=<none>, computedMinZoom=1.0, computedMaxZoom=10.0",
            "Streaming wake lock released; Android may now suspend or freeze the app",
            "RTSP client 192.168.1.20 left without playing after 5.2 s (3 requests, last DESCRIBE -> 200 OK)",
        ).forEach { line -> assertEquals(line, LogRedaction.redactedText(line)) }
    }
}
