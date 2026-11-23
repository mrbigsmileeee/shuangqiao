package com.shuangqiao.ancsdetector.history

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchMatcherTest {

    @Test
    fun `empty query matches every record`() {
        assertTrue(WECHAT_RECORD.matchesSearch(""))
        assertTrue(SMS_RECORD.matchesSearch(""))
        assertTrue(ENGLISH_RECORD.matchesSearch(""))
    }

    @Test
    fun `blank query matches every record`() {
        assertTrue(WECHAT_RECORD.matchesSearch("   "))
        assertTrue(SMS_RECORD.matchesSearch("\t\n"))
    }

    @Test
    fun `matches title case insensitively`() {
        assertTrue(ENGLISH_RECORD.matchesSearch("alipay"))
        assertTrue(ENGLISH_RECORD.matchesSearch("ALIPAY"))
    }

    @Test
    fun `matches source label in chinese`() {
        assertTrue(WECHAT_RECORD.matchesSearch("微信"))
        assertTrue(SMS_RECORD.matchesSearch("短信"))
    }

    @Test
    fun `matches body text in chinese`() {
        assertTrue(WECHAT_RECORD.matchesSearch("验证码"))
        assertTrue(SMS_RECORD.matchesSearch("银行卡"))
    }

    @Test
    fun `matches otp digits`() {
        assertTrue(WECHAT_RECORD.matchesSearch("864213"))
        assertTrue(SMS_RECORD.matchesSearch("12"))
    }

    @Test
    fun `matches english body case insensitively`() {
        assertTrue(ENGLISH_RECORD.matchesSearch("bank"))
        assertTrue(ENGLISH_RECORD.matchesSearch("STATEMENT"))
    }

    @Test
    fun `trims keyword before matching`() {
        assertTrue(WECHAT_RECORD.matchesSearch("  864213  "))
        assertTrue(ENGLISH_RECORD.matchesSearch("\tAlipay\n"))
    }

    @Test
    fun `unmatched keyword returns false`() {
        assertFalse(WECHAT_RECORD.matchesSearch("支付宝"))
        assertFalse(SMS_RECORD.matchesSearch("nope"))
    }

    @Test
    fun `record without otp is not matched by digit keyword only present in other records`() {
        assertFalse(NO_OTP_RECORD.matchesSearch("864213"))
    }

    @Test
    fun `wechat filter and search keyword must both hold`() {
        val wechat = FilterBarState().selectWechat()
        assertTrue(wechat.matches(WECHAT_RECORD) && WECHAT_RECORD.matchesSearch("验证码"))
        // 来源命中但关键字不命中：叠加后必须被过滤掉。
        assertFalse(wechat.matches(WECHAT_RECORD) && WECHAT_RECORD.matchesSearch("银行卡"))
        // 关键字命中但来源不命中：同样被来源筛选挡掉。
        assertFalse(wechat.matches(SMS_RECORD) && SMS_RECORD.matchesSearch("验证码"))
    }

    @Test
    fun `otp filter combined with search keeps only matching otp records`() {
        val otpFilter = FilterBarState().selectOtp()
        assertTrue(otpFilter.matches(WECHAT_RECORD) && WECHAT_RECORD.matchesSearch("864213"))
        assertFalse(otpFilter.matches(NO_OTP_RECORD) && NO_OTP_RECORD.matchesSearch("验证码"))
    }

    @Test
    fun `all filter with search behaves like search only`() {
        val all = FilterBarState().selectAll()
        val filtered = ALL_RECORDS.filter { all.matches(it) && it.matchesSearch("验证码") }
        assertTrue(filtered.contains(WECHAT_RECORD))
        assertTrue(filtered.contains(SMS_RECORD))
        assertFalse(filtered.contains(ENGLISH_RECORD))
    }

    private companion object {
        val WECHAT_RECORD = HistoryRecord(
            id = "wechat",
            timestampMillis = 0,
            appIdentifier = HistorySourceResolver.WECHAT_APP_IDENTIFIER,
            source = "微信",
            title = "登录提醒",
            body = "你的验证码是 864213，5 分钟内有效",
            otp = "864213",
        )
        val SMS_RECORD = HistoryRecord(
            id = "sms",
            timestampMillis = 0,
            appIdentifier = HistorySourceResolver.MOBILE_SMS_APP_IDENTIFIER,
            source = "短信",
            title = "消费提醒",
            body = "你的银行卡尾号 6688 支出 12.00 元，验证码 125163",
            otp = "125163",
        )
        val ENGLISH_RECORD = HistoryRecord(
            id = "english",
            timestampMillis = 0,
            appIdentifier = "com.alipay.mobile",
            source = "Alipay",
            title = "Alipay",
            body = "Your Bank statement is ready",
            otp = null,
        )
        val NO_OTP_RECORD = HistoryRecord(
            id = "no-otp",
            timestampMillis = 0,
            appIdentifier = "com.bytedance.lark",
            source = "飞书",
            title = "新消息",
            body = "这是一条没有验证码的通知",
            otp = null,
        )
        val ALL_RECORDS = listOf(WECHAT_RECORD, SMS_RECORD, ENGLISH_RECORD, NO_OTP_RECORD)
    }
}