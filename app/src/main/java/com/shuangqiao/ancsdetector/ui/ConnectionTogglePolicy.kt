package com.shuangqiao.ancsdetector.ui

import com.shuangqiao.ancsdetector.bluetooth.AncsConnectionState
import com.shuangqiao.ancsdetector.startup.DeviceSetupState

enum class ConnectionToggleAction { Connect, Disconnect }

data class ConnectionToggleControls(
    val action: ConnectionToggleAction,
    val enabled: Boolean = true,
    val deviceSelectorEnabled: Boolean,
)

/** Presentation only: one cancellable connection action and an independently available picker. */
object ConnectionTogglePolicy {
    fun controls(setup: DeviceSetupState, state: AncsConnectionState): ConnectionToggleControls {
        val active = setup is DeviceSetupState.Configured && isActive(state)
        return ConnectionToggleControls(
            action = if (active) ConnectionToggleAction.Disconnect else ConnectionToggleAction.Connect,
            deviceSelectorEnabled = state != AncsConnectionState.BluetoothOff &&
                state != AncsConnectionState.PermissionRequired,
        )
    }

    internal fun isActive(state: AncsConnectionState): Boolean = when (state) {
        AncsConnectionState.Ready, AncsConnectionState.Connecting,
        AncsConnectionState.DiscoveringServices, AncsConnectionState.Subscribing -> true
        else -> false
    }
}

object DeviceSelectionPolicy {
    fun shouldConnect(currentAddress: String?, targetAddress: String, state: AncsConnectionState): Boolean =
        !targetAddress.equals(currentAddress, ignoreCase = true) || !ConnectionTogglePolicy.isActive(state)
}
