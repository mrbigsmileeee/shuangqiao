package com.shuangqiao.ancsdetector.service

import com.shuangqiao.ancsdetector.R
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
    fun `notification text reflects automatic copy setting`() {
        assertEquals(R.string.otp_notification_auto_copied, OtpPresentationPolicy.notificationTextRes(true))
        assertEquals(R.string.otp_notification_manual_copy, OtpPresentationPolicy.notificationTextRes(false))
    }
}
