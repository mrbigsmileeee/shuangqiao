package com.shuangqiao.ancsdetector.history

import com.shuangqiao.ancsdetector.device.StringPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PreferencesFilterBarStoreTest {
    @Test
    fun `write and read preserve custom source and active filter`() {
        val preferences = FakeStringPreferences()
        val store = PreferencesFilterBarStore(preferences)
        val expected = FilterBarPreferences(
            customAppIdentifier = "com.laiwang.DingTalk",
            activeFilter = FilterBarState.ACTIVE_FILTER_WECHAT,
        )

        store.write(expected)

        assertEquals(expected, store.read())
    }

    @Test
    fun `custom binding is written even when active filter is not custom`() {
        // 关键回归：自定义绑定与选中态解耦，切到其他筛选时绑定不能被清掉。
        val preferences = FakeStringPreferences()
        val store = PreferencesFilterBarStore(preferences)

        store.write(
            FilterBarPreferences(
                customAppIdentifier = "com.laiwang.DingTalk",
                activeFilter = FilterBarState.ACTIVE_FILTER_OTP,
            ),
        )

        val read = store.read()
        assertEquals("com.laiwang.DingTalk", read.customAppIdentifier)
        assertEquals(FilterBarState.ACTIVE_FILTER_OTP, read.activeFilter)
    }

    @Test
    fun `write removes active filter when selecting all`() {
        val preferences = FakeStringPreferences()
        val store = PreferencesFilterBarStore(preferences)
        store.write(FilterBarPreferences(activeFilter = FilterBarState.ACTIVE_FILTER_OTP))

        store.write(FilterBarPreferences())

        assertNull(store.read().activeFilter)
    }

    @Test
    fun `write cleans up legacy custom and wechat binding keys`() {
        // 旧版本可能留下自定义来源与微信键绑定；新版本不再使用这些键，写入时应清除。
        val preferences = FakeStringPreferences().apply {
            putString("history_filter_custom_app", "com.laiwang.DingTalk")
            putString("history_filter_wechat_app", "com.tencent.mqq")
            putString("history_filter_wechat_unset", "1")
        }
        val store = PreferencesFilterBarStore(preferences)

        store.write(FilterBarPreferences())

        assertNull(preferences.getString("history_filter_custom_app"))
        assertNull(preferences.getString("history_filter_wechat_app"))
        assertNull(preferences.getString("history_filter_wechat_unset"))
    }

    private class FakeStringPreferences : StringPreferences {
        private val values = linkedMapOf<String, String>()

        override fun getString(key: String): String? = values[key]

        override fun putString(key: String, value: String?) {
            if (value == null) values.remove(key) else values[key] = value
        }

        override fun remove(vararg keys: String) {
            keys.forEach(values::remove)
        }
    }
}