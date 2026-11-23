package com.shuangqiao.ancsdetector.device

import android.content.SharedPreferences

class AndroidStringPreferences(
    private val preferences: SharedPreferences,
    /**
     * 底层存储的稳定身份（Codex 本轮第 2 处）。
     *
     * 默认直接用 [SharedPreferences] 实例本身：进程内 `getSharedPreferences(name)` 对同一个
     * name 返回**同一个实例**，所以「同一份底层偏好 → 多个 [AndroidStringPreferences] 包装
     * 对象 → 同一个身份 → 同一把锁」，不会因为多造一个包装就冒出第二把锁。
     *
     * 若某处确实拿不到同一个实例（例如来自不同的 Context 实现），由调用方传入一个能代表
     * 该存储的稳定对象（如文件名常量）把它钉住。
     *
     * **边界**：这把锁只在**进程内**有效。跨进程（多进程/多 APK 共用一份偏好）不构成保护，
     * 也不得被当成跨进程保护来宣传。
     */
    override val storageIdentity: Any = preferences,
) : StringPreferences {
    override fun getString(key: String): String? = preferences.getString(key, null)

    override fun putString(key: String, value: String?) {
        preferences.edit().apply {
            if (value == null) remove(key) else putString(key, value)
        }.apply()
    }

    /**
     * 用 `commit()` 而非 `apply()`：解绑欠账这类「写完进程就可能被杀」的状态，
     * 必须等真正写入才返回（fix8 P1-4）。
     *
     * 返回值直接返回给上层：写盘失败时调用方不能继续按「恢复依据已保存」行事（fix9 P1-4）。
     */
    @Suppress("ApplySharedPref")
    override fun putStringBlocking(key: String, value: String?): Boolean =
        preferences.edit().apply {
            if (value == null) remove(key) else putString(key, value)
        }.commit()

    override fun remove(vararg keys: String) {
        preferences.edit().apply {
            keys.forEach(::remove)
        }.apply()
    }

    /** 单 editor 原子删除并 commit：任一 key 删除失败整体返回 false，绝不部分落盘后报成功。 */
    @Suppress("ApplySharedPref")
    override fun removeBlocking(vararg keys: String): Boolean =
        preferences.edit().apply {
            keys.forEach(::remove)
        }.commit()

    /** 单 editor 原子写入整批 key 并一次 commit：地址与名称同批次落盘，不会留下半批次。 */
    @Suppress("ApplySharedPref")
    override fun putStringsBlocking(entries: Map<String, String?>): Boolean =
        preferences.edit().apply {
            entries.forEach { (k, v) -> if (v == null) remove(k) else putString(k, v) }
        }.commit()
}
