package com.shuangqiao.ancsdetector.device

interface StringPreferences {
    fun getString(key: String): String?
    fun putString(key: String, value: String?)
    fun remove(vararg keys: String)
}
