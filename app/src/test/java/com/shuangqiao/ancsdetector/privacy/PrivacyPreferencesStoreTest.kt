package com.shuangqiao.ancsdetector.privacy

import com.shuangqiao.ancsdetector.device.StringPreferences
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PrivacyPreferencesStoreTest {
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
        assertTrue(PreferencesPrivacyPreferencesStore(FakePreferences()).isPrivacyDisplayEnabled())
    }

    @Test
    fun `toggle round trips through the same preferences`() {
        val preferences = FakePreferences()
        PreferencesPrivacyPreferencesStore(preferences).setPrivacyDisplayEnabled(false)
        assertFalse(PreferencesPrivacyPreferencesStore(preferences).isPrivacyDisplayEnabled())

        PreferencesPrivacyPreferencesStore(preferences).setPrivacyDisplayEnabled(true)
        assertTrue(PreferencesPrivacyPreferencesStore(preferences).isPrivacyDisplayEnabled())
    }
}