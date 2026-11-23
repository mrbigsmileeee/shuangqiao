package com.shuangqiao.ancsdetector.device

import com.shuangqiao.ancsdetector.bluetooth.*
import org.junit.Assert.*
import org.junit.Test

/**
 * Device-memory clearing must have a durable receipt. Synthetic storage only:
 * no BluetoothManager, GATT, device, or real removeBond.
 */
class ProductionUnpairMemoryPersistTest {
    private val address = "AA:BB:CC:DD:EE:FF"

    private class Store(var device: SavedDevice?, var failClear: Boolean, var clearMutatesMemory: Boolean) : LastDeviceStore {
        var clearCalls = 0
            private set
        override fun read() = device
        override fun save(value: SavedDevice) { device = value }
        override fun clear() { device = null; clearCalls++ }
        override fun clearBlocking(): Boolean {
            clearCalls++
            if (failClear) {
                // commit=false but memory may have changed (SharedPreferencesImpl semantics).
                if (clearMutatesMemory) device = null
                return false
            }
            device = null
            return true
        }
    }

    private fun port(store: LastDeviceStore, repository: ConnectionRepository) =
        ProductionUnpairPort(null, repository, store) { }

    @Test fun durableClearSuccessConfirmsForgotten() {
        val store = Store(SavedDevice(address, "iPhone"), false, false)
        val repository = ConnectionRepository(object : AncsTransport {
            override fun setEventListener(listener: (AncsTransportEvent) -> Unit) = Unit
            override fun connect(deviceAddress: String) = Result.success(Unit)
            override fun close() = Unit
        }, ReconnectBackoff(), RetryScheduler { _, _ -> RetryHandle { } })
        assertEquals(ForgetOutcome.FORGOTTEN, port(store, repository).forgetDevice(address, 7, 0))
        assertNull(store.device)
    }

    @Test fun failedClearNeverConfirmsForgottenEvenIfMemoryMutated() {
        // commit=false but memory already cleared: must NOT be reported as FORGOTTEN.
        val store = Store(SavedDevice(address, "iPhone"), true, true)
        val repository = ConnectionRepository(object : AncsTransport {
            override fun setEventListener(listener: (AncsTransportEvent) -> Unit) = Unit
            override fun connect(deviceAddress: String) = Result.success(Unit)
            override fun close() = Unit
        }, ReconnectBackoff(), RetryScheduler { _, _ -> RetryHandle { } })
        val outcome = port(store, repository).forgetDevice(address, 7, 0)
        assertEquals("write failure must not confirm forget", ForgetOutcome.FAILED, outcome)
    }

    @Test fun failedClearKeepsMemoryWhenCommitDoesNotMutate() {
        val store = Store(SavedDevice(address, "iPhone"), true, false)
        val repository = ConnectionRepository(object : AncsTransport {
            override fun setEventListener(listener: (AncsTransportEvent) -> Unit) = Unit
            override fun connect(deviceAddress: String) = Result.success(Unit)
            override fun close() = Unit
        }, ReconnectBackoff(), RetryScheduler { _, _ -> RetryHandle { } })
        assertEquals(ForgetOutcome.FAILED, port(store, repository).forgetDevice(address, 7, 0))
        assertEquals("device memory must survive a failed, non-mutating clear", address, store.device?.address)
    }

    @Test fun retryAfterFailedClearCanSucceed() {
        // First clear fails, second succeeds: the retained responsibility can be replayed.
        val store = Store(SavedDevice(address, "iPhone"), true, false)
        val repository = ConnectionRepository(object : AncsTransport {
            override fun setEventListener(listener: (AncsTransportEvent) -> Unit) = Unit
            override fun connect(deviceAddress: String) = Result.success(Unit)
            override fun close() = Unit
        }, ReconnectBackoff(), RetryScheduler { _, _ -> RetryHandle { } })
        val p = port(store, repository)
        assertEquals(ForgetOutcome.FAILED, p.forgetDevice(address, 7, 0))
        store.failClear = false
        assertEquals("retained responsibility must allow a later successful clear", ForgetOutcome.FORGOTTEN, p.forgetDevice(address, 7, 0))
        assertEquals(2, store.clearCalls)
    }

    @Test fun preferencesStoreUsesBlockingCommitReceipt() {
        val prefs = FailingStringPreferences()
        prefs.seed("last_device_address", address)
        prefs.seed("last_device_label", "iPhone")
        val store = PreferencesLastDeviceStore(prefs)
        prefs.failRemoveBlocking = true
        assertFalse("durable clear must surface commit=false", store.clearBlocking())
        assertEquals("without memory mutation the value survives", address, store.read()?.address)
        prefs.failRemoveBlocking = false
        assertTrue(store.clearBlocking())
        assertNull(store.read())
    }
}
