package com.shuangqiao.ancsdetector.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.widget.Toast
import com.shuangqiao.ancsdetector.R
import com.shuangqiao.ancsdetector.ShuangqiaoApp

/**
 * Handles the backup "复制验证码" action. The PendingIntent carries only a random token; the
 * plaintext code is consumed from [OtpTokenStore] and copied through the same controller used by
 * automatic and history-row copies.
 *
 * 点击复制按钮只会触发本广播（不打开任何页面）。复制结果有两层反馈：
 *  1) 常驻通知正文追加「（已复制）」/「（复制失败，请点开应用重试）」——通过
 *     [ConnectionNotifications.markCopySuccess]/[markCopyFailure] + [ConnectionNotifications.refresh]
 *     立刻重发通知，通知栏内即可看到；
 *  2) 同时给出 Toast，作为应用在前台时的瞬时反馈。
 */
class SmsOtpCopyReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_COPY) return
        val app = context.applicationContext as? ShuangqiaoApp

        val token = intent.getStringExtra(EXTRA_TOKEN)
        val code = token?.let { OtpTokenStore.consume(it) }

        if (code == null || app == null) {
            ConnectionNotifications.markCopyFailure()
            toast(context, R.string.otp_copy_failed)
            app?.let { ConnectionNotifications.refresh(context, it) }
            return
        }

        app.clipboardController.write(code)
        ConnectionNotifications.markCopySuccess(code)
        toast(context, R.string.otp_copied)
        ConnectionNotifications.refresh(context, app)
    }

    private fun toast(context: Context, resId: Int) {
        Toast.makeText(context, context.getString(resId), Toast.LENGTH_SHORT).show()
    }

    companion object {
        const val ACTION_COPY = "com.shuangqiao.ancsdetector.action.COPY_OTP"
        const val EXTRA_TOKEN = "token"
    }
}