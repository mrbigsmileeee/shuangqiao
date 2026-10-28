package com.shuangqiao.ancsdetector.service

/**
 * In-memory bridge between the "copy" notification action and the receiver that performs the copy.
 *
 * The plaintext code never travels inside an [android.app.PendingIntent] extra; only a random token
 * does (contract #13). The token maps to the code here, in memory only, and is consumed (removed)
 * once used so it cannot be replayed (contract #11).
 *
 * Privacy hardening (review rework H):
 *  - Every entry carries a 60-second TTL; an expired token yields no code. Tokens are also purged
 *    opportunistically on [put] so stale entries cannot accumulate.
 *  - The store is capacity-bounded; when full the oldest entry is evicted (no unbounded growth).
 *  - [remove] lets a failed notification drop its token rather than leave an unclickable code in
 *    memory (contract #15). [clearAll] wipes every token on service stop / session teardown so a
 *    disconnected session cannot deliver a stale code through a lingering notification.
 *
 * Access is synchronized because the presenter (main thread) and the copy receiver (broadcast, main
 * thread) both touch it; the fetcher never holds a lock.
 */
object OtpTokenStore {
    private const val TTL_MILLIS = 60_000L
    private const val MAX_ENTRIES = 16

    private data class Entry(val code: String, val expiresAt: Long)

    private val mapping = LinkedHashMap<String, Entry>()

    @Synchronized
    fun put(token: String, code: String) {
        purgeExpired()
        if (mapping.size >= MAX_ENTRIES) {
            // Evict the oldest inserted entry (LinkedHashMap preserves insertion order).
            mapping.keys.firstOrNull()?.let { mapping.remove(it) }
        }
        mapping[token] = Entry(code, System.currentTimeMillis() + TTL_MILLIS)
    }

    @Synchronized
    fun consume(token: String): String? {
        val entry = mapping.remove(token) ?: return null
        if (entry.expiresAt < System.currentTimeMillis()) return null // expired: no stale code
        return entry.code
    }

    /** Drops a specific token, e.g. when its notification could not be posted. */
    @Synchronized
    fun remove(token: String) {
        mapping.remove(token)
    }

    /** Wipes every token; call on service stop or session teardown. */
    @Synchronized
    fun clearAll() {
        mapping.clear()
    }

    private fun purgeExpired() {
        val now = System.currentTimeMillis()
        val iterator = mapping.entries.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().value.expiresAt < now) iterator.remove()
        }
    }
}
