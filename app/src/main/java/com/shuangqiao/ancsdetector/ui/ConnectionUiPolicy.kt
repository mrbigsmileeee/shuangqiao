package com.shuangqiao.ancsdetector.ui

import com.shuangqiao.ancsdetector.bluetooth.AncsConnectionState
import com.shuangqiao.ancsdetector.startup.DeviceSetupState

enum class ConnectionAction {
    SetupIphone,
    RetryConnection,
    RePair,

    /**
     * 「配对状态需要核对」态的专用动作：只打开系统蓝牙设置让用户核对/重新配对，
     * **不清除 App 记住的设备**——BOND_BONDED 后要凭记住的地址做身份匹配自动接回
     * （与 [RePair] 的 clearRememberedDeviceForRepair 行为刻意区分，Codex 设计②）。
     */
    CheckPairing,
}

data class ConnectionControls(
    val primaryAction: ConnectionAction?,
    val secondaryAction: ConnectionAction?,
    val disconnectVisible: Boolean,
)

/**
 * 连接控制栏三个控件的可用状态（纯 UI 投影，不触发任何连接/配对动作）。
 * - retryEnabled：「重新尝试」主按钮（未配置时为「设置 iPhone」，需重配时为「重新配对」）
 * - disconnectEnabled：「断开连接」按钮
 * - deviceSelectorEnabled：手机配对选择下拉
 */
data class ConnectionControlBar(
    val retryEnabled: Boolean = false,
    val disconnectEnabled: Boolean = false,
    val deviceSelectorEnabled: Boolean = false,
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
        // A configured (remembered) device is still paired in the system list, so a transient
        // disconnect / failure / reconnect-pause must ONLY offer "retry". Showing "re-pair" here
        // would let the user accidentally wipe the remembered device (see MainActivity re-pair path).
        // "Re-pair" is reserved for DeviceSetupState.NeedsRepair (system pairing lost).
        // The main button label is always "retry" for a configured device; its enabled state is
        // driven separately by ConnectionUiPolicy.controlBar() (control bar keeps the button
        // visible but disabled while connecting / ready).
        AncsConnectionState.ReconnectPaused,
        is AncsConnectionState.Failed,
        is AncsConnectionState.Disconnected,
        AncsConnectionState.Idle,
        AncsConnectionState.Connecting,
        AncsConnectionState.DiscoveringServices,
        AncsConnectionState.Subscribing,
        AncsConnectionState.Ready,
        AncsConnectionState.BluetoothOff,
        is AncsConnectionState.WaitingToRetry,
        AncsConnectionState.PermissionRequired,
        -> ConnectionControls(
            primaryAction = ConnectionAction.RetryConnection,
            secondaryAction = null,
            disconnectVisible = state is AncsConnectionState.Connecting ||
                state is AncsConnectionState.DiscoveringServices ||
                state is AncsConnectionState.Subscribing ||
                state == AncsConnectionState.Ready ||
                state == AncsConnectionState.BluetoothOff ||
                state is AncsConnectionState.WaitingToRetry,
        )

        AncsConnectionState.PairingFailed -> ConnectionControls(
            primaryAction = ConnectionAction.RePair,
            secondaryAction = null,
            disconnectVisible = false,
        )

        // Codex 设计②：配对记录消失（BOND_NONE 已定性）时主按钮走「检查配对」，
        // 不清除记忆——恢复配对后由服务凭地址自动接回。
        AncsConnectionState.PairingNeedsVerification -> ConnectionControls(
            primaryAction = ConnectionAction.CheckPairing,
            secondaryAction = null,
            disconnectVisible = false,
        )
    }

    /**
     * 连接控制栏可用性：
     * - 未连接 / 连接失败 / 已断开 / 重连暂停：可重试、可切换设备、不可断开
     * - 连接中 / 服务发现 / 订阅 / 自动重试等待：不可重试、不可切换设备、可断开
     * - 已连接：不可重试、不可切换设备、可断开
     * - 蓝牙关闭：全部暂不可用
     * - 缺权限：可重试（点击引导授权），设备列表无法读取故不可切换
     */
    fun controlBar(
        setupState: DeviceSetupState,
        connectionState: AncsConnectionState,
    ): ConnectionControlBar = when (setupState) {
        DeviceSetupState.Unconfigured -> ConnectionControlBar(
            retryEnabled = true,
            disconnectEnabled = false,
            deviceSelectorEnabled = true,
        )

        is DeviceSetupState.NeedsRepair -> ConnectionControlBar(
            retryEnabled = true,
            disconnectEnabled = false,
            deviceSelectorEnabled = true,
        )

        is DeviceSetupState.Configured -> when (connectionState) {
            // 核对终态不能用「重试」表达：配对还在不在尚未确认，重试＝盲连。
            // 用户在这里只有「检查配对」这一个出口（Codex 复审 P1-3）。
            AncsConnectionState.PairingNeedsVerification -> ConnectionControlBar(
                retryEnabled = false,
                disconnectEnabled = false,
                deviceSelectorEnabled = true,
            )

            AncsConnectionState.Idle,
            AncsConnectionState.ReconnectPaused,
            is AncsConnectionState.Failed,
            is AncsConnectionState.Disconnected,
            AncsConnectionState.PairingFailed,
            -> ConnectionControlBar(
                retryEnabled = true,
                disconnectEnabled = false,
                deviceSelectorEnabled = true,
            )

            AncsConnectionState.Connecting,
            AncsConnectionState.DiscoveringServices,
            AncsConnectionState.Subscribing,
            is AncsConnectionState.WaitingToRetry,
            AncsConnectionState.Ready,
            -> ConnectionControlBar(
                retryEnabled = false,
                disconnectEnabled = true,
                deviceSelectorEnabled = false,
            )

            AncsConnectionState.BluetoothOff -> ConnectionControlBar()

            AncsConnectionState.PermissionRequired -> ConnectionControlBar(
                retryEnabled = true,
                disconnectEnabled = false,
                deviceSelectorEnabled = false,
            )
        }
    }
}
