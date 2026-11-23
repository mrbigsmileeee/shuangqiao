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
        /** 持久化「用户是否主动断开过」；为 true 时不自动连接（跨进程/重启也有效）。 */
        pausedByUser: Boolean = false,
    ): StartupAction {
        // 用户主动断开过：保持暂停，只有用户再次主动连接才恢复（与 Q1 决策一致）。
        if (pausedByUser) return StartupAction.NoOp
        if (connectionIntent.blocksAutomaticConnection() || connectionState.isConnectionInProgress()) {
            return StartupAction.NoOp
        }

        val remembered = savedDevice ?: return StartupAction.ShowSetup
        if (!hasBluetoothPermission) return StartupAction.RequestBluetoothPermission
        if (!isBluetoothEnabled) return StartupAction.RequestBluetoothEnable

        // LE 绑定在运行时被证明失效（传输层已确认加密/绑定无法建立）。此刻不应再误报
        // 「已配置/可直连」，直接引导用户去系统蓝牙重新配对，避免反复重试却连不上。
        if (connectionState == AncsConnectionState.PairingFailed) {
            return StartupAction.ShowNeedsRepair(remembered)
        }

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
        AncsConnectionState.PairingNeedsVerification,
        -> false
    }
}
