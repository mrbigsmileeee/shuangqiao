package com.shuangqiao.ancsdetector.device

import org.junit.Assert.*
import org.junit.Test

/**
 * 002335 part 2: device-memory save must be fail-closed and atomic.
 * - durable flag must never keep a stale `true` after a failed/exceptional save;
 * - address + label must be written in ONE batch (no half-batch across a crash);
 * - a rebuilt store re-reads from the backend correctly.
 *
 * EVIDENCE BOUNDARY: fakes are deterministic in-memory backends, not real SharedPreferences.
 * commit=false is treated only as "no reliable receipt", never as "disk definitely unchanged".
 */
class SaveDurableTest {
    private val addr = "AA:BB:CC:DD:EE:FF"

    /** Records batch atomicity and can fail/throw on the batch write. */
    private class BatchBackend {
        var failWrite = false
        var throwWrite = false
        var disk: MutableMap<String, String?> = mutableMapOf()
        var memory: MutableMap<String, String?> = mutableMapOf()
        var batchCalls = 0
        var lastBatch: Map<String, String?> = emptyMap()

        fun prefs() = object : StringPreferences {
            override val storageIdentity: Any get() = this@BatchBackend
            override fun getString(key: String): String? = memory[key]
            override fun putString(key: String, value: String?) { memory[key] = value }
            override fun remove(vararg keys: String) { keys.forEach { memory.remove(it); disk.remove(it) } }
            override fun putStringsBlocking(entries: Map<String, String?>): Boolean {
                batchCalls++
                lastBatch = entries
                if (throwWrite) throw RuntimeException("disk write exploded")
                if (failWrite) return false
                // Atomic: all keys updated together in both views.
                entries.forEach { (k, v) -> memory[k] = v; disk[k] = v }
                return true
            }
            override fun removeBlocking(vararg keys: String): Boolean {
                keys.forEach { memory.remove(it); disk.remove(it) }
                return true
            }
        }
    }

    @Test fun successfulSaveIsDurableAndAtomicBatch() {
        val b = BatchBackend()
        val store = PreferencesLastDeviceStore(b.prefs())
        store.save(SavedDevice(addr, "iPhone"))
        assertTrue("successful save must be durable", store.rememberedAddressDurable)
        assertEquals("address and label in ONE batch", 2, b.lastBatch.size)
        assertEquals(1, b.batchCalls)
        assertEquals(addr, store.read()?.address)
        assertEquals("iPhone", store.read()?.label)
    }

    @Test fun failedSaveIsNotDurable() {
        val b = BatchBackend()
        val store = PreferencesLastDeviceStore(b.prefs())
        b.failWrite = true
        store.save(SavedDevice(addr, "iPhone"))
        assertFalse("failed save must be reported not durable", store.rememberedAddressDurable)
    }

    @Test fun exceptionSaveIsNotDurableAndDoesNotThrow() {
        val b = BatchBackend()
        val store = PreferencesLastDeviceStore(b.prefs())
        b.throwWrite = true
        store.save(SavedDevice(addr, "iPhone")) // must not propagate
        assertFalse("exceptional save must be not durable", store.rememberedAddressDurable)
    }

    @Test fun failClosedDoesNotKeepStaleTrue() {
        val b = BatchBackend()
        val store = PreferencesLastDeviceStore(b.prefs())
        // First a successful save -> durable true.
        store.save(SavedDevice(addr, "iPhone"))
        assertTrue(store.rememberedAddressDurable)
        // Then a failed save must flip it to false, not keep the stale true.
        b.failWrite = true
        store.save(SavedDevice("11:22:33:44:55:66", "NewPhone"))
        assertFalse("stale true must be cleared on failure (fail-closed)", store.rememberedAddressDurable)
        // And another exception keeps it false.
        b.failWrite = false
        b.throwWrite = true
        store.save(SavedDevice(addr, "iPhone"))
        assertFalse(store.rememberedAddressDurable)
    }

    @Test fun rebuiltStoreReadsBackendCorrectly() {
        val b = BatchBackend()
        val store1 = PreferencesLastDeviceStore(b.prefs())
        store1.save(SavedDevice(addr, "iPhone"))
        // Process rebuild: fresh store over the same backend.
        val store2 = PreferencesLastDeviceStore(b.prefs())
        assertEquals("rebuilt store reads the saved address", addr, store2.read()?.address)
        assertEquals("rebuilt store reads the saved label", "iPhone", store2.read()?.label)
    }

    @Test fun defaultMonoBackendStillWorksBackwardCompatible() {
        // FailingStringPreferences does not override putStringsBlocking -> default path.
        val prefs = FailingStringPreferences()
        val store = PreferencesLastDeviceStore(prefs)
        store.save(SavedDevice(addr, "iPhone"))
        assertTrue("default backend optimistic durable", store.rememberedAddressDurable)
        assertEquals(addr, store.read()?.address)
    }
}
