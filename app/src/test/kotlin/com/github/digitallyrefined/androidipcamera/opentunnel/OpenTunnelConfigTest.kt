package com.github.digitallyrefined.androidipcamera.opentunnel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OpenTunnelConfigTest {
    @Test
    fun normalizesServerUrls() {
        assertEquals("https://opentunnel.xyz", OpenTunnelConfig.normalizeApiUrl("https://opentunnel.xyz/"))
        assertEquals("https://tunnel.example.com:8443", OpenTunnelConfig.normalizeApiUrl(" HTTPS://Tunnel.Example.com:8443/ "))
        assertEquals("http://127.0.0.1:8080", OpenTunnelConfig.normalizeApiUrl("http://127.0.0.1:8080"))
    }

    @Test
    fun rejectsUnusableServerUrls() {
        assertNull(OpenTunnelConfig.normalizeApiUrl(""))
        assertNull(OpenTunnelConfig.normalizeApiUrl("opentunnel.xyz"))
        assertNull(OpenTunnelConfig.normalizeApiUrl("ftp://opentunnel.xyz"))
        assertNull(OpenTunnelConfig.normalizeApiUrl("https://opentunnel.xyz/base"))
    }

    @Test
    fun normalizesTunnelNames() {
        assertEquals("ip-cam", OpenTunnelConfig.DEFAULT_TUNNEL_NAME)
        assertEquals("@", OpenTunnelConfig.ROOT_TUNNEL_NAME)
        assertEquals("ip-cam", OpenTunnelConfig.normalizeTunnelName("ip-cam"))
        assertEquals("@", OpenTunnelConfig.normalizeTunnelName(""))
        assertEquals("@", OpenTunnelConfig.normalizeTunnelName("   "))
        assertEquals("@", OpenTunnelConfig.normalizeTunnelName("@"))
        assertEquals("@", OpenTunnelConfig.normalizeTunnelName(" \t@ "))
        assertEquals("cam-7f3a9c", OpenTunnelConfig.normalizeTunnelName("  Cam-7F3A9C  "))
        assertEquals("front-door-2", OpenTunnelConfig.normalizeTunnelName("front-door-2"))
    }

    @Test
    fun rejectsInvalidTunnelNames() {
        assertNull(OpenTunnelConfig.normalizeTunnelName("-cam"))
        assertNull(OpenTunnelConfig.normalizeTunnelName("cam-"))
        assertNull(OpenTunnelConfig.normalizeTunnelName("cam_1"))
        assertNull(OpenTunnelConfig.normalizeTunnelName("cam.example"))
        assertNull(OpenTunnelConfig.normalizeTunnelName("a".repeat(64)))
    }
}
