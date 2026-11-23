package com.shuangqiao.ancsdetector.history

import com.shuangqiao.ancsdetector.device.StringPreferences

/**
 * 筛选行的持久化：自定义来源键绑定 + 上次选中态，重启不失。
 * 微信键已锁定为只读（固定微信），无需持久化其绑定。
 */
interface FilterBarStore {
    fun read(): FilterBarPreferences
    fun write(prefs: FilterBarPreferences)
}

/**
 * 采用与 PreferencesLastDeviceStore 完全相同的 AndroidStringPreferences 风格。
 * 只持久化「结构化配置」（自定义来源 id、选中态键名），不含任何通知内容。
 */
class PreferencesFilterBarStore(
    private val preferences: StringPreferences,
) : FilterBarStore {

    override fun read(): FilterBarPreferences = FilterBarPreferences(
        customAppIdentifier = readClean(KEY_CUSTOM_APP),
        activeFilter = readClean(KEY_ACTIVE_FILTER),
    )

    override fun write(prefs: FilterBarPreferences) {
        putOrRemove(KEY_CUSTOM_APP, prefs.customAppIdentifier)
        putOrRemove(KEY_ACTIVE_FILTER, prefs.activeFilter)
        // 微信键已锁定为只读：清理旧版本遗留的微信绑定键，避免残留数据干扰新逻辑。
        preferences.remove(KEY_WECHAT_APP_LEGACY, KEY_WECHAT_UNSET_LEGACY)
    }

    private fun readClean(key: String): String? =
        preferences.getString(key)?.trim()?.takeIf { it.isNotEmpty() }

    private fun putOrRemove(key: String, value: String?) {
        if (value.isNullOrEmpty()) preferences.remove(key) else preferences.putString(key, value)
    }

    private companion object {
        const val KEY_CUSTOM_APP = "history_filter_custom_app"
        const val KEY_ACTIVE_FILTER = "history_filter_active"
        /** 旧版本（微信键可改绑时期）遗留的存储键；为兼容升级，写入时清除。 */
        const val KEY_WECHAT_APP_LEGACY = "history_filter_wechat_app"
        const val KEY_WECHAT_UNSET_LEGACY = "history_filter_wechat_unset"
    }
}