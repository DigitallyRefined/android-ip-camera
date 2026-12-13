package com.github.digitallyrefined.androidipcamera.helpers

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException

/** Covers how the HTTP server keeps a client that rejects its certificate from flooding the app log. */
class StreamingServerTlsLogTest {
    private val certificateUnknownMessage =
        "Read error: ssl=0x7ce0dd0d18: Failure in SSL library, usually a protocol error " +
            "error:10000416:SSL routines:OPENSSL_internal:SSLV3_ALERT_CERTIFICATE_UNKNOWN " +
            "(external/boringssl/src/ssl/tls_record.cc:572 0x7da0e17d70:0x00000003)"

    @Test
    fun `recognizes a client that rejected the certificate`() {
        assertTrue(isTlsClientCertificateRejection(SSLHandshakeException(certificateUnknownMessage)))
        assertTrue(isTlsClientCertificateRejection(SSLException(certificateUnknownMessage)))
    }

    @Test
    fun `recognizes a wrapped client certificate rejection`() {
        assertTrue(
            isTlsClientCertificateRejection(
                IOException("read failed", SSLException(certificateUnknownMessage))
            )
        )
    }

    @Test
    fun `keeps logging other connection failures`() {
        assertFalse(isTlsClientCertificateRejection(IOException("Connection reset by peer")))
        assertFalse(
            isTlsClientCertificateRejection(
                SSLException("Read error: error:10000410:SSL routines:OPENSSL_internal:SSLV3_ALERT_HANDSHAKE_FAILURE")
            )
        )
    }

    @Test
    fun `keeps logging certificate problems the server can report normally`() {
        assertFalse(
            isTlsClientCertificateRejection(
                SSLException("Read error: error:10000445:SSL routines:OPENSSL_internal:SSLV3_ALERT_CERTIFICATE_EXPIRED")
            )
        )
    }

    @Test
    fun `logs a client certificate rejection once per interval`() {
        var nowMs = 1_000L
        val intervalMs = 15 * 60 * 1000L
        val throttle = RepeatedFailureLogThrottle(intervalMs) { nowMs }

        assertTrue(throttle.shouldLog("192.168.1.2"))
        assertFalse(throttle.shouldLog("192.168.1.2"))
        assertTrue(throttle.shouldLog("192.168.1.3"))

        nowMs += intervalMs - 1
        assertFalse(throttle.shouldLog("192.168.1.2"))
        nowMs += 1
        assertTrue(throttle.shouldLog("192.168.1.2"))
    }

    @Test
    fun `reports a failure again after the wall clock is set back`() {
        var nowMs = 1_000_000L
        val throttle = RepeatedFailureLogThrottle(60_000L) { nowMs }

        assertTrue(throttle.shouldLog("camera"))
        nowMs = 500_000L
        assertTrue(throttle.shouldLog("camera"))
    }
}
