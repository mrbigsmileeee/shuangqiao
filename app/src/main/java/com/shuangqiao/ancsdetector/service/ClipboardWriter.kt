package com.shuangqiao.ancsdetector.service

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.PersistableBundle

interface ClipboardWriter {
    fun write(text: String, isSensitive: Boolean)
    fun currentText(): String?
    fun clear()
}

class AndroidClipboardWriter(context: Context) : ClipboardWriter {
    private val clipboard = context.applicationContext.getSystemService(ClipboardManager::class.java)

    override fun write(text: String, isSensitive: Boolean) {
        val manager = checkNotNull(clipboard) { "Clipboard service is unavailable" }
        val clip = ClipData.newPlainText(LABEL, text)
        if (isSensitive && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val extras = PersistableBundle()
            extras.putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
            clip.description.extras = extras
        }
        manager.setPrimaryClip(clip)
    }

    override fun currentText(): String? = clipboard
        ?.primaryClip
        ?.takeIf { it.itemCount > 0 }
        ?.getItemAt(0)
        ?.text
        ?.toString()

    override fun clear() {
        val manager = clipboard ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            manager.clearPrimaryClip()
        } else {
            @Suppress("DEPRECATION")
            manager.setPrimaryClip(ClipData.newPlainText("", ""))
        }
    }

    private companion object {
        const val LABEL = "otp"
    }
}
