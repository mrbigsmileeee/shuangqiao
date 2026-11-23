package com.shuangqiao.ancsdetector.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class OtpCardSourceTest {
    @Test
    fun `sms bracket signature shows service name`() {
        assertEquals(
            "豆瓣网",
            OtpCardSource.displayName("com.apple.MobileSMS", "【豆瓣网】您的验证码是 123456，5 分钟内有效。"),
        )
        assertEquals(
            "招商银行",
            OtpCardSource.displayName("com.apple.MobileSMS", "【招商银行】您正在使用动态密码，请勿泄露。"),
        )
    }

    @Test
    fun `sms leading name before colon is a signature`() {
        assertEquals("优酷", OtpCardSource.displayName("com.apple.MobileSMS", "优酷：您的验证码 654321"))
    }

    @Test
    fun `brand word only at body middle is NOT the sender - show 短信`() {
        // 反例：品牌词出现在正文中间 ≠ 发送方
        assertEquals("短信", OtpCardSource.displayName("com.apple.MobileSMS", "您的抖音登录验证码为 888888，请勿泄露。"))
    }

    @Test
    fun `numeric or number-style signature is rejected - show 短信`() {
        // 反例：把号码当名称
        assertEquals("短信", OtpCardSource.displayName("com.apple.MobileSMS", "【10690001】您的验证码是 123456"))
        assertEquals("短信", OtpCardSource.displayName("com.apple.MobileSMS", "【13912345678】验证码 123456"))
    }

    @Test
    fun `generic word in brackets is rejected - show 短信`() {
        assertEquals("短信", OtpCardSource.displayName("com.apple.MobileSMS", "【验证码】123456，5 分钟内有效。"))
    }

    @Test
    fun `non-sms shows real source app and never body guesswork`() {
        // 反例：微信正文里提到「优酷」，来源仍是微信
        assertEquals("微信", OtpCardSource.displayName("com.tencent.xin", "收到优酷的登录验证码，请确认"))
        assertEquals("QQ", OtpCardSource.displayName("com.tencent.mqq", "动态验证码 1234"))
        assertEquals("其他", OtpCardSource.displayName("com.example.unknown", "验证码 123456"))
    }

    @Test
    fun `sms without any signature shows 短信`() {
        assertEquals("短信", OtpCardSource.displayName("com.apple.MobileSMS", "验证码 123456"))
        assertEquals("短信", OtpCardSource.displayName("com.apple.MobileSMS", ""))
    }

    @Test
    fun `overlong bracket name is truncated to display limit`() {
        val longName = "【这是一家非常非常长的公司名称测试】验证码 1234"
        assertEquals(
            MAX_LABEL,
            OtpCardSource.displayName("com.apple.MobileSMS", longName).length,
        )
    }

    private companion object {
        const val MAX_LABEL = OtpCardSource.MAX_LABEL_LENGTH
    }
}