package com.shuangqiao.ancsdetector.onboarding

import com.shuangqiao.ancsdetector.device.StringPreferences
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PermissionRequestHistoryTest {
    @Test fun `request flags default to false`() {
        val history = PreferencesPermissionRequestHistory(FakePreferences())
        assertFalse(history.wasBluetoothPermissionRequested())
        assertFalse(history.wasNotificationPermissionRequested())
    }

    @Test fun `request flags survive a new history instance`() {
        val preferences = FakePreferences()
        PreferencesPermissionRequestHistory(preferences).apply {
            markBluetoothPermissionRequested()
            markNotificationPermissionRequested()
        }
        PreferencesPermissionRequestHistory(preferences).apply {
            assertTrue(wasBluetoothPermissionRequested())
            assertTrue(wasNotificationPermissionRequested())
        }
    }

    @Test fun `notification request policy prevents repeated automatic prompts`() {
        assertTrue(NotificationPermissionRequestPolicy.shouldRequest(true, false, false))
        assertFalse(NotificationPermissionRequestPolicy.shouldRequest(true, false, true))
        assertFalse(NotificationPermissionRequestPolicy.shouldRequest(true, true, false))
        assertFalse(NotificationPermissionRequestPolicy.shouldRequest(false, false, false))
    }

    private class FakePreferences : StringPreferences {
        private val values = mutableMapOf<String, String>()
        override fun getString(key: String): String? = values[key]
        override fun putString(key: String, value: String?) { if (value == null) values.remove(key) else values[key] = value }
        override fun remove(vararg keys: String) { keys.forEach(values::remove) }
    }
}
