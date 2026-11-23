package com.shuangqiao.ancsdetector.service

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import com.shuangqiao.ancsdetector.R
import com.shuangqiao.ancsdetector.ancs.ResolvedAncsNotification
import com.shuangqiao.ancsdetector.history.HistorySourceResolver
import com.shuangqiao.ancsdetector.service.ConnectionNotifications.OTP_CHANNEL_ID
import java.util.UUID

/**
 * 验证码到达后发出的一次性通知（带复制动作）。
 *
 * 展示口径（2026-11-05，用户拍板「优先效率、其次隐私」）：
 *  - 私有正文（解锁后下拉通知栏可见）：验证码完整、原样、明文，不隐藏/打码/脱敏/截断/占位符；
 *    发送方 95566 严格显示「中国银行 95566」，其余来源保持原样。
 *  - 锁屏公开版本：默认隐藏；用户关闭「隐私显示」后，锁屏也显示同样的完整明文。
 *  - 复制动作仍只携带随机 token，验证码不进入 extras、ticker 或日志（原 contract #13/#15 保留）。
 *  - 未识别出验证码时不发通知（避免假信号，原 contract #11 保留）。
 *
 * 本类不记录任何验证码或通知正文到日志。
 */
class SmsOtpPresenter(
    private val context: Context,
    private val hideOnLockScreen: () -> Boolean = { true },
    private val autoCopyEnabled: () -> Boolean = { true },
) {
    private val notificationManager = context.getSystemService(NotificationManager::class.java)
    /** 最近一次发布的内容，用于锁屏状态变化时按新状态重建（未解锁隐藏 / 解锁明文）。 */
    private var lastPosted: PostedOtp? = null

    fun onResolved(data: ResolvedAncsNotification) {
        if (!OtpPresentationPolicy.shouldNotify(data.otp)) return
        val otp = data.otp ?: return
        val token = UUID.randomUUID().toString()
        OtpTokenStore.put(token, otp)
        val source = OtpPlainDisplay.source(
            HistorySourceResolver.derive(data.appIdentifier, data.title),
        )
        lastPosted = PostedOtp(token, otp, source)
        postCopyNotification(token, otp, source, hideOnLockScreen())
    }

    /**
     * 锁屏状态变化时刷新最近一条验证码通知。
     * [hideOtp] 由调用方按事件显式给出，不在这里重新读取瞬时系统状态：
     *  - 熄屏（SCREEN_OFF）→ true，立即把通知正文覆盖为隐藏文案，避免旧明文残留；
     *  - 解锁完成（USER_PRESENT）→ false，私有正文恢复完整明文；
     *  - 亮屏（SCREEN_ON）→ 按设备认证状态判定。
     *
     * 只刷新「仍然存在」的通知：用户已划掉/系统已清除 → 不复活（lastPosted 清空）。
     * token 是否过期不阻断「锁屏时覆盖为隐藏」，否则旧明文会留在通知栏（实测问题）。
     */
    fun refreshForLockState(hideOtp: Boolean) {
        val posted = lastPosted ?: return
        if (!OtpRefreshPolicy.shouldRepost(
                hasLastPosted = true,
                notificationActive = isNotificationStillActive(),
            )
        ) {
            lastPosted = null
            return
        }
        postCopyNotification(posted.token, posted.otp, posted.source, hideOtp)
    }

    private data class PostedOtp(val token: String, val otp: String, val source: String)

    private fun isNotificationStillActive(): Boolean =
        notificationManager?.activeNotifications?.any { it.id == NOTIFICATION_ID } == true

    private fun postCopyNotification(token: String, otp: String, source: String, hideOtp: Boolean) {
        val copyIntent = Intent(context, SmsOtpCopyReceiver::class.java).apply {
            action = SmsOtpCopyReceiver.ACTION_COPY
            putExtra(SmsOtpCopyReceiver.EXTRA_TOKEN, token)
        }
        val copyPending = PendingIntent.getBroadcast(
            context,
            token.hashCode(),
            copyIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        // 正文按调用方给出的锁屏状态选择：未解锁显示隐藏文案，解锁后显示完整明文。
        val hiddenText = context.getString(R.string.connection_notification_otp_hidden)
        val bodyText = if (hideOtp) {
            hiddenText
        } else {
            val plainLine = context.getString(
                R.string.connection_notification_otp_from,
                OtpPlainDisplay.otp(otp),
                source,
            )
            "$plainLine\n${context.getString(OtpPresentationPolicy.notificationTextRes(autoCopyEnabled()))}"
        }

        val builder = Notification.Builder(context, OTP_CHANNEL_ID)
            .setSmallIcon(ICON)
            .setContentTitle(TITLE)
            .setContentText(bodyText)
            .setStyle(Notification.BigTextStyle().bigText(bodyText))
            .setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(
                // 公开版本始终为隐藏文案，锁屏界面绝不出现验证码正文。
                Notification.Builder(context, OTP_CHANNEL_ID)
                    .setSmallIcon(ICON)
                    .setContentTitle(TITLE)
                    .setContentText(hiddenText)
                    .build(),
            )
            .setOngoing(false)
            .setAutoCancel(true)

        // 复制按钮只在解锁后出现；锁屏时不展示，避免「盯着锁屏也能点复制」，
        // 也避免 token 已过期时出现点了却无法复制的按钮。
        if (!hideOtp && OtpTokenStore.isValid(token)) {
            builder.addAction(
                Notification.Action.Builder(Icon.createWithResource(context, ICON), ACTION_LABEL, copyPending)
                    .build(),
            )
        }

        try {
            notificationManager?.notify(NOTIFICATION_ID, builder.build())
        } catch (_: SecurityException) {
            // Lacking POST_NOTIFICATIONS on API 33+: cannot surface the notification, so the copy
            // action is unreachable. Drop the token rather than leave it unclickable in memory.
            OtpTokenStore.remove(token)
        }
    }

    private companion object {
        const val NOTIFICATION_ID = 1002
        const val TITLE = "双机验证码"
        const val ACTION_LABEL = "复制验证码"
        val ICON = R.drawable.ic_bridge_status
    }
}