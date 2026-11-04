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
    fun `configured idle keeps a visible retry button driven by control bar`() {
        assertEquals(
            ConnectionControls(
                primaryAction = ConnectionAction.RetryConnection,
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
    fun `active connection keeps retry label and explicit disconnect`() {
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
                    primaryAction = ConnectionAction.RetryConnection,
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
    fun `pairing failure on a configured device offers re-pair, never silent retry`() {
        assertEquals(
            ConnectionControls(
                primaryAction = ConnectionAction.RePair,
                secondaryAction = null,
                disconnectVisible = false,
            ),
            ConnectionUiPolicy.controls(
                setupState = DeviceSetupState.Configured(device),
                connectionState = AncsConnectionState.PairingFailed,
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

    // ---- 连接控制栏（controlBar）----

    @Test
    fun `unconfigured control bar allows retry setup and device switch, no disconnect`() {
        assertEquals(
            ConnectionControlBar(retryEnabled = true, disconnectEnabled = false, deviceSelectorEnabled = true),
            ConnectionUiPolicy.controlBar(
                setupState = DeviceSetupState.Unconfigured,
                connectionState = AncsConnectionState.Idle,
            ),
        )
    }

    @Test
    fun `stale repair control bar allows repair and device switch, no disconnect`() {
        assertEquals(
            ConnectionControlBar(retryEnabled = true, disconnectEnabled = false, deviceSelectorEnabled = true),
            ConnectionUiPolicy.controlBar(
                setupState = DeviceSetupState.NeedsRepair(device),
                connectionState = AncsConnectionState.Idle,
            ),
        )
    }

    @Test
    fun `idle or disconnected control bar allows retry and device switch, no disconnect`() {
        listOf(
            AncsConnectionState.Idle,
            AncsConnectionState.Disconnected("by user"),
            AncsConnectionState.ReconnectPaused,
            AncsConnectionState.Failed("boom"),
        ).forEach { state ->
            assertEquals(
                "state=$state",
                ConnectionControlBar(retryEnabled = true, disconnectEnabled = false, deviceSelectorEnabled = true),
                ConnectionUiPolicy.controlBar(
                    setupState = DeviceSetupState.Configured(device),
                    connectionState = state,
                ),
            )
        }
    }

    @Test
    fun `connecting control bar disables retry and device switch, keeps disconnect`() {
        listOf(
            AncsConnectionState.Connecting,
            AncsConnectionState.DiscoveringServices,
            AncsConnectionState.Subscribing,
            AncsConnectionState.WaitingToRetry(attempt = 2, delayMillis = 2_000),
        ).forEach { state ->
            assertEquals(
                "state=$state",
                ConnectionControlBar(retryEnabled = false, disconnectEnabled = true, deviceSelectorEnabled = false),
                ConnectionUiPolicy.controlBar(
                    setupState = DeviceSetupState.Configured(device),
                    connectionState = state,
                ),
            )
        }
    }

    @Test
    fun `ready control bar disables retry and device switch, keeps disconnect`() {
        assertEquals(
            ConnectionControlBar(retryEnabled = false, disconnectEnabled = true, deviceSelectorEnabled = false),
            ConnectionUiPolicy.controlBar(
                setupState = DeviceSetupState.Configured(device),
                connectionState = AncsConnectionState.Ready,
            ),
        )
    }

    @Test
    fun `bluetooth off control bar disables every control`() {
        assertEquals(
            ConnectionControlBar(),
            ConnectionUiPolicy.controlBar(
                setupState = DeviceSetupState.Configured(device),
                connectionState = AncsConnectionState.BluetoothOff,
            ),
        )
    }

    @Test
    fun `pairing failure control bar allows retry and device switch, no disconnect`() {
        assertEquals(
            ConnectionControlBar(retryEnabled = true, disconnectEnabled = false, deviceSelectorEnabled = true),
            ConnectionUiPolicy.controlBar(
                setupState = DeviceSetupState.Configured(device),
                connectionState = AncsConnectionState.PairingFailed,
            ),
        )
    }

    @Test
    fun `permission required control bar keeps retry but cannot list devices`() {
        assertEquals(
            ConnectionControlBar(retryEnabled = true, disconnectEnabled = false, deviceSelectorEnabled = false),
            ConnectionUiPolicy.controlBar(
                setupState = DeviceSetupState.Configured(device),
                connectionState = AncsConnectionState.PermissionRequired,
            ),
        )
    }
}
