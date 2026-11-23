package com.shuangqiao.ancsdetector.service

/** 设备认证状态到验证码通知可见性的纯逻辑映射。 */
object LockScreenVisibilityPolicy {
    /**
     * 是否隐藏验证码内容。
     *
     * 以「设备是否处于安全锁定状态（用户尚未完成认证）」为唯一依据：
     *  - 锁定中（未认证）→ 隐藏验证码；
     *  - 完成面部/指纹/密码等认证，设备已解锁 → 显示验证码。
     *
     * 不使用 [android.app.KeyguardManager.isKeyguardLocked]，因为它描述的是锁屏界面
     * 是否仍在显示；面部识别成功但画面仍停留在锁屏/通知栏时它可能仍为 true，
     * 会导致「已解锁却不显示」。改用 isDeviceLocked：认证完成后即为 false，
     * 符合「解锁即显示」的产品口径（用户 2026-11-06 拍板）。
     */
    fun hideOtpOnLockScreen(deviceLocked: Boolean): Boolean = deviceLocked
}