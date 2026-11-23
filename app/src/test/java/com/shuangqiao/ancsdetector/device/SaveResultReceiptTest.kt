package com.shuangqiao.ancsdetector.device

import org.junit.Assert.*
import org.junit.Test

/**
 * 004249: save must expose an explicit success/failure receipt so callers never claim
 * "configured" for an unconfirmed save. Also a source-level check that MainViewModel's three
 * device-memory save sites consume that receipt and do not set Configured on failure.
 */
class SaveResultReceiptTest {
    private class Backend {
        var fail = false
        val identity = Any()
        fun prefs() = object : StringPreferences {
            override val storageIdentity: Any get() = identity
            override fun getString(key: String): String? = if (key == "last_device_address") "AA:BB:CC:DD:EE:FF" else null
            override fun putString(key: String, value: String?) = Unit
            override fun putStringsBlocking(entries: Map<String, String?>): Boolean = !fail
            override fun remove(vararg keys: String) = Unit
            override fun removeBlocking(vararg keys: String): Boolean = true
        }
    }

    @Test fun saveWithResultReturnsTrueOnDurableSave() {
        val b = Backend()
        val store = PreferencesLastDeviceStore(b.prefs())
        assertTrue("durable save must report success", store.saveWithResult(SavedDevice("AA:BB:CC:DD:EE:FF", "iPhone")))
    }

    @Test fun saveWithResultReturnsFalseOnFailedSave() {
        val b = Backend()
        b.fail = true
        val store = PreferencesLastDeviceStore(b.prefs())
        assertFalse("failed save must report failure", store.saveWithResult(SavedDevice("AA:BB:CC:DD:EE:FF", "iPhone")))
        assertFalse("failed save must not be durable", store.rememberedAddressDurable)
    }

    @Test fun mainViewModelSaveSitesConsumeReceiptBeforeClaimingConfigured() {
        // Source-level invariant: every device-memory save in MainViewModel must go through
        // saveWithResult and must not set Configured unconditionally right after a bare save().
        val src = java.io.File("src/main/java/com/shuangqiao/ancsdetector/MainViewModel.kt").readText()
        assertEquals("no bare lastDeviceStore.save( call sites may remain in MainViewModel",
            0, Regex("lastDeviceStore\\.save\\(").findAll(src).count())
        assertTrue("all three save sites must use saveWithResult",
            Regex("lastDeviceStore\\.saveWithResult\\(").findAll(src).count() >= 3)
        assertTrue("save failure must throw/branch instead of setting Configured",
            src.contains("DeviceMemorySaveFailedException"))
    }
}
