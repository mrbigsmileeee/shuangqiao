package com.shuangqiao.ancsdetector.device

import com.shuangqiao.ancsdetector.bluetooth.*
import org.junit.Assert.*
import org.junit.Test

/**
 * Device-memory clearing across a simulated process rebuild, using an independent
 * memory/disk backend. Models the documented SharedPreferences fact that commit() may
 * return false while the in-memory view already changed; therefore a failure is treated
 * as "unconfirmed" (never reported as forgotten), never as proof that disk is unchanged.
 * Real disk faults are NOT covered by this fake and remain explicitly unverified.
 */
class LastDeviceDurabilityTest {
    private val addr = "AA:BB:CC:DD:EE:FF"

    private class SplitDeviceBackend {
        var diskAddress: String? = "AA:BB:CC:DD:EE:FF"
        var diskLabel: String? = "iPhone"
        var memoryAddress: String? = "AA:BB:CC:DD:EE:FF"
        var memoryLabel: String? = "iPhone"
        var removeCalls = 0
        /** When true, removeBlocking drops only memory and reports failure (leak), disk untouched. */
        var failLeakMemory = false

        fun backend(): StringPreferences = object : StringPreferences {
            override val storageIdentity: Any get() = this@SplitDeviceBackend
            override fun getString(key: String): String? =
                if (key == "last_device_address") memoryAddress else memoryLabel
            override fun putString(key: String, value: String?) {
                if (key == "last_device_address") memoryAddress = value else memoryLabel = value
            }
            override fun remove(vararg keys: String) {
                keys.forEach {
                    if (it == "last_device_address") { memoryAddress = null; diskAddress = null }
                    else { memoryLabel = null; diskLabel = null }
                }
            }
            override fun removeBlocking(vararg keys: String): Boolean {
                removeCalls++
                if (failLeakMemory) {
                    // commit=false: in-memory view already cleared, disk may still hold old value.
                    keys.forEach {
                        if (it == "last_device_address") memoryAddress = null else memoryLabel = null
                    }
                    return false
                }
                remove(*keys)
                return true
            }
        }

        /** Simulated process rebuild: discard memory, restore from disk. */
        fun rebuild(): SplitDeviceBackend = apply {
            memoryAddress = diskAddress
            memoryLabel = diskLabel
        }
    }

    private fun portFor(backend: StringPreferences): Pair<ProductionUnpairPort, ConnectionRepository> {
        val repo = ConnectionRepository(object : AncsTransport {
            override fun setEventListener(listener: (AncsTransportEvent) -> Unit) = Unit
            override fun connect(deviceAddress: String) = Result.success(Unit)
            override fun close() = Unit
        }, ReconnectBackoff(), RetryScheduler { _, _ -> RetryHandle { } })
        val store = PreferencesLastDeviceStore(backend)
        return ProductionUnpairPort(null, repo, store) { } to repo
    }

    @Test fun commitFailureIsUnconfirmedAndRebuildMayStillSeeDevice() {
        val b = SplitDeviceBackend()
        val store = PreferencesLastDeviceStore(b.backend())
        b.failLeakMemory = true
        // After this call the in-memory view is cleared but the commit returned false.
        assertFalse("unconfirmed clear must report failure", store.clearBlocking())
        assertNull("memory view is cleared (leak)", store.read())
        // FACADE-ONLY scenario: this fake models "commit=false left disk unchanged".
        // Android documents that commit may return false even when the write partly succeeded,
        // so the product must NOT rely on either disk outcome. We only assert that after a
        // rebuild the store re-reads whatever the (fake) disk holds; the product's correctness
        // rests on the unconfirmed result above, not on this specific disk state.
        b.rebuild()
        assertEquals("rebuild re-reads the fake disk view (facade behavior, not an Android guarantee)",
            addr, store.read()?.address)
    }

    @Test fun forgetDeviceDoesNotConfirmOnUnconfirmedClear() {
        val b = SplitDeviceBackend()
        val (port, _) = portFor(b.backend())
        b.failLeakMemory = true
        assertEquals("forget must not be confirmed when the clear is unconfirmed",
            ForgetOutcome.FAILED, port.forgetDevice(addr, 7, 0))
    }

    @Test fun responsibilityRetainedAcrossRebuildThenSafelyCleared() {
        val b = SplitDeviceBackend()
        val (port1, _) = portFor(b.backend())
        b.failLeakMemory = true
        assertEquals(ForgetOutcome.FAILED, port1.forgetDevice(addr, 7, 0))

        // Simulated process rebuild: a fresh port/store sees the device from disk again.
        b.rebuild()
        b.failLeakMemory = false
        val (port2, _) = portFor(b.backend())
        assertEquals("retained responsibility must allow a later successful clear",
            ForgetOutcome.FORGOTTEN, port2.forgetDevice(addr, 7, 0))
        // Both the memory and disk views are now clear.
        assertNull("memory cleared after successful retry", b.memoryAddress)
        assertNull("disk cleared after successful retry", b.diskAddress)
    }

    @Test fun noExtraClearAttemptsAfterUnconfirmedFailure() {
        val b = SplitDeviceBackend()
        val (port, _) = portFor(b.backend())
        b.failLeakMemory = true
        port.forgetDevice(addr, 7, 0)
        assertEquals("exactly one clear attempt per forget call", 1, b.removeCalls)
    }
}
