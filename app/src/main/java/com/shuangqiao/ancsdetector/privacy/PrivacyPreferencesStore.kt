package com.shuangqiao.ancsdetector.privacy

import com.shuangqiao.ancsdetector.device.StringPreferences

/**
 * 隐私显示开关持久化。安全默认：开启（默认打码）。
 * 存储仅含开关值，不含任何验证码内容。
 */
interface PrivacyPreferencesStore {
    fun isPrivacyDisplayEnabled(): Boolean
    fun setPrivacyDisplayEnabled(enabled: Boolean)
}

class PreferencesPrivacyPreferencesStore(
    private val preferences: StringPreferences,
) : PrivacyPreferencesStore {
    override fun isPrivacyDisplayEnabled(): Boolean =
        preferences.getString(KEY_PRIVACY_DISPLAY)
            ?.trim()
            ?.let { it == VALUE_ENABLED }
            ?: true

    override fun setPrivacyDisplayEnabled(enabled: Boolean) {
        preferences.putString(KEY_PRIVACY_DISPLAY, if (enabled) VALUE_ENABLED else VALUE_DISABLED)
    }

    private companion object {
        const val KEY_PRIVACY_DISPLAY = "privacy_display_enabled"
        const val VALUE_ENABLED = "1"
        const val VALUE_DISABLED = "0"
    }
}
