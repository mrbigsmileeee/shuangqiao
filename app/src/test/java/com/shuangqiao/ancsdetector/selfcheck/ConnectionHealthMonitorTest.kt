package com.shuangqiao.ancsdetector.selfcheck

import com.shuangqiao.ancsdetector.bluetooth.AncsConnectionState
import com.shuangqiao.ancsdetector.bluetooth.AncsLogEntry
import com.shuangqiao.ancsdetector.bluetooth.DisconnectReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ConnectionHealthMonitorTest {

    private val now = 5_000_000L

    @Test
    fun `recordReady updates last ready time and clears gatt error`() {
        val monitor = ConnectionHealthMonitor().apply {
            recordGattError(GattFailureKind.PeerUser, now - 1_000L)
            recordReady(now)
        }
        assertEquals(now, monitor.snapshot().lastReadyTime)
        assertNull(monitor.snapshot().lastGattError)
    }

    @Test
    fun `recordAncsEvent updates last ancs event time`() {
        val monitor = ConnectionHealthMonitor().apply { recordAncsEvent(now) }
        assertEquals(now, monitor.snapshot().lastAncsEventTime)
    }

    @Test
    fun `recordGattError records kind and time`() {
        val monitor = ConnectionHealthMonitor().apply {
            recordGattError(GattFailureKind.Timeout, now)
        }
        assertEquals(GattFailureKind.Timeout, monitor.snapshot().lastGattError)
        assertEquals(now, monitor.snapshot().lastGattErrorTime)
    }

    @Test
    fun `recordDisconnect records reason`() {
        val monitor = ConnectionHealthMonitor().apply {
            recordDisconnect(DisconnectReason.BluetoothOff, now)
        }
        assertEquals(DisconnectReason.BluetoothOff, monitor.snapshot().lastDisconnectReason)
    }

    @Test
    fun `reset clears all signals`() {
        val monitor = ConnectionHealthMonitor().apply {
            recordReady(now)
            recordAncsEvent(now)
            recordGattError(GattFailureKind.PeerUser, now)
            recordDisconnect(DisconnectReason.RemoteClosed, now)
            reset()
        }
        val snapshot = monitor.snapshot()
        assertNull(snapshot.lastReadyTime)
        assertNull(snapshot.lastAncsEventTime)
        assertNull(snapshot.lastGattError)
        assertNull(snapshot.lastGattErrorTime)
        assertNull(snapshot.lastDisconnectReason)
    }

    @Test
    fun `on ready state records ready signal`() {
        val monitor = ConnectionHealthMonitor()
        monitor.onConnectionState(AncsConnectionState.Ready, now)
        assertEquals(now, monitor.snapshot().lastReadyTime)
    }

    @Test
    fun `on bluetooth off state records bluetooth off and local error`() {
        val monitor = ConnectionHealthMonitor()
        monitor.onConnectionState(AncsConnectionState.BluetoothOff, now)
        assertEquals(DisconnectReason.BluetoothOff, monitor.snapshot().lastDisconnectReason)
        assertEquals(GattFailureKind.Local, monitor.snapshot().lastGattError)
    }

    @Test
    fun `classifies peer user status from log message`() {
        assertEquals(
            GattFailureKind.PeerUser,
            ConnectionHealthMonitor.classifyGattStatus("GATT connection status 19"),
        )
    }

    @Test
    fun `classifies timeout status from log message`() {
        assertEquals(
            GattFailureKind.Timeout,
            ConnectionHealthMonitor.classifyGattStatus("GATT connection status 133"),
        )
    }

    @Test
    fun `classifies non status log as no error`() {
        assertNull(ConnectionHealthMonitor.classifyGattStatus("services discovered"))
    }

    @Test
    fun `onTransitLogs records gatt error from latest status log`() {
        val monitor = ConnectionHealthMonitor()
        monitor.onTransitLogs(listOf(AncsLogEntry(now, "GATT connection status 19")))
        assertEquals(GattFailureKind.PeerUser, monitor.snapshot().lastGattError)
        assertEquals(now, monitor.snapshot().lastGattErrorTime)
    }
}