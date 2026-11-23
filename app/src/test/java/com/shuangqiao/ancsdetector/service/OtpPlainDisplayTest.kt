package com.shuangqiao.ancsdetector.service

import org.junit.Assert.assertEquals
import org.junit.Test

class OtpPlainDisplayTest {
    @Test
    fun `95566 displays bank name plus number with exactly one space`() {
        assertEquals("中国银行 95566", OtpPlainDisplay.source("95566"))
    }

    @Test
    fun `sender with surrounding whitespace still maps to the exact label`() {
        assertEquals("中国银行 95566", OtpPlainDisplay.source("  95566  "))
    }

    @Test
    fun `other senders are returned unchanged`() {
        assertEquals("95588", OtpPlainDisplay.source("95588"))
        assertEquals("10690001", OtpPlainDisplay.source("10690001"))
        assertEquals("短信", OtpPlainDisplay.source("短信"))
        assertEquals("微信", OtpPlainDisplay.source("微信"))
    }

    @Test
    fun `code is returned verbatim without masking or truncation`() {
        assertEquals("012345", OtpPlainDisplay.otp("012345"))
        assertEquals("12345678901234567890", OtpPlainDisplay.otp("12345678901234567890"))
        assertEquals("••••••", OtpPlainDisplay.otp("••••••"))
    }

    @Test
    fun `label constant keeps the required single space`() {
        assertEquals("中国银行 95566", OtpPlainDisplay.BANK_OF_CHINA_LABEL)
        assertEquals(1, OtpPlainDisplay.BANK_OF_CHINA_LABEL.count { it == ' ' })
    }
}