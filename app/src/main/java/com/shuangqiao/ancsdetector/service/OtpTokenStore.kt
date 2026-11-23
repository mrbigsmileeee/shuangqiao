package com.shuangqiao.ancsdetector.service

import com.shuangqiao.ancsdetector.history.Clock
import com.shuangqiao.ancsdetector.history.SystemClockImpl

class OtpTokenRegistry(
    private val clock: Clock = SystemClockImpl,
    private val ttlMillis: Long = DEFAULT_TTL_MILLIS,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
) {
    private data class Entry(val code: String, val expiresAt: Long)

    private val mapping = LinkedHashMap<String, Entry>()

    init {
        require(ttlMillis > 0L) { "ttlMillis must be positive" }
        require(maxEntries > 0) { "maxEntries must be positive" }
    }

    @Synchronized
    fun put(token: String, code: String) {
        purgeExpired()
        mapping.remove(token)
        if (mapping.size >= maxEntries) {
            mapping.keys.firstOrNull()?.let { mapping.remove(it) }
        }
        mapping[token] = Entry(code, clock.nowMillis() + ttlMillis)
    }

    @Synchronized
    fun consume(token: String): String? {
        val entry = mapping.remove(token) ?: return null
        if (entry.expiresAt <= clock.nowMillis()) return null
        return entry.code
    }

    /** 非消费式有效性检查：token 存在且未过期则返回 true，不改动映射。 */
    @Synchronized
    fun isValid(token: String): Boolean {
        purgeExpired()
        val entry = mapping[token] ?: return false
        return entry.expiresAt > clock.nowMillis()
    }

    @Synchronized
    fun remove(token: String) {
        mapping.remove(token)
    }

    @Synchronized
    fun clearAll() {
        mapping.clear()
    }

    private fun purgeExpired() {
        val now = clock.nowMillis()
        val iterator = mapping.entries.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().value.expiresAt <= now) iterator.remove()
        }
    }

    companion object {
        const val DEFAULT_TTL_MILLIS = ClipboardController.RETENTION_MILLIS
        const val DEFAULT_MAX_ENTRIES = 16
    }
}

/** Shared in-process token bridge used by the notification action and its receiver. */
object OtpTokenStore {
    private val registry = OtpTokenRegistry()

    fun put(token: String, code: String) = registry.put(token, code)
    fun consume(token: String): String? = registry.consume(token)
    fun isValid(token: String): Boolean = registry.isValid(token)
    fun remove(token: String) = registry.remove(token)
    fun clearAll() = registry.clearAll()
}
