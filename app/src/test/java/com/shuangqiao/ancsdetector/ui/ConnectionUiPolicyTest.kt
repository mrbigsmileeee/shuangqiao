package com.shuangqiao.ancsdetector.ui

import com.shuangqiao.ancsdetector.bluetooth.AncsConnectionState
import org.junit.Assert.assertEquals
import org.junit.Test

class ConnectionUiPolicyTest {
    @Test
    fun `connect is enabled only for a selected device in a startable state`() {
        assertEquals(
            ConnectionControls(connectEnabled = true, disconnectEnabled = false),
            ConnectionUiPolicy.controls(AncsConnectionState.Idle, hasSelectedDevice = true),
        )
        assertEquals(
            ConnectionControls(connectEnabled = false, disconnectEnabled = false),
            ConnectionUiPolicy.controls(AncsConnectionState.Idle, hasSelectedDevice = false),
        )
        assertEquals(
            ConnectionControls(connectEnabled = true, disconnectEnabled = false),
            ConnectionUiPolicy.controls(
                AncsConnectionState.PermissionRequired,
                hasSelectedDevice = true,
            ),
        )
        assertEquals(
            ConnectionControls(connectEnabled = true, disconnectEnabled = false),
            ConnectionUiPolicy.controls(
                AncsConnectionState.Failed("service start failed"),
                hasSelectedDevice = true,
            ),
        )
    }

    @Test
    fun `paused reconnect exposes a simple retry action`() {
        assertEquals(
            ConnectionControls(connectEnabled = true, disconnectEnabled = false),
            ConnectionUiPolicy.controls(
                AncsConnectionState.ReconnectPaused,
                hasSelectedDevice = true,
            ),
        )
    }

    @Test
    fun `active connection states disable connect and allow explicit disconnect`() {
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
                ConnectionControls(connectEnabled = false, disconnectEnabled = true),
                ConnectionUiPolicy.controls(state, hasSelectedDevice = true),
            )
        }
    }

    @Test
    fun `terminal user disconnect can start a new selected connection`() {
        assertEquals(
            ConnectionControls(connectEnabled = true, disconnectEnabled = false),
            ConnectionUiPolicy.controls(
                AncsConnectionState.Disconnected("requested by user"),
                hasSelectedDevice = true,
            ),
        )
    }
}
