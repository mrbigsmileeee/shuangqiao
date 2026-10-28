package com.shuangqiao.ancsdetector.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.shuangqiao.ancsdetector.ShuangqiaoApp

/**
 * Handles the backup "复制验证码" action. The PendingIntent carries only a random token; the
 * plaintext code is consumed from [OtpTokenStore] and copied through the same controller used by
 * automatic and history-row copies.
 */
class SmsOtpCopyReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_COPY) return
        val token = intent.getStringExtra(EXTRA_TOKEN) ?: return
        val code = OtpTokenStore.consume(token) ?: return
        val app = context.applicationContext as? ShuangqiaoApp ?: return
        app.clipboardController.write(code)
    }

    companion object {
        const val ACTION_COPY = "com.shuangqiao.ancsdetector.action.COPY_OTP"
        const val EXTRA_TOKEN = "token"
    }
}
