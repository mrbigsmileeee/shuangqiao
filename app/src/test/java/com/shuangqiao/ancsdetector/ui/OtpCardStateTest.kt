package com.shuangqiao.ancsdetector.ui

import com.shuangqiao.ancsdetector.history.HistoryRecord
import com.shuangqiao.ancsdetector.service.ClipboardCopyState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OtpCardStateTest {
    @Test
    fun `fresh copy shows 120 seconds remaining`() {
        val state = cardState(record(), activeCopy(), nowMillis = BASE_TIME)

        assertEquals(OtpCardState.Active(record(), 120), state)
    }

    @Test
    fun `copy with one second left stays active`() {
        val state = cardState(record(), activeCopy(), nowMillis = BASE_TIME + 119_000L)

        assertEquals(OtpCardState.Active(record(), 1), state)
    }

    @Test
    fun `copy expires exactly at retention boundary`() {
        val atBoundary = cardState(record(), activeCopy(), nowMillis = BASE_TIME + 120_000L)
        val afterBoundary = cardState(record(), activeCopy(), nowMillis = BASE_TIME + 120_001L)

        assertEquals(OtpCardState.Expired(record()), atBoundary)
        assertEquals(OtpCardState.Expired(record()), afterBoundary)
    }

    @Test
    fun `missing record produces empty card regardless of clipboard state`() {
        val state = cardState(record = null, clipboardState = activeCopy(), nowMillis = BASE_TIME)

        assertTrue(state is OtpCardState.Empty)
    }

    @Test
    fun `disabled automatic copy keeps latest code active and manually copyable`() {
        val state = cardState(
            record = record(),
            clipboardState = ClipboardCopyState.Idle,
            nowMillis = BASE_TIME,
            autoCopyEnabled = false,
        )

        assertEquals(OtpCardState.Available(record(), 120), state)
    }

    @Test
    fun `active clipboard for a different otp does not activate latest card`() {
        val state = cardState(
            record = record(),
            clipboardState = activeCopy(copiedValue = "135790"),
            nowMillis = BASE_TIME,
        )

        assertEquals(OtpCardState.Expired(record()), state)
    }

    @Test
    fun `restored record without active clipboard copy is expired`() {
        val state = cardState(
            record = record(),
            clipboardState = ClipboardCopyState.Idle,
            nowMillis = BASE_TIME,
        )

        assertEquals(OtpCardState.Expired(record()), state)
    }

    private fun activeCopy(copiedValue: String = "246813") = ClipboardCopyState.Active(
        generation = 1L,
        copiedValue = copiedValue,
        copiedAtMillis = BASE_TIME,
        expiresAtMillis = BASE_TIME + 120_000L,
    )

    private fun record() = HistoryRecord(
        id = "history-1",
        appIdentifier = "com.apple.MobileSMS",
        source = "豆瓣",
        title = "豆瓣",
        body = "测试内容",
        otp = "246813",
        timestampMillis = BASE_TIME,
    )

    private companion object {
        const val BASE_TIME = 1_000_000L
    }
}