package com.shuangqiao.ancsdetector.history

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoryStoreTest {
    private val now = 10_000_000L
    private val clock = FakeClock(now)

    @Test
    fun `snapshot is newest first`() {
        val store = HistoryStore(clock)
        store.add(record(id = "older", timestamp = now - 2_000L))
        store.add(record(id = "newer", timestamp = now - 1_000L))

        assertEquals(listOf("newer", "older"), store.snapshot().map { it.id })
    }

    @Test
    fun `adding the fifty first record evicts the oldest`() {
        val store = HistoryStore(clock)
        (1..51).forEach { index ->
            store.add(record(id = "r$index", timestamp = now - (51 - index)))
        }

        val snapshot = store.snapshot()
        assertEquals(50, snapshot.size)
        assertFalse(snapshot.any { it.id == "r1" })
        assertEquals("r51", snapshot.first().id)
    }

    @Test
    fun `retains exactly three days and removes one millisecond older`() {
        val store = HistoryStore(clock)
        store.add(record(id = "boundary", timestamp = now - HistoryStore.RETENTION_MILLIS))
        store.add(record(id = "expired", timestamp = now - HistoryStore.RETENTION_MILLIS - 1L))

        assertEquals(listOf("boundary"), store.snapshot().map { it.id })
    }

    @Test
    fun `filters all otp wechat and qq without dropping ordinary sms`() {
        val store = HistoryStore(clock)
        store.add(record(id = "sms", appId = "com.apple.MobileSMS", otp = null))
        store.add(record(id = "otp", appId = "com.example.bank", otp = "246813"))
        store.add(record(id = "wechat", appId = "com.tencent.xin", otp = null))
        store.add(record(id = "qq", appId = "com.tencent.mqq", otp = null))

        assertEquals(setOf("sms", "otp", "wechat", "qq"), store.filter(HistoryFilter.ALL).map { it.id }.toSet())
        assertEquals(listOf("otp"), store.filter(HistoryFilter.OTP).map { it.id })
        assertEquals(listOf("wechat"), store.filter(HistoryFilter.WECHAT).map { it.id })
        assertEquals(listOf("qq"), store.filter(HistoryFilter.QQ).map { it.id })
    }

    @Test
    fun `same id replaces the previous record`() {
        val store = HistoryStore(clock)
        store.add(record(id = "same", body = "old"))
        store.add(record(id = "same", body = "new"))

        assertEquals(1, store.snapshot().size)
        assertEquals("new", store.snapshot().single().body)
    }

    @Test
    fun `pinned records sort before unpinned keeping time order within each group`() {
        val store = HistoryStore(clock)
        store.add(record(id = "oldPinned", timestamp = now - 5_000L, pinned = true))
        store.add(record(id = "newPinned", timestamp = now - 4_000L, pinned = true))
        store.add(record(id = "newest", timestamp = now - 1_000L))
        store.add(record(id = "older", timestamp = now - 2_000L))

        // Pinned group first (newest pinned first), then unpinned (newest first).
        assertEquals(listOf("newPinned", "oldPinned", "newest", "older"), store.snapshot().map { it.id })
    }

    @Test
    fun `setPinned moves a record to the pinned group and toggles back`() {
        val store = HistoryStore(clock)
        store.add(record(id = "a", timestamp = now - 2_000L))
        store.add(record(id = "b", timestamp = now - 1_000L))

        store.setPinned("a", true)
        assertEquals(listOf("a", "b"), store.snapshot().map { it.id })
        assertTrue(store.snapshot().first { it.id == "a" }.pinned)

        store.setPinned("a", false)
        assertEquals(listOf("b", "a"), store.snapshot().map { it.id })
        assertFalse(store.snapshot().first { it.id == "a" }.pinned)
    }

    @Test
    fun `delete removes a record by id`() {
        val store = HistoryStore(clock)
        store.add(record(id = "keep", timestamp = now - 2_000L))
        store.add(record(id = "drop", timestamp = now - 1_000L))

        store.delete("drop")

        assertEquals(listOf("keep"), store.snapshot().map { it.id })
    }

    @Test
    fun `latest otp returns newest code and null when no code exists`() {
        val store = HistoryStore(clock)
        assertNull(store.latestOtp())
        store.add(record(id = "message", otp = null, timestamp = now))
        store.add(record(id = "olderOtp", otp = "111111", timestamp = now - 2L))
        store.add(record(id = "newerOtp", otp = "222222", timestamp = now - 1L))

        assertEquals("newerOtp", store.latestOtp()?.id)
    }

    @Test
    fun `replace all normalizes order capacity and expiry`() {
        val store = HistoryStore(clock)
        val records = (1..52).map { index ->
            record(id = "r$index", timestamp = now - (52 - index))
        } + record(id = "expired", timestamp = now - HistoryStore.RETENTION_MILLIS - 1L)

        store.replaceAll(records)

        assertEquals(50, store.snapshot().size)
        assertEquals("r52", store.snapshot().first().id)
        assertFalse(store.snapshot().any { it.id == "expired" || it.id == "r1" || it.id == "r2" })
    }

    private fun record(
        id: String,
        appId: String = "com.example.app",
        body: String = "message",
        otp: String? = null,
        timestamp: Long = now,
        pinned: Boolean = false,
    ) = HistoryRecord(
        id = id,
        appIdentifier = appId,
        source = "来源",
        title = "标题",
        body = body,
        otp = otp,
        timestampMillis = timestamp,
        pinned = pinned,
    )

    private class FakeClock(private val now: Long) : Clock {
        override fun nowMillis(): Long = now
    }
}
