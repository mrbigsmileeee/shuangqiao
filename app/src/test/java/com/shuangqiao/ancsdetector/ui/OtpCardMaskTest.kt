package com.shuangqiao.ancsdetector.ui

import com.shuangqiao.ancsdetector.service.LatestOtpContent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OtpCardMaskTest {
    @Test
    fun `same otp value on a new record shows plaintext (mask keyed by record id)`() {
        val otp = "123456"
        // 第一条记录 r1 被标记打码 → 显示占位
        assertEquals(LatestOtpContent.MASKED_OTP, OtpCardMask.codeText(otp, recordId = "r1", maskedRecordId = "r1"))
        // 同一条验证码值的新记录 r2 → 必须默认明文，不得继承 r1 的打码态（反例）
        assertEquals(otp, OtpCardMask.codeText(otp, recordId = "r2", maskedRecordId = "r1"))
    }

    @Test
    fun `fresh state shows plaintext (activity rebuild analog)`() {
        assertEquals("654321", OtpCardMask.codeText("654321", recordId = "r9", maskedRecordId = null))
    }

    @Test
    fun `copy failure does not mask the failed record`() {
        // 复制失败：maskedRecordId 未指向该记录 → 该记录保持明文
        assertEquals("888888", OtpCardMask.codeText("888888", recordId = "r7", maskedRecordId = "r1"))
    }

    @Test
    fun `null otp never shows masked placeholder`() {
        assertNull(OtpCardMask.codeText(null, recordId = "r1", maskedRecordId = "r1"))
    }
}