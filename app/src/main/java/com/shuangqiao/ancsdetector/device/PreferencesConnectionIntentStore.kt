package com.shuangqiao.ancsdetector.device

/**
 * [ConnectionIntentStore] 的偏好存储实现。
 *
 * [StringPreferences] 只支持字符串，故布尔值以 "true"/"false" 编码；缺省值：
 * 自动连接期望 = true（配对后即期望保持连接），用户暂停 = false。
 */
class PreferencesConnectionIntentStore(
    private val preferences: StringPreferences,
) : ConnectionIntentStore {
    override fun isAutoConnectWanted(): Boolean =
        preferences.getString(KEY_WANTED)?.toBooleanStrictOrNull() ?: true

    override fun isPausedByUser(): Boolean =
        preferences.getString(KEY_PAUSED)?.toBooleanStrictOrNull() ?: false

    override fun setPausedByUser(paused: Boolean) {
        preferences.putString(KEY_PAUSED, paused.toString())
    }

    companion object {
        /** SharedPreferences 文件名：App 与开机接收器必须共用同一名字才能读到同一份意图。 */
        const val PREFERENCES_NAME = "shuangqiao_connection_intent"

        private const val KEY_WANTED = "auto_connect_wanted"
        private const val KEY_PAUSED = "paused_by_user"
    }
}