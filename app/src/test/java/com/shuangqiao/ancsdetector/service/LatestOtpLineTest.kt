package com.shuangqiao.ancsdetector.service

import java.util.Calendar
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LatestOtpLineTest {
    private val zone: TimeZone = TimeZone.getTimeZone("Asia/Shanghai")

    private fun timestamp(hour: Int, minute: Int): Long =
        Calendar.getInstance(zone).apply {
            clear()
            set(2026, Calendar.NOVEMBER, 3, hour, minute, 0)
        }.timeInMillis

    @Test
    fun `formats code source and time`() {
        val receivedAt = timestamp(12, 34)
        val line = LatestOtpContent.build(
            otp = "123456",
            source = "微信",
            timestampMillis = receivedAt,
            nowMillis = receivedAt + 60_000L,
            masked = false,
            timeZone = zone,
        )

        assertEquals("123456", line.otpText)
        assertEquals("微信", line.sourceText)
        assertEquals("12:34", line.timeText)
        assertFalse(line.expired)
    }

    @Test
    fun `null otp yields the no-code branch`() {
        val line = LatestOtpContent.build(
            otp = null,
            source = "微信",
            timestampMillis = timestamp(12, 34),
            nowMillis = timestamp(12, 35),
            masked = false,
            timeZone = zone,
        )

        assertNull(line.otpText)
    }

    @Test
    fun `expires after ten minutes`() {
        val receivedAt = timestamp(12, 34)
        val justBefore = LatestOtpContent.build(
            otp = "123456",
            source = "微信",
            timestampMillis = receivedAt,
            nowMillis = receivedAt + LatestOtpContent.EXPIRY_MILLIS - 1L,
            masked = false,
            timeZone = zone,
        )
        val atBoundary = LatestOtpContent.build(
            otp = "123456",
            source = "微信",
            timestampMillis = receivedAt,
            nowMillis = receivedAt + LatestOtpContent.EXPIRY_MILLIS,
            masked = false,
            timeZone = zone,
        )

        assertFalse(justBefore.expired)
        assertTrue(atBoundary.expired)
    }

    @Test
    fun `masked code keeps source and time`() {
        val line = LatestOtpContent.build(
            otp = "123456",
            source = "微信",
            timestampMillis = timestamp(12, 34),
            nowMillis = timestamp(12, 35),
            masked = true,
            timeZone = zone,
        )

        assertEquals("••••••", line.otpText)
        assertEquals("微信", line.sourceText)
        assertEquals("12:34", line.timeText)
        assertFalse(line.otpText!!.contains("123456"))
    }

    @Test
    fun `truncates long source to twelve characters plus ellipsis`() {
        val line = LatestOtpContent.build(
            otp = "123456",
            source = "微信支付验证码消息来源名称",
            timestampMillis = timestamp(12, 34),
            nowMillis = timestamp(12, 35),
            masked = false,
            timeZone = zone,
        )

        assertEquals("微信支付验证码消息来源名…", line.sourceText)
        assertEquals(13, line.sourceText.length)
    }

    @Test
    fun `keeps source of exactly twelve characters intact`() {
        val line = LatestOtpContent.build(
            otp = "123456",
            source = "微信支付验证码消息来源X",
            timestampMillis = timestamp(12, 34),
            nowMillis = timestamp(12, 35),
            masked = false,
            timeZone = zone,
        )

        assertEquals("微信支付验证码消息来源X", line.sourceText)
    }

    @Test
    fun `time comes from the record timestamp not now`() {
        val line = LatestOtpContent.build(
            otp = "123456",
            source = "微信",
            timestampMillis = timestamp(12, 34),
            nowMillis = timestamp(23, 59),
            masked = false,
            timeZone = zone,
        )

        assertEquals("12:34", line.timeText)
        assertTrue(line.expired)
    }

    @Test
    fun `renders copied status when the last copied otp matches`() {
        val status = LatestOtpContent.copyStatus(
            latestOtp = "123456",
            copiedOtp = "123456",
            copyFailedAtMillis = null,
            nowMillis = timestamp(12, 35),
        )
        assertEquals(CopyStatus.COPIED, status)
    }

    @Test
    fun `no status for a new otp after a different code was copied`() {
        val status = LatestOtpContent.copyStatus(
            latestOtp = "654321",
            copiedOtp = "123456",
            copyFailedAtMillis = null,
            nowMillis = timestamp(12, 35),
        )
        assertEquals(CopyStatus.NONE, status)
    }

    @Test
    fun `shows failed status inside window`() {
        val failedAt = timestamp(12, 34)
        val status = LatestOtpContent.copyStatus(
            latestOtp = "123456",
            copiedOtp = null,
            copyFailedAtMillis = failedAt,
            nowMillis = failedAt + 10_000L,
        )
        assertEquals(CopyStatus.FAILED, status)
    }

    @Test
    fun `failed status expires after window`() {
        val failedAt = timestamp(12, 34)
        val status = LatestOtpContent.copyStatus(
            latestOtp = "123456",
            copiedOtp = null,
            copyFailedAtMillis = failedAt,
            nowMillis = failedAt + LatestOtpContent.COPY_FAILED_VISIBLE_MILLIS,
        )
        assertEquals(CopyStatus.NONE, status)
    }
}