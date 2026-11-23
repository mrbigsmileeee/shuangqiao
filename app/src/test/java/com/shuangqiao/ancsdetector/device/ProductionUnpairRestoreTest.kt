package com.shuangqiao.ancsdetector.device

import com.shuangqiao.ancsdetector.bluetooth.*
import org.junit.Assert.*
import org.junit.Test

/** Fake transport/storage only: never calls the Android unpair operation. */
class ProductionUnpairRestoreTest {
    @Test fun preparedConnectionIsNotAlreadyConnectedAndMustActuallyBeHandedOff() {
        val address = "AA:BB:CC:DD:EE:FF"
        var connects = 0
        val fake = object : AncsTransport {
            override fun setEventListener(listener: (AncsTransportEvent) -> Unit) = Unit
            override fun connect(deviceAddress: String): Result<Unit> { connects++; return Result.success(Unit) }
            override fun close() = Unit
        }
        val repository = ConnectionRepository(fake, ReconnectBackoff(), RetryScheduler { _, _ -> RetryHandle { } })
        repository.prepareConnection(address)
        val store = object : LastDeviceStore {
            override fun read(): SavedDevice? = null
            override fun save(device: SavedDevice) = Unit
            override fun clear() = Unit
        }
        val port = ProductionUnpairPort(null, repository, store) { }
        val result = port.restoreConnection(address, 1, repository.currentWishVersion())
        // Unconditional: a prepared-but-not-established session must be genuinely handed off,
        // and the handoff must actually start exactly one connection attempt. A degenerate
        // implementation that always returns FAILED/ALREADY_CONNECTED must turn this red.
        assertEquals("prepared intent must be taken over, never misreported as already connected",
            RestoreOutcome.TAKEN_OVER, result)
        assertEquals("handoff must actually start exactly one connection attempt", 1, connects)
    }
    private class Fixture {
        val address = "AA:BB:CC:DD:EE:FF"
        var connects = 0
        var listener: (AncsTransportEvent) -> Unit = {}
        val transport = object : AncsTransport {
            override fun setEventListener(listener: (AncsTransportEvent) -> Unit) { this@Fixture.listener = listener }
            override fun connect(deviceAddress: String): Result<Unit> { connects++; return Result.success(Unit) }
            override fun close() = Unit
        }
        val repository = ConnectionRepository(transport, ReconnectBackoff(), RetryScheduler { _, _ -> RetryHandle { } })
        val store = object : LastDeviceStore {
            override fun read(): SavedDevice? = null
            override fun save(device: SavedDevice) = Unit
            override fun clear() = Unit
        }
        val port = ProductionUnpairPort(null, repository, store) { }
    }

    @Test fun readySessionIsNotResetOrConnectedAgain() {
        val f = Fixture()
        f.repository.prepareConnection(f.address)
        f.repository.beginConnection()
        f.listener(AncsTransportEvent.StateChanged(AncsConnectionState.Ready))
        assertEquals(AncsConnectionState.Ready, f.repository.state.value)
        val wish = f.repository.currentWishVersion()
        assertEquals(RestoreOutcome.ALREADY_CONNECTED, f.port.restoreConnection(f.address, 1, wish))
        assertEquals(1, f.connects)
        assertEquals(wish, f.repository.currentWishVersion())
        assertEquals(AncsConnectionState.Ready, f.repository.state.value)
    }

    @Test fun alreadyInFlightDoesNotStartASecondConnection() {
        val f = Fixture()
        f.repository.prepareConnection(f.address)
        f.repository.beginConnection()
        assertEquals(RestoreOutcome.TAKEN_OVER,
            f.port.restoreConnection(f.address, 1, f.repository.currentWishVersion()))
        assertEquals(1, f.connects)
    }

    @Test fun userPauseNeverStartsAnAutomaticConnection() {
        val f = Fixture()
        f.repository.prepareConnection(f.address)
        f.repository.disconnectByUser()
        assertEquals(RestoreOutcome.FAILED,
            f.port.restoreConnection(f.address, 1, f.repository.currentWishVersion()))
        assertEquals(0, f.connects)
    }

