package com.github.digitallyrefined.androidipcamera.helpers

/**
 * Tracks failed HTTP Basic authentication attempts per client IP, with a bounded LRU map.
 *
 * Only genuine credential failures call [recordFailure]. A request that merely receives the 401
 * challenge (because the browser has not sent an Authorization header yet) only calls [isBlocked]
 * and does not create an entry. A successful login calls [recordSuccess], which forgets earlier
 * failures for that address.
 */
internal class AuthRateLimiter(
    private val maxFailures: Int = DEFAULT_MAX_FAILURES,
    private val blockDurationMs: Long = DEFAULT_BLOCK_DURATION_MS,
    private val resetWindowMs: Long = DEFAULT_RESET_WINDOW_MS,
    private val maxTrackedClients: Int = DEFAULT_MAX_TRACKED_CLIENTS,
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    private data class Entry(
        var failures: Int = 0,
        var lastFailureMs: Long = 0L,
        var blockedUntilMs: Long = 0L,
    )

    /** Access-ordered so the least recently seen client is evicted when the map is full. */
    private val entries = LinkedHashMap<String, Entry>(16, 0.75f, true)

    /** Number of clients currently tracked; never exceeds [maxTrackedClients]. */
    val trackedClients: Int
        @Synchronized get() = entries.size

    /** True while [clientIp] is serving a block. A lookup never creates an entry. */
    @Synchronized
    fun isBlocked(clientIp: String): Boolean {
        val now = clockMs()
        val attempt = entries[clientIp] ?: return false
        if (now < attempt.blockedUntilMs) return true
        // Outside the block: drop the record so the next failure starts with a fresh window.
        if (isExpired(attempt, now)) entries.remove(clientIp)
        return false
    }

    /**
     * Counts one failed credential check. Returns true only when this failure starts a new block,
     * so the caller can log the block once instead of on every refused retry.
     */
    @Synchronized
    fun recordFailure(clientIp: String): Boolean {
        val now = clockMs()
        pruneExpired(now)
        val attempt = entries[clientIp] ?: createEntry(clientIp, now)
        if (now < attempt.lastFailureMs || now - attempt.lastFailureMs > resetWindowMs) {
            attempt.failures = 0
        }
        // Prevent integer overflow.
        if (attempt.failures < Int.MAX_VALUE - 1) attempt.failures++
        attempt.lastFailureMs = now

        if (attempt.failures < maxFailures) return false
        val wasAlreadyBlocked = now < attempt.blockedUntilMs
        attempt.blockedUntilMs = now + blockDurationMs
        return !wasAlreadyBlocked
    }

    /** Forgets every failure for [clientIp] after a successful login. */
    @Synchronized
    fun recordSuccess(clientIp: String) {
        entries.remove(clientIp)
    }

    private fun createEntry(clientIp: String, now: Long): Entry {
        val cap = maxTrackedClients.coerceAtLeast(1)
        if (entries.size >= cap) {
            // Evict the least recently used address. Expired entries were already pruned.
            entries.keys.firstOrNull()?.let { entries.remove(it) }
        }
        return Entry(lastFailureMs = now).also { entries[clientIp] = it }
    }

    private fun pruneExpired(now: Long) {
        val iterator = entries.entries.iterator()
        while (iterator.hasNext()) {
            if (isExpired(iterator.next().value, now)) iterator.remove()
        }
    }

    private fun isExpired(attempt: Entry, now: Long): Boolean {
        if (now < attempt.blockedUntilMs) return false
        // Once a block has run out, forget it so the next failure starts a fresh cool-down.
        if (attempt.blockedUntilMs != 0L) return true
        // A negative age means the wall clock was set back; treat it as stale rather than
        // keeping a possibly stale count forever.
        return now < attempt.lastFailureMs || now - attempt.lastFailureMs > resetWindowMs
    }

    companion object {
        const val DEFAULT_MAX_FAILURES = 5
        const val DEFAULT_BLOCK_DURATION_MS = 15 * 60 * 1000L
        const val DEFAULT_RESET_WINDOW_MS = 10 * 60 * 1000L
        /** Enough to remember active block windows without letting a connection flood grow the map. */
        const val DEFAULT_MAX_TRACKED_CLIENTS = 1_024
    }
}
