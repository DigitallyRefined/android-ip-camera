package com.github.digitallyrefined.androidipcamera.helpers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The TLS warning throttle must silence each noisy client without hiding the others. */
class TlsWarningThrottleTest {
    private val interval = 30_000_000_000L
    private var now = 0L

    private fun throttle(maxClients: Int = 64) = TlsWarningThrottle(interval, maxClients) { now }

    @Test
    fun `different clients are each reported`() {
        val throttle = throttle()
        assertTrue("first client must be reported", throttle.allow("10.0.0.1"))
        assertTrue("second client must not be throttled by the first", throttle.allow("10.0.0.2"))
    }

    @Test
    fun `the same client is reported once per window`() {
        val throttle = throttle()
        assertTrue(throttle.allow("10.0.0.1"))
        assertFalse(throttle.allow("10.0.0.1"))
        now += interval - 1
        assertFalse("still inside the window", throttle.allow("10.0.0.1"))
        now += 1
        assertTrue("a new window reports it again", throttle.allow("10.0.0.1"))
    }

    @Test
    fun `a noisy client does not suppress other clients`() {
        val throttle = throttle()
        assertTrue(throttle.allow("10.0.0.1"))
        repeat(50) { assertFalse(throttle.allow("10.0.0.1")) }
        assertTrue(throttle.allow("10.0.0.2"))
    }

    @Test
    fun `stale entries are pruned after the window`() {
        val throttle = throttle(maxClients = 4)
        assertTrue(throttle.allow("10.0.0.1"))
        assertTrue(throttle.allow("10.0.0.2"))
        now += interval
        assertTrue(throttle.allow("10.0.0.3"))
        assertEquals("only the current client should remain", 1, throttle.trackedClients)
    }

    @Test
    fun `the tracked client map stays bounded`() {
        val throttle = throttle(maxClients = 4)
        repeat(100) { assertTrue(throttle.allow("10.0.0.$it")) }
        assertEquals(4, throttle.trackedClients)
        assertTrue("a new client is still reported during a flood", throttle.allow("10.0.0.200"))
        assertEquals(4, throttle.trackedClients)
    }
}
