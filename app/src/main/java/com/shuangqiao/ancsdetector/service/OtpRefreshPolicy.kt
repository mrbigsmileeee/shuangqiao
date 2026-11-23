package com.shuangqiao.ancsdetector.service

/**
 * 验证码通知「锁屏/解锁刷新」决策的纯逻辑（便于单测）。
 *
 * 是否按新锁屏状态重建 1002 通知，只看两件事：
 *  - 有待刷新的记录（用户未划掉、系统未清除）；
 *  - 通知仍存在于通知栏（用户划掉后不得因锁屏事件复活）。
 *
 * token 有效性不参与「是否重建」的判断：锁屏时即使 token 已过期，也必须把正文
 * 重建为隐藏文案，否则过期 token 的旧明文会残留在通知栏（这正是实测暴露的问题）。
 * token 只决定解锁后是否挂复制按钮，见 [com.shuangqiao.ancsdetector.service.SmsOtpPresenter.postCopyNotification]。
 */
object OtpRefreshPolicy {
    fun shouldRepost(
        hasLastPosted: Boolean,
        notificationActive: Boolean,
    ): Boolean = hasLastPosted && notificationActive
}