package com.shuangqiao.ancsdetector.startup

import com.shuangqiao.ancsdetector.bluetooth.AncsConnectionState
import com.shuangqiao.ancsdetector.bluetooth.ConnectionIntent
import com.shuangqiao.ancsdetector.device.SavedDevice

data class BondedDeviceSnapshot(
    val address: String,
    val label: String,
)

sealed interface DeviceSetupState {
    data object Unconfigured : DeviceSetupState
    data class Configured(val device: SavedDevice) : DeviceSetupState
    data class NeedsRepair(val staleDevice: SavedDevice) : DeviceSetupState
}

sealed interface StartupAction {
    data object ShowSetup : StartupAction
    data object RequestBluetoothPermission : StartupAction
    data object RequestBluetoothEnable : StartupAction
    data class RestoreAndConnect(val device: SavedDevice) : StartupAction
    data class ShowNeedsRepair(val stale: SavedDevice) : StartupAction
    data object NoOp : StartupAction
}

class StartupCoordinator {
    fun resolve(
        savedDevice: SavedDevice?,
        bondedDevices: List<BondedDeviceSnapshot>,
        hasBluetoothPermission: Boolean,
        isBluetoothEnabled: Boolean,
        connectionIntent: ConnectionIntent,
        connectionState: AncsConnectionState,
    ): StartupAction {
        if (connectionIntent.blocksAutomaticConnection() || connectionState.isConnectionInProgress()) {
            return StartupAction.NoOp
        }

        val remembered = savedDevice ?: return StartupAction.ShowSetup
        if (!hasBluetoothPermission) return StartupAction.RequestBluetoothPermission
        if (!isBluetoothEnabled) return StartupAction.RequestBluetoothEnable

        val bonded = bondedDevices.firstOrNull {
            it.address.equals(remembered.address, ignoreCase = true)
        } ?: return StartupAction.ShowNeedsRepair(remembered)

        return StartupAction.RestoreAndConnect(
            remembered.copy(
                label = bonded.label.trim().takeIf(String::isNotEmpty),
            ),
        )
    }

    private fun ConnectionIntent.blocksAutomaticConnection(): Boolean = when (this) {
        ConnectionIntent.Idle -> false
        is ConnectionIntent.Connecting,
        is ConnectionIntent.Active,
        ConnectionIntent.DisconnectedByUser,
        -> true
    }

    private fun AncsConnectionState.isConnectionInProgress(): Boolean = when (this) {
        AncsConnectionState.Connecting,
        AncsConnectionState.DiscoveringServices,
        AncsConnectionState.Subscribing,
        AncsConnectionState.Ready,
        is AncsConnectionState.WaitingToRetry,
        AncsConnectionState.ReconnectPaused,
        -> true

        AncsConnectionState.Idle,
        AncsConnectionState.BluetoothOff,
        AncsConnectionState.PermissionRequired,
        is AncsConnectionState.Failed,
        is AncsConnectionState.Disconnected,
        AncsConnectionState.PairingFailed,
        -> false
    }
}
