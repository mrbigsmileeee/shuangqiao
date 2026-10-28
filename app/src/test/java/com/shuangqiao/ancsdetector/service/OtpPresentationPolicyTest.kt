package com.shuangqiao.ancsdetector.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OtpPresentationPolicyTest {
    @Test
    fun `notifies only when an otp was resolved`() {
        assertTrue(OtpPresentationPolicy.shouldNotify("246813"))
        assertFalse(OtpPresentationPolicy.shouldNotify(null))
    }

    @Test
    fun `uses the automatic copy confirmation text`() {
        assertEquals("验证码已自动复制", OtpPresentationPolicy.notificationText())
    }
}
