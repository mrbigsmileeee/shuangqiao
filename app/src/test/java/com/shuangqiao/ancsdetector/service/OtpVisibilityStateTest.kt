package com.shuangqiao.ancsdetector.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OtpVisibilityStateTest {
    @Test
    fun `unlocked device shows otp when no screen off seen`() {
        val state = OtpVisibilityState()
        assertFalse(state.shouldHideOtp(deviceLockedNow = false))
    }

    @Test
    fun `locked device hides otp even without screen off`() {
        val state = OtpVisibilityState()
        assertTrue(state.shouldHideOtp(deviceLockedNow = true))
    }

    @Test
    fun `screen off forces hiding even while system still reports unlocked`() {
        // 关键场景：熄屏广播已到，但 isDeviceLocked 尚未更新为 true 的状态切换窗口。
        // 此时若收到新验证码、连接状态或历史变化，构建入口仍必须隐藏。
        val state = OtpVisibilityState()
        state.onScreenOff()
        assertTrue(state.shouldHideOtp(deviceLockedNow = false))
    }

    @Test
    fun `screen on alone does not release the forced hiding`() {
        val state = OtpVisibilityState()
        state.onScreenOff()
        state.onScreenOn() // 仅亮屏，未完成认证
        assertTrue(state.shouldHideOtp(deviceLockedNow = false))
    }

    @Test
    fun `user present releases hiding after authentication`() {
        val state = OtpVisibilityState()
        state.onScreenOff()
        state.onScreenOn()
        state.onUserPresent()
        assertFalse(state.shouldHideOtp(deviceLockedNow = false))
        assertFalse(state.shouldHideOtp(deviceLockedNow = false))
    }

    @Test
    fun `re-locking hides again after an unlock cycle`() {
        val state = OtpVisibilityState()
        state.onScreenOff()
        state.onUserPresent()
        assertFalse(state.shouldHideOtp(deviceLockedNow = false))
        state.onScreenOff()
        assertTrue(state.shouldHideOtp(deviceLockedNow = false))
    }

    @Test
    fun `device locked still hides even after user present was seen`() {
        // 保守兜底：即使收到过解锁事件，只要系统仍报告锁定就不显示明文。
        val state = OtpVisibilityState()
        state.onUserPresent()
        assertTrue(state.shouldHideOtp(deviceLockedNow = true))
    }
}