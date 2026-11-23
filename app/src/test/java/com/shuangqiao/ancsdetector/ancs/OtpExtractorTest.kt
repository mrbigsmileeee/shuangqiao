package com.shuangqiao.ancsdetector.ancs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OtpExtractorTest {
    @Test
    fun `extracts a standalone six digit code`() {
        assertEquals("123456", OtpExtractor.extract("您的验证码是 123456，请勿泄露"))
    }

    @Test
    fun `extracts a four to eight digit code`() {
        assertEquals("1234", OtpExtractor.extract("Code: 1234 valid for 5 minutes"))
    }

    @Test
    fun `extracts an alphanumeric code`() {
        assertEquals("G8K2P9", OtpExtractor.extract("Your one-time code is G8K2P9"))
    }

    @Test
    fun `prefers six digits over surrounding numbers`() {
        assertEquals("654321", OtpExtractor.extract("Your order is confirmed, code 654321 please use"))
    }

    @Test
    fun `returns null when no code is present`() {
        assertNull(OtpExtractor.extract("您有一条新的短信"))
    }

    @Test
    fun `returns null for empty text`() {
        assertNull(OtpExtractor.extract("   "))
    }

    @Test
    fun `handles source text with leading and trailing whitespace`() {
        assertEquals("123456", OtpExtractor.extract("  验证码123456  "))
    }

    @Test
    fun `handles a code at the very end of a padded text`() {
        assertEquals("123456", OtpExtractor.extract("   验证码 123456      "))
    }

    @Test
    fun `handles newline padded notification text`() {
        assertEquals("654321", OtpExtractor.extract("\n 验证码：654321 \n"))
    }

    @Test
    fun `does not treat a number embedded in a longer run as a code`() {
        // 1234567890 is 10 contiguous digits: no 4-8 standalone run and no alpha code with a digit.
        assertNull(OtpExtractor.extract("Reference 1234567890 is here"))
    }

    // ---- Rework F: basic false-positive suppression ----

    @Test
    fun `suppresses an order number as an otp`() {
        // "订单/单号" are negative context words; an 8-digit order number must not be returned.
        assertNull(OtpExtractor.extract("您的订单号是 12345678，请查收"))
    }

    @Test
    fun `suppresses an amount as an otp`() {
        // "消费/元" are negative context words; a short amount must not be returned.
        assertNull(OtpExtractor.extract("本次消费 1280 元"))
    }

    @Test
    fun `suppresses a year as an otp`() {
        // "年/有效期" are negative and a 19xx/20xx 4-digit value carries an extra penalty.
        assertNull(OtpExtractor.extract("有效期至 2026 年"))
    }

    @Test
    fun `suppresses a long numeric run even with a positive keyword`() {
        // 10 contiguous digits form no standalone 4-8 run, so "验证码" cannot rescue it.
        assertNull(OtpExtractor.extract("您的验证码是 1234567890"))
    }

    @Test
    fun `suppresses an all identical digit string`() {
        // "888888" is six digits but all-identical carries a penalty that drops it below threshold.
        assertNull(OtpExtractor.extract("888888"))
    }

    @Test
    fun `suppresses an all identical digit string even with a positive keyword`() {
        // "888888" with 验证码 nearby would score 45 base + 40 context without the hard penalty;
        // the all-identical penalty must keep it suppressed (low-cost fix #3).
        assertNull(OtpExtractor.extract("您的验证码是888888，请勿泄露"))
    }

    @Test
    fun `suppresses two ambiguous six digit codes without context`() {
        // Two equally scored candidates with no context are ambiguous and suppressed.
        assertNull(OtpExtractor.extract("123456 654321"))
    }

    @Test
    fun `suppresses an eleven digit phone number`() {
        // An 11-digit run forms no standalone 4-8 candidate, so it is not mistaken for an OTP.
        assertNull(OtpExtractor.extract("拨打 13800138000 咨询"))
    }

    @Test
    fun `extracts a four digit code starting with nineteen like 1942`() {
        // Regresses the 豆瓣 (Douban) SMS bug: "1942" was wrongly suppressed because the 19xx
        // "year" penalty fired even though 验证码 was present (rework: OTP extraction hardening).
        assertEquals("1942", OtpExtractor.extract("您的登录验证码是：1942，20分钟内有效，请勿泄露"))
    }

    @Test
    fun `extracts a douban style sms code 1942`() {
        assertEquals("1942", OtpExtractor.extract("【豆瓣网】登录验证码：1942，20分钟内有效"))
    }

    @Test
    fun `extracts a four digit code starting with twenty like 2048 near a code keyword`() {
        assertEquals("2048", OtpExtractor.extract("Your code is 2048, valid 10 minutes"))
    }

    @Test
    fun `still suppresses a four digit year without a strong otp keyword`() {
        // 2026 with only weak context (有效期/年 are negative) must remain suppressed.
        assertNull(OtpExtractor.extract("有效期至 2026 年"))
    }

    @Test
    fun `suppresses a four digit year sitting next to a weak keyword like 验证`() {
        // The year penalty must still apply when the nearby keyword is weak (验证, not 验证码/code/otp),
        // so a date-like value is not mistaken for an OTP.
        assertNull(OtpExtractor.extract("请于 2026 前完成验证"))
    }
}
