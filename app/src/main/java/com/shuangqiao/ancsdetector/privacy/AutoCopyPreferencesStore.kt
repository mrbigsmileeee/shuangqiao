package com.shuangqiao.ancsdetector.privacy

import com.shuangqiao.ancsdetector.device.StringPreferences

interface AutoCopyPreferencesStore {
    fun isAutoCopyEnabled(): Boolean
    fun setAutoCopyEnabled(enabled: Boolean)
}

class PreferencesAutoCopyPreferencesStore(
    private val preferences: StringPreferences,
) : AutoCopyPreferencesStore {
    override fun isAutoCopyEnabled(): Boolean =
        preferences.getString(KEY_AUTO_COPY)
            ?.trim()
            ?.let { it == VALUE_ENABLED }
            ?: true

    override fun setAutoCopyEnabled(enabled: Boolean) {
        preferences.putString(KEY_AUTO_COPY, if (enabled) VALUE_ENABLED else VALUE_DISABLED)
    }

    private companion object {
        const val KEY_AUTO_COPY = "auto_copy_enabled"
        const val VALUE_ENABLED = "1"
        const val VALUE_DISABLED = "0"
    }
}
