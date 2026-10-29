package com.shuangqiao.ancsdetector.ui

import com.shuangqiao.ancsdetector.bluetooth.AncsConnectionState
import com.shuangqiao.ancsdetector.device.SavedDevice
import com.shuangqiao.ancsdetector.startup.DeviceSetupState
import org.junit.Assert.assertEquals
import org.junit.Test

class ConnectionUiPolicyTest {
    private val device = SavedDevice("AA:BB:CC:DD:EE:FF", "iPhone")

    @Test
    fun `unconfigured device shows one setup action`() {
        assertEquals(
            ConnectionControls(
                primaryAction = ConnectionAction.SetupIphone,
                secondaryAction = null,
                disconnectVisible = false,
            ),
            ConnectionUiPolicy.controls(
                setupState = DeviceSetupState.Unconfigured,
                connectionState = AncsConnectionState.Idle,
            ),
        )
    }

    @Test
    fun `configured idle relies on automatic startup instead of a connect button`() {
        assertEquals(
            ConnectionControls(
                primaryAction = null,
                secondaryAction = null,
                disconnectVisible = false,
            ),
            ConnectionUiPolicy.controls(
                setupState = DeviceSetupState.Configured(device),
                connectionState = AncsConnectionState.Idle,
            ),
        )
    }

    @Test
    fun `active connection hides setup actions and keeps explicit disconnect`() {
        val activeStates = listOf(
            AncsConnectionState.Connecting,
            AncsConnectionState.DiscoveringServices,
            AncsConnectionState.Subscribing,
            AncsConnectionState.Ready,
            AncsConnectionState.BluetoothOff,
            AncsConnectionState.WaitingToRetry(attempt = 2, delayMillis = 2_000),
        )

        activeStates.forEach { state ->
            assertEquals(
                "state=$state",
                ConnectionControls(
                    primaryAction = null,
                    secondaryAction = null,
                    disconnectVisible = true,
                ),
                ConnectionUiPolicy.controls(
                    setupState = DeviceSetupState.Configured(device),
                    connectionState = state,
                ),
            )
        }
    }

    @Test
    fun `configured permission problem offers a retry action`() {
        assertEquals(
            ConnectionControls(
                primaryAction = ConnectionAction.RetryConnection,
                secondaryAction = null,
                disconnectVisible = false,
            ),
            ConnectionUiPolicy.controls(
                setupState = DeviceSetupState.Configured(device),
                connectionState = AncsConnectionState.PermissionRequired,
            ),
        )
    }
    @Test
    fun `paused reconnect on a configured device offers retry only, never repair`() {
        assertEquals(
            ConnectionControls(
                primaryAction = ConnectionAction.RetryConnection,
                secondaryAction = null,
                disconnectVisible = false,
            ),
            ConnectionUiPolicy.controls(
                setupState = DeviceSetupState.Configured(device),
                connectionState = AncsConnectionState.ReconnectPaused,
            ),
        )
    }

    @Test
    fun `transient failure on a configured device offers retry only, never repair`() {
        assertEquals(
            ConnectionControls(
                primaryAction = ConnectionAction.RetryConnection,
                secondaryAction = null,
                disconnectVisible = false,
            ),
            ConnectionUiPolicy.controls(
                setupState = DeviceSetupState.Configured(device),
                connectionState = AncsConnectionState.Failed("boom"),
            ),
        )
    }

    @Test
    fun `user-initiated disconnect on a configured device offers retry only, never repair`() {
        assertEquals(
            ConnectionControls(
                primaryAction = ConnectionAction.RetryConnection,
                secondaryAction = null,
                disconnectVisible = false,
            ),
            ConnectionUiPolicy.controls(
                setupState = DeviceSetupState.Configured(device),
                connectionState = AncsConnectionState.Disconnected("by user"),
            ),
        )
    }

    @Test
    fun `stale bonded device offers only repair`() {
        assertEquals(
            ConnectionControls(
                primaryAction = ConnectionAction.RePair,
                secondaryAction = null,
                disconnectVisible = false,
            ),
            ConnectionUiPolicy.controls(
                setupState = DeviceSetupState.NeedsRepair(device),
                connectionState = AncsConnectionState.Idle,
            ),
        )
    }
}
