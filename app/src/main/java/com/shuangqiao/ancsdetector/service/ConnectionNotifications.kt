package com.shuangqiao.ancsdetector.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import com.shuangqiao.ancsdetector.MainActivity
import com.shuangqiao.ancsdetector.R
import com.shuangqiao.ancsdetector.ShuangqiaoApp
import com.shuangqiao.ancsdetector.bluetooth.AncsConnectionState
import com.shuangqiao.ancsdetector.history.HistoryRecord
import java.util.UUID

object ConnectionNotifications {
    const val NOTIFICATION_ID = 1001
    const val CHANNEL_ID = "ancs_connection"

    /** Independent channel for the privacy-safe OTP copy notification (review rework J). */
    const val OTP_CHANNEL_ID = "ancs_otp"

    private var copyActionToken: String? = null
    private var copyActionTokenOtp: String? = null

    /** 最近一次“复制验证码”操作结果：复制成功的验证码 / 最近失败时间。 */
    @Volatile
    private var lastCopiedOtp: String? = null

    @Volatile
    private var lastCopyFailedAt: Long? = null

    /** 由 [SmsOtpCopyReceiver] 在复制成功后调用：把“（已复制）”写进通知正文。 */
    fun markCopySuccess(otp: String) {
        lastCopiedOtp = otp
        lastCopyFailedAt = null
    }

    /** 由 [SmsOtpCopyReceiver] 在复制失败时调用：在通知正文显示短暂“（复制失败）”。 */
    fun markCopyFailure() {
        lastCopiedOtp = null
        lastCopyFailedAt = System.currentTimeMillis()
    }

