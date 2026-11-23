package com.shuangqiao.ancsdetector.privacy

import com.shuangqiao.ancsdetector.device.StringPreferences
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoCopyPreferencesStoreTest {
    private class FakePreferences : StringPreferences {
        private val values = mutableMapOf<String, String>()

        override fun getString(key: String): String? = values[key]

        override fun putString(key: String, value: String?) {
            if (value == null) values.remove(key) else values[key] = value
        }

        override fun remove(vararg keys: String) {
            keys.forEach(values::remove)
        }
    }

    @Test
    fun `defaults to enabled when nothing is stored`() {
        assertTrue(PreferencesAutoCopyPreferencesStore(FakePreferences()).isAutoCopyEnabled())
    }

    @Test
    fun `toggle round trips through the same preferences`() {
        val preferences = FakePreferences()
        PreferencesAutoCopyPreferencesStore(preferences).setAutoCopyEnabled(false)
        assertFalse(PreferencesAutoCopyPreferencesStore(preferences).isAutoCopyEnabled())

        PreferencesAutoCopyPreferencesStore(preferences).setAutoCopyEnabled(true)
        assertTrue(PreferencesAutoCopyPreferencesStore(preferences).isAutoCopyEnabled())
    }
}
