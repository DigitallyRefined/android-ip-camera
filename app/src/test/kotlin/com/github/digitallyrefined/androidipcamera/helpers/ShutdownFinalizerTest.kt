package com.github.digitallyrefined.androidipcamera.helpers

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class ShutdownFinalizerTest {
    @Test
    fun `only the first claim wins`() {
        val finalizer = ShutdownFinalizer(timeoutMs = 100)
        assertFalse(finalizer.isClaimed)
        assertTrue(finalizer.claim())
        assertTrue(finalizer.isClaimed)
        assertFalse(finalizer.claim())
        assertFalse(finalizer.claim())
    }

    @Test
    fun `claimed task runs exactly once`() {
        val finalizer = ShutdownFinalizer(timeoutMs = 1_000)
        val runs = AtomicInteger(0)
        assertTrue(finalizer.claim())
        finalizer.runClaimed { runs.incrementAndGet() }
        assertFalse(finalizer.claim())
        assertTrue(runs.get() == 1)
    }

    @Test
    fun `task is bounded by the timeout and does not block the caller forever`() {
        val finalizer = ShutdownFinalizer(timeoutMs = 50)
        val taskDone = java.util.concurrent.CountDownLatch(1)
        assertTrue(finalizer.claim())
        val started = System.nanoTime()
        finalizer.runClaimed {
            try {
                Thread.sleep(400)
            } finally {
                taskDone.countDown()
            }
        }
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertTrue("runClaimed waited $elapsedMs ms", elapsedMs < 2_000)
        taskDone.await(1, java.util.concurrent.TimeUnit.SECONDS)
    }

    @Test
    fun `a failing task still releases the waiter`() {
        val finalizer = ShutdownFinalizer(timeoutMs = 1_000)
        assertTrue(finalizer.claim())
        val started = System.nanoTime()
        finalizer.runClaimed { throw IllegalStateException("stop failed") }
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertTrue("runClaimed waited $elapsedMs ms", elapsedMs < 1_000)
    }
}
