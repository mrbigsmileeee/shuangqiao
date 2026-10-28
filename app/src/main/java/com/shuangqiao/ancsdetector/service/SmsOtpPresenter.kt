package com.shuangqiao.ancsdetector.service

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import com.shuangqiao.ancsdetector.R
import com.shuangqiao.ancsdetector.ancs.ResolvedAncsNotification
import com.shuangqiao.ancsdetector.service.ConnectionNotifications.OTP_CHANNEL_ID
import java.util.UUID

/**
 * Automatically copies a resolved OTP and posts a privacy-safe Android notification with a backup copy action.
 *
 * Contract obligations enforced here:
 *  - Content is never shown: the notification text is a fixed automatic-copy confirmation and the
 *    lock-screen public version is identical (contract #12). No code or body is ever placed in the
 *    notification, ticker, or extras.
 *  - The copy action carries only a random token, resolved to the code in memory by
 *    [SmsOtpCopyReceiver] (contract #13).
 *  - When no OTP is recognized the notification is suppressed entirely, to avoid a false signal and to
 *    keep sensitive SMS bodies out of the notification shade (contract #11/#15).
 *
 * No logging of code/body occurs in this class.
 */
class SmsOtpPresenter(
    private val context: Context,
    private val clipboardController: ClipboardController,
) {
    private val notificationManager = context.getSystemService(NotificationManager::class.java)

    fun onResolved(data: ResolvedAncsNotification) {
        if (!OtpPresentationPolicy.shouldNotify(data.otp)) return
        val otp = data.otp ?: return
        clipboardController.write(otp)
        val token = UUID.randomUUID().toString()
        OtpTokenStore.put(token, otp)
        postCopyNotification(token)
    }

    private fun postCopyNotification(token: String) {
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

        val builder = Notification.Builder(context, OTP_CHANNEL_ID)
            .setSmallIcon(ICON)
            .setContentTitle(TITLE)
            .setContentText(OtpPresentationPolicy.notificationText())
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(
                Notification.Builder(context, OTP_CHANNEL_ID)
                    .setSmallIcon(ICON)
                    .setContentTitle(TITLE)
                    .setContentText(OtpPresentationPolicy.notificationText())
                    .build(),
            )
            .setOngoing(false)
            .setAutoCancel(true)
            .addAction(
                Notification.Action.Builder(Icon.createWithResource(context, ICON), ACTION_LABEL, copyPending)
                    .build(),
            )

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
        const val TITLE = "双桥"
        const val ACTION_LABEL = "复制验证码"
        val ICON = R.drawable.ic_bridge_status
    }
}
