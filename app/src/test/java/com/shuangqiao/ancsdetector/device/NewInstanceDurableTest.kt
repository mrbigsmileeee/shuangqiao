package com.shuangqiao.ancsdetector.device

import org.junit.Assert.*
import org.junit.Test

/**
 * 004249: a NEW PreferencesLastDeviceStore instance over the SAME backend must not treat an
 * UNCONFIRMED device-memory value as durably saved just because the instance's own durable
 * field defaults to true. If a failed save (commit=false) left B in memory while disk still
 * holds A, a fresh store reading "B, durable=true" would let B pose as a reliable supersede and
 * retire A's cleanup duty -> A resurrects after process rebuild.
 *
 * EVIDENCE BOUNDARY: split fake backend is deterministic, not real SharedPreferences; commit
 * false is "no reliable receipt", never "disk definitely unchanged".
 */
class NewInstanceDurableTest {
    private val addrA = "AA:BB:CC:DD:EE:FF"
    private val addrB = "11:22:33:44:55:66"

    private class SharedBackend {
        var disk: String? = "AA:BB:CC:DD:EE:FF"
        var memory: String? = "AA:BB:CC:DD:EE:FF"
        var failWrite = false
        val identity = Any()
        fun prefs() = object : StringPreferences {
            override val storageIdentity: Any get() = identity
            override fun getString(key: String): String? = if (key == "last_device_address") memory else null
            override fun putString(key: String, value: String?) { if (key == "last_device_address") memory = value }
            override fun putStringBlocking(key: String, value: String?): Boolean {
                if (key == "last_device_address") {
                    memory = value // commit=false may already mutate memory
                    if (!failWrite) disk = value
                    return !failWrite
                }
                return true
            }
            override fun putStringsBlocking(entries: Map<String, String?>): Boolean {
                var ok = true
                entries.forEach { (k, v) ->
                    if (k == "last_device_address") {
                        memory = v
                        if (!failWrite) disk = v
                        ok = ok && !failWrite
                    }
                }
                return ok
            }
            override fun remove(vararg keys: String) { if ("last_device_address" in keys) { memory = null; disk = null } }
            override fun removeBlocking(vararg keys: String): Boolean {
                if ("last_device_address" in keys) { memory = null; return false }
                return true
            }
        }
        fun rebuildMemoryFromDisk() { memory = disk }
    }

    @Test fun freshInstanceMustNotClaimUnconfirmedMemoryValueIsDurable() {
        val backend = SharedBackend()
        val store1 = PreferencesLastDeviceStore(backend.prefs())
        // A failed save: memory becomes B, disk stays A, receipt=false.
        backend.failWrite = true
        store1.save(SavedDevice(addrB, "NewPhone"))
        assertEquals("memory holds B", addrB, store1.read()?.address)
        assertEquals("disk still holds A", "AA:BB:CC:DD:EE:FF", backend.disk)
        assertFalse("first instance knows the save is unconfirmed", store1.rememberedAddressDurable)

        // Process rebuild / new instance over the SAME backend.
        val store2 = PreferencesLastDeviceStore(backend.prefs())
        val addr = store2.read()?.address
        val durable = store2.rememberedAddressDurable
        assertTrue(
            "a fresh instance must NOT report durable=true for an unconfirmed in-memory value " +
                "that was never reliably written (memory=$addr, disk=${backend.disk}, durable=$durable). " +
                "Otherwise B poses as reliable and A's cleanup duty could be retired.",
            !(addr == addrB && durable),
        )
    }

    @Test fun freshInstanceAfterReliableSaveIsDurable() {
        val backend = SharedBackend()
        val store1 = PreferencesLastDeviceStore(backend.prefs())
        store1.save(SavedDevice(addrB, "NewPhone")) // success -> disk B
        backend.rebuildMemoryFromDisk()
        val store2 = PreferencesLastDeviceStore(backend.prefs())
        assertEquals(addrB, store2.read()?.address)
        assertTrue("reliable save must remain durable after rebuild", store2.rememberedAddressDurable)
    }
}
