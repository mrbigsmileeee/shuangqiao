package com.shuangqiao.ancsdetector.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PreferencesLastDeviceStoreTest {
    @Test
    fun `save and read preserve address and trimmed label`() {
        val store = PreferencesLastDeviceStore(FakeStringPreferences())

        store.save(SavedDevice(address = "AA:BB:CC:DD:EE:FF", label = "  iPhone  "))

        assertEquals(
            SavedDevice(address = "AA:BB:CC:DD:EE:FF", label = "iPhone"),
            store.read(),
        )
    }

    @Test
    fun `clear removes the remembered device`() {
        val store = PreferencesLastDeviceStore(FakeStringPreferences())
        store.save(SavedDevice(address = "AA:BB:CC:DD:EE:FF", label = "iPhone"))

        store.clear()

        assertNull(store.read())
    }

    @Test
    fun `missing or blank address is treated as no remembered device`() {
        val missing = PreferencesLastDeviceStore(FakeStringPreferences())
        val blankPreferences = FakeStringPreferences().apply {
            putString("last_device_address", "   ")
            putString("last_device_label", "iPhone")
        }

        assertNull(missing.read())
        assertNull(PreferencesLastDeviceStore(blankPreferences).read())
    }

    @Test
    fun `blank label is normalized to null`() {
        val store = PreferencesLastDeviceStore(FakeStringPreferences())

        store.save(SavedDevice(address = "AA:BB:CC:DD:EE:FF", label = "   "))

        assertEquals(SavedDevice("AA:BB:CC:DD:EE:FF", null), store.read())
    }

    @Test
    fun `store writes only address and label keys`() {
        val preferences = FakeStringPreferences()
        val store = PreferencesLastDeviceStore(preferences)

        store.save(SavedDevice(address = "AA:BB:CC:DD:EE:FF", label = "iPhone"))

        assertEquals(setOf("last_device_address", "last_device_label"), preferences.keys())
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

        fun keys(): Set<String> = values.keys
    }
}
