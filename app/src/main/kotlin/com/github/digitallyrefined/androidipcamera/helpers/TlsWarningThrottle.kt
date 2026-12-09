package com.github.digitallyrefined.androidipcamera.helpers

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Rate-limits TLS handshake warnings per remote client, so one retrying device cannot suppress
 * the warning for every other client (nor fill the log on its own).
 *
 * The map is bounded: stale entries are pruned on each new client, and in a pathological flood
 * the oldest client's timestamp is dropped. Forgetting one client only means it may be reported
 * once more; it never grows without limit.
 */
internal class TlsWarningThrottle(
    private val intervalNs: Long,
    private val maxClients: Int = 64,
    private val clock: () -> Long = System::nanoTime,
) {
    private val lastWarning = ConcurrentHashMap<String, AtomicLong>()

    /** Number of clients currently tracked; exposed so tests can check the bound holds. */
    internal val trackedClients: Int get() = lastWarning.size

    /** True when [remote] may be reported now; records the warning so a repeat is throttled. */
    fun allow(remote: String): Boolean {
        val now = clock()
        val stamp = lastWarning[remote]
        if (stamp != null) {
            val last = stamp.get()
            if (now - last < intervalNs) return false
            return stamp.compareAndSet(last, now)
        }
        synchronized(lastWarning) {
            // Another thread may have inserted this client while we waited for the lock.
            val existing = lastWarning[remote]
            if (existing != null) {
                val last = existing.get()
                if (now - last < intervalNs) return false
                return existing.compareAndSet(last, now)
            }
            lastWarning.entries.removeAll { (_, at) -> now - at.get() >= intervalNs }
            if (lastWarning.size >= maxClients) {
                lastWarning.minByOrNull { it.value.get() }?.let { lastWarning.remove(it.key, it.value) }
            }
            lastWarning[remote] = AtomicLong(now)
            return true
        }
    }
}
