package com.shuangqiao.ancsdetector.privacy

import com.shuangqiao.ancsdetector.device.StringPreferences
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgreementPreferencesStoreTest {
    @Test
    fun acceptanceIsPersistedForCurrentVersion() {
        val preferences = FakeStringPreferences()
        val store = PreferencesAgreementPreferencesStore(preferences)

        assertFalse(store.isCurrentVersionAccepted())
        store.acceptCurrentVersion()
        assertTrue(PreferencesAgreementPreferencesStore(preferences).isCurrentVersionAccepted())
    }

    @Test
    fun unknownOrOldVersionIsNotAccepted() {
        val preferences = FakeStringPreferences().apply {
            putString("accepted_agreement_version", "old")
        }

        assertFalse(PreferencesAgreementPreferencesStore(preferences).isCurrentVersionAccepted())
    }

    private class FakeStringPreferences : StringPreferences {
        private val values = mutableMapOf<String, String>()

        override fun getString(key: String): String? = values[key]

        override fun putString(key: String, value: String?) {
            if (value == null) values.remove(key) else values[key] = value
        }

        override fun remove(vararg keys: String) {
            keys.forEach(values::remove)
        }
    }
}
