package com.shuangqiao.ancsdetector.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import com.shuangqiao.ancsdetector.MainActivity
import com.shuangqiao.ancsdetector.R
import com.shuangqiao.ancsdetector.bluetooth.AncsConnectionState

object ConnectionNotifications {
    const val NOTIFICATION_ID = 1001
    const val CHANNEL_ID = "ancs_connection"

    /** Independent channel for the privacy-safe OTP copy notification (review rework J). */
    const val OTP_CHANNEL_ID = "ancs_otp"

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

    fun build(context: Context, state: AncsConnectionState): Notification {
        val openApp = PendingIntent.getActivity(
            context,
            NOTIFICATION_ID,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_bridge_status)
            .setContentTitle(ConnectionNotificationContent.title(state))
            .setContentText(ConnectionNotificationContent.text(state))
            .setContentIntent(openApp)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .build()
    }
}
