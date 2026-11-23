package com.shuangqiao.ancsdetector.device

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PreferencesConnectionIntentStoreTest {
    private val preferences = InMemoryStringPreferences()

    @Test
    fun `defaults to wanted and not paused`() {
        val store = PreferencesConnectionIntentStore(preferences)

        assertTrue(store.isAutoConnectWanted())
        assertFalse(store.isPausedByUser())
    }

    @Test
    fun `pause persists across store instances and can be cleared`() {
        PreferencesConnectionIntentStore(preferences).setPausedByUser(true)
        assertTrue(PreferencesConnectionIntentStore(preferences).isPausedByUser())

        PreferencesConnectionIntentStore(preferences).setPausedByUser(false)
        assertFalse(PreferencesConnectionIntentStore(preferences).isPausedByUser())
    }

    private class InMemoryStringPreferences : StringPreferences {
        private val values = mutableMapOf<String, String?>()

        override fun getString(key: String): String? = values[key]

        override fun putString(key: String, value: String?) {
            values[key] = value
        }

        override fun remove(vararg keys: String) {
            keys.forEach { values.remove(it) }
        }
    }
}