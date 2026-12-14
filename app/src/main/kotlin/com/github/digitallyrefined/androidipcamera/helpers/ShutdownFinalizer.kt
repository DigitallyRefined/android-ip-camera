package com.github.digitallyrefined.androidipcamera.helpers

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Runs the one-time recording finalization triggered by device shutdown.
 *
 * ACTION_SHUTDOWN can be delivered more than once, and the service's onDestroy() may already be
 * stopping the same clip. [claim] makes sure only the first caller runs the stop; any later
 * caller returns immediately. The stop itself runs on a daemon worker thread because MediaMuxer
 * writes the MP4 index when it closes, and the power-off sequence kills the process soon after
 * the broadcast: [runClaimed] waits at most [timeoutMs] for it, then lets the receiver return.
 */
internal class ShutdownFinalizer(
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
) {
    private val claimed = AtomicBoolean(false)

    /** True once a caller has taken responsibility for finalizing the recording. */
    val isClaimed: Boolean get() = claimed.get()

    /** Returns true only for the first caller; later callers must not finalize again. */
    fun claim(): Boolean = claimed.compareAndSet(false, true)

    /**
     * Runs [task] on a daemon worker thread and waits at most [timeoutMs]. Call only after
     * [claim] returned true. [task] must itself be safe if another stop path already detached
     * the recorder.
     */
    fun runClaimed(task: () -> Unit) {
        val done = CountDownLatch(1)
        Thread({
            try {
                task()
            } catch (_: Exception) {
                // The process is being killed; there is nothing useful left to recover here.
            } finally {
                done.countDown()
            }
        }, THREAD_NAME).apply { isDaemon = true }.start()
        try {
            done.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    companion object {
        /** MediaMuxer closes a clip quickly; stay well below the broadcast timeout. */
        const val DEFAULT_TIMEOUT_MS = 3_000L
        private const val THREAD_NAME = "shutdown-recording-finalizer"
    }
}
