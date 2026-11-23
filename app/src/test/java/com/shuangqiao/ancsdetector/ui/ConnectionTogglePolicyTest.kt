package com.shuangqiao.ancsdetector.ui
import com.shuangqiao.ancsdetector.bluetooth.AncsConnectionState as State
import com.shuangqiao.ancsdetector.device.SavedDevice
import com.shuangqiao.ancsdetector.startup.DeviceSetupState
import org.junit.Assert.*
import org.junit.Test
class ConnectionTogglePolicyTest {
    private val configured = DeviceSetupState.Configured(SavedDevice("test-device-a", "iPhone"))
    @Test fun `ready offers one disconnect button and allows selecting another phone`() {
        val c=ConnectionTogglePolicy.controls(configured,State.Ready)
        assertEquals(ConnectionToggleAction.Disconnect,c.action)
        assertTrue(c.enabled); assertTrue(c.deviceSelectorEnabled)
    }
    @Test fun `connecting states remain cancellable and do not lock switching`() {
        for(s in listOf(State.Connecting,State.DiscoveringServices,State.Subscribing)) {
            val c=ConnectionTogglePolicy.controls(configured,s)
            assertEquals(ConnectionToggleAction.Disconnect,c.action)
            assertTrue(c.enabled); assertTrue(c.deviceSelectorEnabled)
        }
    }
    @Test fun `unconnected and paused states offer connect not a second disconnect`() {
        for(s in listOf(State.Idle,State.Disconnected("user"),State.Failed("failed"),State.ReconnectPaused,State.WaitingToRetry(1,1000))) {
            val c=ConnectionTogglePolicy.controls(configured,s)
            assertEquals(ConnectionToggleAction.Connect,c.action)
            assertTrue(c.enabled); assertTrue(c.deviceSelectorEnabled)
        }
    }
    @Test fun `bluetooth off and permission missing connect leads to recovery but picker is disabled`() {
        for(s in listOf(State.BluetoothOff,State.PermissionRequired)) {
            val c=ConnectionTogglePolicy.controls(configured,s)
            assertEquals(ConnectionToggleAction.Connect,c.action)
            assertTrue(c.enabled); assertFalse(c.deviceSelectorEnabled)
        }
    }
    @Test fun `not configured and stale setup never claim a live connection`() {
        for(setup in listOf(DeviceSetupState.Unconfigured,DeviceSetupState.NeedsRepair(configured.device))) {
            assertEquals(ConnectionToggleAction.Connect,ConnectionTogglePolicy.controls(setup,State.Ready).action)
        }
    }
    @Test fun `same device active selection is no op but another device always switches`() {
        for(s in listOf(State.Ready,State.Connecting,State.DiscoveringServices,State.Subscribing)) {
            assertFalse(DeviceSelectionPolicy.shouldConnect("test-a","TEST-A",s))
            assertTrue(DeviceSelectionPolicy.shouldConnect("test-a","test-b",s))
        }
    }
    @Test fun `same device reconnects when disconnected failed paused or waiting`() {
        for(s in listOf(State.Idle,State.Disconnected("user"),State.Failed("failed"),State.ReconnectPaused,State.WaitingToRetry(1,1000))) {
            assertTrue(DeviceSelectionPolicy.shouldConnect("test-a","test-a",s))
        }
        assertTrue(DeviceSelectionPolicy.shouldConnect(null,"test-b",State.Idle))
    }
}
