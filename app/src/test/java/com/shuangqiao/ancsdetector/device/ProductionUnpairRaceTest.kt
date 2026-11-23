package com.shuangqiao.ancsdetector.device

import com.shuangqiao.ancsdetector.bluetooth.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

/** Synthetic storage only: no BluetoothManager, GATT, device, or real removeBond. */
class ProductionUnpairRaceTest {
    @Test(timeout = 5000) fun oldCleanupMustNotEraseNewSelectionAfterItsWishCheck() {
        val old = SavedDevice("AA:BB:CC:DD:EE:FF", "old")
        val next = SavedDevice("11:22:33:44:55:66", "new")
        val clearEntered = CountDownLatch(1)
        val releaseClear = CountDownLatch(1)
        val store = object : LastDeviceStore {
            @Volatile var current: SavedDevice? = old
            override fun read() = current
            override fun save(device: SavedDevice) { current = device }
            override fun clear() {
                clearEntered.countDown()
                check(releaseClear.await(2, TimeUnit.SECONDS))
                current = null
            }
        }
        val transport = object : AncsTransport {
            override fun setEventListener(listener: (AncsTransportEvent) -> Unit) = Unit
            override fun connect(deviceAddress: String) = Result.success(Unit)
            override fun close() = Unit
        }
        val repository = ConnectionRepository(transport, ReconnectBackoff(), RetryScheduler { _, _ -> RetryHandle { } })
        val port = ProductionUnpairPort(null, repository, store) { }
        val executor = Executors.newFixedThreadPool(2)
        try {
            val cleanup = executor.submit<ForgetOutcome> { port.forgetDevice(old.address, 7, 0) }
            assertTrue("cleanup must reach clear after wish check", clearEntered.await(2, TimeUnit.SECONDS))
            val writerStarted = CountDownLatch(1)
            val writerFinished = CountDownLatch(1)
            val writer = executor.submit {
                writerStarted.countDown()
                synchronized(repository) {
                    store.save(next)
                    repository.prepareConnection(next.address)
                }
                writerFinished.countDown()
            }
            assertTrue(writerStarted.await(2, TimeUnit.SECONDS))
            // Old implementation lets writer finish here; a shared lock delays it until cleanup completes.
            writerFinished.await(500, TimeUnit.MILLISECONDS)
            releaseClear.countDown()
            cleanup.get(2, TimeUnit.SECONDS)
            writer.get(2, TimeUnit.SECONDS)
            assertEquals("old cleanup must not erase a newly saved device", next, store.current)
            assertEquals("new connection intent must survive old cleanup", next.address, repository.activeConnectionAddress())
        } finally {
            releaseClear.countDown()
            executor.shutdownNow()
        }
    }
    @Test fun oldCleanupCannotClearDifferentActiveTargetEvenWithEqualWishVersion() {
        val old = SavedDevice("AA:BB:CC:DD:EE:FF", "old")
        val next = SavedDevice("11:22:33:44:55:66", "new")
        val store = object : LastDeviceStore {
            var current: SavedDevice? = old
            override fun read() = current
            override fun save(device: SavedDevice) { current = device }
            override fun clear() { current = null }
        }
        val transport = object : AncsTransport {
            override fun setEventListener(listener: (AncsTransportEvent) -> Unit) = Unit
            override fun connect(deviceAddress: String) = Result.success(Unit)
            override fun close() = Unit
        }
        val repository = ConnectionRepository(transport, ReconnectBackoff(), RetryScheduler { _, _ -> RetryHandle { } })
        repository.prepareConnection(next.address)
        var stopped = 0
        val port = ProductionUnpairPort(null, repository, store) { stopped++ }
        val outcome = port.forgetDevice(old.address, 7, repository.currentWishVersion())
        assertEquals(ForgetOutcome.SKIPPED_TARGET_CHANGED, outcome)
        assertEquals(old, store.current)
        assertEquals(next.address, repository.activeConnectionAddress())
        assertEquals(0, stopped)
    }
}