    @Test fun changedWishCannotBeTakenOverByAnOldDebt() {
        val f = Fixture()
        f.repository.prepareConnection(f.address)
        val oldWish = f.repository.currentWishVersion()
        f.repository.prepareConnection(f.address)
        assertEquals(RestoreOutcome.SKIPPED_NEWER_WISH, f.port.restoreConnection(f.address, 1, oldWish))
        assertEquals(0, f.connects)
    }
    @Test fun staleReadyDuringUnpairWindowIsNeverClaimedAsHealthy() {
        val f = Fixture()
        f.repository.prepareConnection(f.address)
        f.repository.beginConnection()
        f.listener(AncsTransportEvent.StateChanged(AncsConnectionState.Ready))
        assertTrue(f.repository.beginBondRemoval(f.address))
        f.listener(AncsTransportEvent.StateChanged(AncsConnectionState.Disconnected("test")))
        assertEquals("window can leave Ready as a stale UI snapshot", AncsConnectionState.Ready, f.repository.state.value)
        val result = f.port.restoreConnection(f.address, 1, f.repository.currentWishVersion())
        assertNotEquals("stale Ready must not consume the reconnect debt", RestoreOutcome.ALREADY_CONNECTED, result)
        assertNotEquals("unresolved removal must not claim a new handoff", RestoreOutcome.TAKEN_OVER, result)
        assertEquals(1, f.connects)
    }
    @Test fun reentrantNewRemovalDuringConnectCannotBeAcknowledgedAsHealthy() {
        val address = "AA:BB:CC:DD:EE:FF"
        lateinit var repository: ConnectionRepository
        var listener: (AncsTransportEvent) -> Unit = {}
        val transport = object : AncsTransport {
            override fun setEventListener(callback: (AncsTransportEvent) -> Unit) { listener = callback }
            override fun connect(deviceAddress: String): Result<Unit> {
                listener(AncsTransportEvent.StateChanged(AncsConnectionState.Ready))
                check(repository.beginBondRemoval(address))
                return Result.success(Unit)
            }
            override fun close() = Unit
        }
        repository = ConnectionRepository(transport, ReconnectBackoff(), RetryScheduler { _, _ -> RetryHandle { } })
        repository.prepareConnection(address)
        val store = object : LastDeviceStore {
            override fun read(): SavedDevice? = null
            override fun save(device: SavedDevice) = Unit
            override fun clear() = Unit
        }
        val port = ProductionUnpairPort(null, repository, store) { }
        val result = port.restoreConnection(address, 1, repository.currentWishVersion())
        assertEquals("new removal responsibility prevents debt acknowledgment", RestoreOutcome.FAILED, result)
    }
    @Test fun pairingVerificationResponsibilityPreventsReconnectTakeover() {
        val f = Fixture()
        f.repository.prepareConnection(f.address)
        assertTrue(f.repository.onPairingRecordLost(f.address))
        assertEquals(AncsConnectionState.PairingNeedsVerification, f.repository.state.value)
        val result = f.port.restoreConnection(f.address, 1, f.repository.currentWishVersion())
        assertEquals(RestoreOutcome.FAILED, result)
        assertEquals(0, f.connects)
        assertEquals(AncsConnectionState.PairingNeedsVerification, f.repository.state.value)
    }

    @Test fun transportRefusalCannotBeAcknowledgedAsReconnectTakeover() {
        val address = "AA:BB:CC:DD:EE:FF"
        var connects = 0
        val failing = object : AncsTransport {
            override fun setEventListener(listener: (AncsTransportEvent) -> Unit) = Unit
            override fun connect(deviceAddress: String): Result<Unit> {
                connects++
                return Result.failure(IllegalStateException("synthetic transport failure"))
            }
            override fun close() = Unit
        }
        val repository = ConnectionRepository(failing, ReconnectBackoff(), RetryScheduler { _, _ -> RetryHandle { } })
        repository.prepareConnection(address)
        val store = object : LastDeviceStore {
            override fun read(): SavedDevice? = null
            override fun save(device: SavedDevice) = Unit
            override fun clear() = Unit
        }
        val port = ProductionUnpairPort(null, repository, store) { }
        val result = port.restoreConnection(address, 1, repository.currentWishVersion())
        assertEquals(RestoreOutcome.FAILED, result)
        assertEquals(1, connects)
    }
}
