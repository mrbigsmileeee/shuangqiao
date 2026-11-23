package com.shuangqiao.ancsdetector.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LockScreenVisibilityPolicyTest {
    @Test
    fun `device still locked hides otp`() {
        assertTrue(LockScreenVisibilityPolicy.hideOtpOnLockScreen(deviceLocked = true))
    }

    @Test
    fun `device unlocked shows private otp content`() {
        assertFalse(LockScreenVisibilityPolicy.hideOtpOnLockScreen(deviceLocked = false))
    }
}