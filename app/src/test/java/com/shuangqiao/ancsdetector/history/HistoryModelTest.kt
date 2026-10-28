package com.shuangqiao.ancsdetector.history

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class HistoryModelTest {
    @Test
    fun `derives otp kind when a code is present`() {
        val record = record(otp = "246813")

        assertEquals(HistoryKind.OTP, record.kind)
    }

    @Test
    fun `derives message kind when no code is present`() {
        val record = record(otp = null)

        assertEquals(HistoryKind.MESSAGE, record.kind)
    }

    @Test
    fun `generates a unique id for otherwise identical records`() {
        val first = record()
        val second = record()

        assertNotEquals(first.id, second.id)
    }

    @Test
    fun `uses an injected clock without Android dependencies`() {
        val clock = FakeClock(1_000L)

        clock.advanceBy(250L)

        assertEquals(1_250L, clock.nowMillis())
    }

    private fun record(otp: String? = "246813") = HistoryRecord(
        appIdentifier = "com.apple.MobileSMS",
        source = "豆瓣",
        title = "豆瓣",
        body = "测试通知",
        otp = otp,
        timestampMillis = 1_000L,
    )

    private class FakeClock(private var currentMillis: Long) : Clock {
        override fun nowMillis(): Long = currentMillis

        fun advanceBy(deltaMillis: Long) {
            currentMillis += deltaMillis
        }
    }
}
