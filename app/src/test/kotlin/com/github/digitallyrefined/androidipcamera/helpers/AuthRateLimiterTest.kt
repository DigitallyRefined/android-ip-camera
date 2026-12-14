package com.github.digitallyrefined.androidipcamera.helpers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AuthRateLimiterTest {
    private var nowMs = 1_000_000L

    private fun limiter(
        maxFailures: Int = 5,
        blockDurationMs: Long = 15 * 60 * 1000L,
        resetWindowMs: Long = 10 * 60 * 1000L,
        maxTrackedClients: Int = 1_024,
    ) = AuthRateLimiter(
        maxFailures = maxFailures,
        blockDurationMs = blockDurationMs,
        resetWindowMs = resetWindowMs,
        maxTrackedClients = maxTrackedClients,
        clockMs = { nowMs },
    )

    @Test
    fun `an unauthenticated challenge lookup neither counts nor grows the map`() {
        val limiter = limiter()

        repeat(50) { assertFalse(limiter.isBlocked("192.168.1.10")) }

        assertEquals(0, limiter.trackedClients)
        assertFalse(limiter.recordFailure("192.168.1.10"))
    }

    @Test
    fun `blocks only after the configured number of failed credentials`() {
        val limiter = limiter(maxFailures = 3)

        assertFalse(limiter.recordFailure("192.168.1.10"))
        assertFalse(limiter.recordFailure("192.168.1.10"))
        assertFalse(limiter.isBlocked("192.168.1.10"))
        assertTrue(limiter.recordFailure("192.168.1.10"))
        assertTrue(limiter.isBlocked("192.168.1.10"))
    }

    @Test
    fun `a successful login clears the failure counter`() {
        val limiter = limiter(maxFailures = 3)
        repeat(2) { limiter.recordFailure("192.168.1.10") }

        limiter.recordSuccess("192.168.1.10")

        assertEquals(0, limiter.trackedClients)
        assertFalse(limiter.isBlocked("192.168.1.10"))
        repeat(2) { assertFalse(limiter.recordFailure("192.168.1.10")) }
        assertFalse(limiter.isBlocked("192.168.1.10"))
    }

    @Test
    fun `a successful login also lifts an active block`() {
        val limiter = limiter(maxFailures = 1)
        assertTrue(limiter.recordFailure("192.168.1.10"))

        limiter.recordSuccess("192.168.1.10")

        assertFalse(limiter.isBlocked("192.168.1.10"))
    }

    @Test
    fun `a block expires after its duration and starts a fresh count`() {
        val limiter = limiter(maxFailures = 2, blockDurationMs = 60_000L)
        assertFalse(limiter.recordFailure("192.168.1.10"))
        assertTrue(limiter.recordFailure("192.168.1.10"))
        assertTrue(limiter.isBlocked("192.168.1.10"))

        nowMs += 59_000L
        assertTrue(limiter.isBlocked("192.168.1.10"))

        nowMs += 1_000L
        assertFalse(limiter.isBlocked("192.168.1.10"))
        assertFalse(limiter.recordFailure("192.168.1.10"))
        assertFalse(limiter.isBlocked("192.168.1.10"))
    }

    @Test
    fun `failures older than the reset window do not accumulate`() {
        val limiter = limiter(maxFailures = 2, resetWindowMs = 60_000L)
        assertFalse(limiter.recordFailure("192.168.1.10"))

        nowMs += 60_001L

        assertFalse(limiter.recordFailure("192.168.1.10"))
        assertFalse(limiter.isBlocked("192.168.1.10"))
    }

    @Test
    fun `one client's block does not affect another client`() {
        val limiter = limiter(maxFailures = 1)
        assertTrue(limiter.recordFailure("192.168.1.10"))

        assertTrue(limiter.isBlocked("192.168.1.10"))
        assertFalse(limiter.isBlocked("192.168.1.11"))
    }

    @Test
    fun `the tracked client map stays bounded`() {
        val limiter = limiter(maxFailures = 1, maxTrackedClients = 8)

        repeat(100) { index ->
            limiter.recordFailure("10.0.0.$index")
        }

        assertEquals(8, limiter.trackedClients)
        // The newest clients are still protected; the oldest entries were evicted.
        repeat(8) { index ->
            assertTrue(limiter.isBlocked("10.0.0.${92 + index}"))
        }
    }

    @Test
    fun `evicting an old client does not weaken a newer active block`() {
        val limiter = limiter(maxFailures = 1, maxTrackedClients = 2)
        assertTrue(limiter.recordFailure("10.0.0.1"))
        assertTrue(limiter.recordFailure("10.0.0.2"))

        limiter.recordFailure("10.0.0.3")

        assertTrue(limiter.isBlocked("10.0.0.2"))
        assertTrue(limiter.isBlocked("10.0.0.3"))
    }

    @Test
    fun `a wall clock reset does not preserve a stale count forever`() {
        val limiter = limiter(maxFailures = 2, resetWindowMs = 60_000L)
        assertFalse(limiter.recordFailure("192.168.1.10"))

        nowMs -= 1_000_000L

        assertFalse(limiter.recordFailure("192.168.1.10"))
        assertFalse(limiter.isBlocked("192.168.1.10"))
    }
}
