package com.shuangqiao.ancsdetector.service

import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipDescription
import android.content.Context
import android.content.Intent
import android.content.ClipboardManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle

/**
 * Performs the actual clipboard copy when the user taps "复制验证码", then schedules a 60-second
 * cleanup that only clears the clipboard if it still holds the same value (contract #14).
 *
 * The intent only carries a random [EXTRA_TOKEN]; the plaintext code is resolved from
 * [OtpTokenStore] in memory and is never present in the intent, logs, or notification (contract #11/#13/#15).
 */
class SmsOtpCopyReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_COPY) return
        val token = intent.getStringExtra(EXTRA_TOKEN) ?: return
        val code = OtpTokenStore.consume(token) ?: return

        val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return
        val clip = ClipData.newPlainText(LABEL, code)
        // On Android 13+ mark the clip as sensitive so the system hides its preview (review rework G).
        // ClipData.newPlainText() may leave ClipDescription.extras null, so the safe-call above would
        // be a no-op: build a PersistableBundle explicitly and assign it back (low-cost fix).
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val extras = PersistableBundle()
            extras.putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
            clip.description.extras = extras
        }
        clipboard.setPrimaryClip(clip)

        // Clear after 60s only if the clipboard still holds this exact value.
        Handler(Looper.getMainLooper()).postDelayed({
            val current = clipboard.primaryClip
                ?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)?.text?.toString()
            if (current == code) clearClipboard(clipboard)
        }, CLEAR_DELAY_MILLIS)
    }

    private fun clearClipboard(clipboard: ClipboardManager) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            clipboard.clearPrimaryClip()
        } else {
            @Suppress("DEPRECATION")
            clipboard.setPrimaryClip(ClipData.newPlainText("", ""))
        }
    }

    companion object {
        const val ACTION_COPY = "com.shuangqiao.ancsdetector.action.COPY_OTP"
        const val EXTRA_TOKEN = "token"
        private const val LABEL = "otp"
        private const val CLEAR_DELAY_MILLIS = 60_000L
    }
}
