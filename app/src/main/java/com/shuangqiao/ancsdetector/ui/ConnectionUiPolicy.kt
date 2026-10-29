package com.shuangqiao.ancsdetector.ui

import com.shuangqiao.ancsdetector.bluetooth.AncsConnectionState
import com.shuangqiao.ancsdetector.startup.DeviceSetupState

enum class ConnectionAction {
    SetupIphone,
    RetryConnection,
    RePair,
}

data class ConnectionControls(
    val primaryAction: ConnectionAction?,
    val secondaryAction: ConnectionAction?,
    val disconnectVisible: Boolean,
)

object ConnectionUiPolicy {
    fun controls(
        setupState: DeviceSetupState,
        connectionState: AncsConnectionState,
    ): ConnectionControls = when (setupState) {
        DeviceSetupState.Unconfigured -> ConnectionControls(
            primaryAction = ConnectionAction.SetupIphone,
            secondaryAction = null,
            disconnectVisible = false,
        )

        is DeviceSetupState.NeedsRepair -> ConnectionControls(
            primaryAction = ConnectionAction.RePair,
            secondaryAction = null,
            disconnectVisible = false,
        )

        is DeviceSetupState.Configured -> controlsForConfiguredDevice(connectionState)
    }

    private fun controlsForConfiguredDevice(state: AncsConnectionState): ConnectionControls = when (state) {
        AncsConnectionState.ReconnectPaused,
        is AncsConnectionState.Failed,
        is AncsConnectionState.Disconnected,
        -> ConnectionControls(
            primaryAction = ConnectionAction.RetryConnection,
            secondaryAction = ConnectionAction.RePair,
            disconnectVisible = false,
        )

        AncsConnectionState.Connecting,
        AncsConnectionState.DiscoveringServices,
        AncsConnectionState.Subscribing,
        AncsConnectionState.Ready,
        AncsConnectionState.BluetoothOff,
        is AncsConnectionState.WaitingToRetry,
        -> ConnectionControls(
            primaryAction = null,
            secondaryAction = null,
            disconnectVisible = true,
        )

        AncsConnectionState.PermissionRequired -> ConnectionControls(
            primaryAction = ConnectionAction.RetryConnection,
            secondaryAction = null,
            disconnectVisible = false,
        )

        AncsConnectionState.Idle -> ConnectionControls(
            primaryAction = null,
            secondaryAction = null,
            disconnectVisible = false,
        )
    }
}
