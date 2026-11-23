package com.shuangqiao.ancsdetector.service

/**
 * 通知验证码可见性的**单一持久状态源**（进程级，由 [com.shuangqiao.ancsdetector.ShuangqiaoApp] 持有）。
 *
 * 设计目的：修复「SCREEN_OFF 强制隐藏只作用于当次刷新」的时序缺口。
 * 一旦熄屏，[forceHide] 会一直保持，直到收到 USER_PRESENT（认证完成）才解除；
 * 因此熄屏后、系统 isDeviceLocked 尚未更新为 true 的窗口内，
 * 无论新验证码到达、连接状态变化、历史变化还是复制后刷新，
 * 所有通知构建入口都通过 [shouldHideOtp] 得到「隐藏」，不会重新生成明文。
 *
 * 状态机：
 *  - SCREEN_OFF  → forceHide = true（强制隐藏，不等系统状态更新）
 *  - SCREEN_ON   → 不改变 forceHide（亮屏不等于已认证，继续保持隐藏）
 *  - USER_PRESENT→ forceHide = false（面部/指纹/密码认证完成，允许明文）
 */
class OtpVisibilityState {
    @Volatile
    private var forceHide = false

    fun onScreenOff() {
        forceHide = true
    }

    fun onScreenOn() {
        // 亮屏不代表已认证；保持原有强制隐藏标记，由 USER_PRESENT 解除。
    }

    fun onUserPresent() {
        forceHide = false
    }

    /** 所有通知构建入口统一调用：强制隐藏标记 OR 当前瞬时设备锁定状态。 */
    fun shouldHideOtp(deviceLockedNow: Boolean): Boolean =
        forceHide || LockScreenVisibilityPolicy.hideOtpOnLockScreen(deviceLockedNow)
}