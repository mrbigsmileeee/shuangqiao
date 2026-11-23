package com.shuangqiao.ancsdetector.service

import com.shuangqiao.ancsdetector.history.Clock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OtpTokenStoreTtlTest {
    @Test
    fun `token lifetime uses the same two minute retention constant as clipboard`() {
        assertEquals(ClipboardController.RETENTION_MILLIS, OtpTokenRegistry.DEFAULT_TTL_MILLIS)
    }

    @Test
    fun `token is valid one millisecond before expiry and expired at the exact boundary`() {
        val validClock = FakeClock(0L)
        val validStore = OtpTokenRegistry(validClock)
        validStore.put("valid", "246813")
        validClock.now = ClipboardController.RETENTION_MILLIS - 1L
        assertEquals("246813", validStore.consume("valid"))

        val expiredClock = FakeClock(0L)
        val expiredStore = OtpTokenRegistry(expiredClock)
        expiredStore.put("expired", "135790")
        expiredClock.now = ClipboardController.RETENTION_MILLIS
        assertNull(expiredStore.consume("expired"))
    }

    @Test
    fun `isValid reports presence without consuming the token`() {
        val clock = FakeClock(0L)
        val store = OtpTokenRegistry(clock)
        store.put("token", "246813")

        assertTrue(store.isValid("token"))
        assertTrue(store.isValid("token"))
        assertEquals("246813", store.consume("token"))
    }

    @Test
    fun `isValid is false after consume and after expiry`() {
        val clock = FakeClock(0L)
        val store = OtpTokenRegistry(clock)
        store.put("consumed", "111111")
        store.consume("consumed")
        assertFalse(store.isValid("consumed"))

        store.put("expiring", "222222")
        clock.now = ClipboardController.RETENTION_MILLIS
        assertFalse(store.isValid("expiring"))
    }

    @Test
    fun `capacity remains bounded and evicts the oldest token`() {        val store = OtpTokenRegistry(FakeClock(0L), maxEntries = 2)
        store.put("first", "111111")
        store.put("second", "222222")
        store.put("third", "333333")

        assertNull(store.consume("first"))
        assertEquals("222222", store.consume("second"))
        assertEquals("333333", store.consume("third"))
    }

    private class FakeClock(var now: Long) : Clock {
        override fun nowMillis(): Long = now
    }
}
