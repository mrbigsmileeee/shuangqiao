package com.shuangqiao.ancsdetector.ui

import com.shuangqiao.ancsdetector.bluetooth.AncsConnectionState

data class ConnectionControls(
    val connectEnabled: Boolean,
    val disconnectEnabled: Boolean,
)

object ConnectionUiPolicy {
    fun controls(
        state: AncsConnectionState,
        hasSelectedDevice: Boolean,
    ): ConnectionControls = when (state) {
        AncsConnectionState.Idle,
        AncsConnectionState.PermissionRequired,
        AncsConnectionState.ReconnectPaused,
        is AncsConnectionState.Failed,
        is AncsConnectionState.Disconnected,
        -> ConnectionControls(
            connectEnabled = hasSelectedDevice,
            disconnectEnabled = false,
        )

        AncsConnectionState.Connecting,
        AncsConnectionState.DiscoveringServices,
        AncsConnectionState.Subscribing,
        AncsConnectionState.Ready,
        AncsConnectionState.BluetoothOff,
        is AncsConnectionState.WaitingToRetry,
        -> ConnectionControls(
            connectEnabled = false,
            disconnectEnabled = true,
        )
    }
}
