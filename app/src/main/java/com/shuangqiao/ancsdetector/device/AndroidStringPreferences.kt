package com.shuangqiao.ancsdetector.device

import android.content.SharedPreferences

class AndroidStringPreferences(
    private val preferences: SharedPreferences,
) : StringPreferences {
    override fun getString(key: String): String? = preferences.getString(key, null)

    override fun putString(key: String, value: String?) {
        preferences.edit().apply {
            if (value == null) remove(key) else putString(key, value)
        }.apply()
    }

    override fun remove(vararg keys: String) {
        preferences.edit().apply {
            keys.forEach(::remove)
        }.apply()
    }
}