    /**
     * 复制动作后立即重建并重发当前通知，让“（已复制）/（复制失败）”正文及时出现在通知栏。
     * 供 [SmsOtpCopyReceiver] 在标记状态后调用；否则标记写入内存但通知不会自动刷新。
     */
    fun refresh(context: Context, app: ShuangqiaoApp) {
        val state = app.connectionRepository.state.value
        val latestOtp = latestOtpSnapshot(app.historyRepository.records.value)
        val deviceLocked = context.getSystemService(android.app.KeyguardManager::class.java)
            ?.isDeviceLocked == true
        val notification = build(
            context = context,
            state = state,
            latestOtp = latestOtp,
            // 统一走进程级单一状态源：熄屏后即使系统瞬时状态尚未更新，也保持隐藏。
            hideOnLockScreen = app.otpVisibilityState.shouldHideOtp(deviceLocked),
        )
        context.getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, notification)
    }

    /** 从历史记录中取时间最新的一条验证码快照（与服务内逻辑一致）。 */
    fun latestOtpSnapshot(records: List<HistoryRecord>): LatestOtpSnapshot? =
        records.asSequence()
            .mapNotNull { record ->
                record.otp?.let { otp -> LatestOtpSnapshot(otp, record.source, record.timestampMillis) }
            }
            .maxByOrNull { it.timestampMillis }

    fun createChannels(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.connection_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = context.getString(R.string.connection_channel_description)
                setSound(null, null)
                enableVibration(false)
            },
        )
        val otpChannel = NotificationChannel(
            OTP_CHANNEL_ID,
            context.getString(R.string.otp_channel_name),
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = context.getString(R.string.otp_channel_description)
            setSound(null, null)
            enableVibration(false)
        }
        manager.createNotificationChannel(otpChannel)
    }

    fun build(
        context: Context,
        state: AncsConnectionState,
        latestOtp: LatestOtpSnapshot? = null,
        /** 设备未解锁（认证未完成）时为 true：私有正文与公开版本均隐藏验证码。 */
        hideOnLockScreen: Boolean = true,
        nowMillis: Long = System.currentTimeMillis(),
    ): Notification {
        val openApp = PendingIntent.getActivity(
            context,
            NOTIFICATION_ID,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val text = contentText(context, state, latestOtp, nowMillis, hideOnLockScreen)
        val builder = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_bridge_status)
            .setContentTitle(ConnectionNotificationContent.title(context, state))
            .setContentText(text)
            .setContentIntent(openApp)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
        if (state == AncsConnectionState.Ready) {
            builder.setStyle(Notification.BigTextStyle().bigText(text))
        }
        addCopyAction(context, builder, state, latestOtp)
        val hiddenText = context.getString(R.string.connection_notification_otp_hidden)
        return builder
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion(context, state, hiddenText))
            .build()
    }

    /**
     * 正文：连接状态 + 最近的验证码行（仅已连接时展示）。
     *
     * 锁屏未认证（[hideOnLockScreen] 为 true）时，私有正文也先显示隐藏文案，
     * 不把验证码写进通知；认证完成后由锁屏事件重建为明文。
     * 解锁后验证码按 [OtpPlainDisplay] 完整、原样、明文：不隐藏、不打码、不脱敏、不截断、
     * 不用占位符；发送方 95566 显示为「中国银行 95566」。
     * 非验证码内容（连接状态、空态、复制状态后缀）保持原逻辑。
     */
    private fun contentText(
        context: Context,
        state: AncsConnectionState,
        latestOtp: LatestOtpSnapshot?,
        nowMillis: Long,
        hideOnLockScreen: Boolean,
    ): String {
        val stateText = ConnectionNotificationContent.text(context, state)
        if (state != AncsConnectionState.Ready) return stateText
        if (latestOtp == null) {
            return "$stateText\n${context.getString(R.string.connection_notification_no_otp)}"
        }
        if (hideOnLockScreen) {
            return "$stateText\n${context.getString(R.string.connection_notification_otp_hidden)}"
        }
        // 验证码内容完整原样；来源不截断（95566 按产品指定映射）。
        val composed = context.getString(
            R.string.connection_notification_otp_from,
            OtpPlainDisplay.otp(latestOtp.otp),
            OtpPlainDisplay.source(latestOtp.source),
        )
        val status = LatestOtpContent.copyStatus(
            latestOtp = latestOtp.otp,
            copiedOtp = lastCopiedOtp,
            copyFailedAtMillis = lastCopyFailedAt,
            nowMillis = nowMillis,
        )
        val statusSuffix = when (status) {
            CopyStatus.COPIED -> context.getString(R.string.connection_notification_copied)
            CopyStatus.FAILED -> context.getString(R.string.connection_notification_copy_failed)
            CopyStatus.NONE -> ""
        }
        val expired = nowMillis - latestOtp.timestampMillis >= LatestOtpContent.EXPIRY_MILLIS
        val expiredSuffix = if (expired) {
            context.getString(R.string.connection_notification_otp_expired_suffix)
        } else {
            ""
        }
        val full = composed + expiredSuffix + statusSuffix
        return "$stateText\n$full"
    }

    /**
     * 锁屏公开版本：始终为隐藏文案，绝不包含验证码正文。
     * 无论设备是否已认证，公开版本都不得泄露验证码（与「解锁即明文」不同层：公开版本
     * 面向锁屏/敏感场景，私有正文才承载明文）。
     */
    private fun publicVersion(
        context: Context,
        state: AncsConnectionState,
        hiddenText: String,
    ): Notification =
        Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_bridge_status)
            .setContentTitle(ConnectionNotificationContent.title(context, state))
            .setContentText(hiddenText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()

    /**
     * 复制动作复用 [OtpTokenStore] + [SmsOtpCopyReceiver] 的 token 机制（与 1002 相同方式），
     * token 按验证码值缓存，重建通知时刷新其过期时间，不产生重复 token。
     */
    private fun addCopyAction(
        context: Context,
        builder: Notification.Builder,
        state: AncsConnectionState,
        latestOtp: LatestOtpSnapshot?,
    ) {
        if (state != AncsConnectionState.Ready || latestOtp == null) return
        val token = copyActionTokenFor(latestOtp.otp)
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
        builder.addAction(
            Notification.Action.Builder(
                Icon.createWithResource(context, R.drawable.ic_content_copy),
                context.getString(R.string.connection_notification_copy_action),
                copyPending,
            ).build(),
        )
    }

    private fun copyActionTokenFor(otp: String): String {
        if (copyActionToken == null || copyActionTokenOtp != otp) {
            copyActionToken = UUID.randomUUID().toString()
            copyActionTokenOtp = otp
        }
        val token = requireNotNull(copyActionToken)
        OtpTokenStore.put(token, otp)
        return token
    }
}