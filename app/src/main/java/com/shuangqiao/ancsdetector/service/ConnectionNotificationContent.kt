package com.shuangqiao.ancsdetector.service

import android.content.Context
import com.shuangqiao.ancsdetector.R
import com.shuangqiao.ancsdetector.bluetooth.AncsConnectionState

object ConnectionNotificationContent {
    /** 标题直接复用应用名资源，不再单独维护「双机验证码」硬编码文案。 */
    @Suppress("UNUSED_PARAMETER")
    fun title(context: Context, state: AncsConnectionState): String =
        context.getString(R.string.app_name)

    fun text(context: Context, state: AncsConnectionState): String =
        context.getString(textRes(state))

    /** 状态到文案资源的纯映射（不含 Context），便于单元测试覆盖全部状态分支。 */
    fun textRes(state: AncsConnectionState): Int = when (state) {
        AncsConnectionState.Idle -> R.string.notification_state_idle
        AncsConnectionState.Connecting -> R.string.notification_state_connecting
        AncsConnectionState.DiscoveringServices -> R.string.notification_state_discovering_services
        AncsConnectionState.Subscribing -> R.string.notification_state_subscribing
        AncsConnectionState.Ready -> R.string.notification_state_ready
        AncsConnectionState.BluetoothOff -> R.string.notification_state_bluetooth_off
        AncsConnectionState.PermissionRequired -> R.string.notification_state_permission_required
        is AncsConnectionState.WaitingToRetry -> R.string.notification_state_waiting_to_retry
        AncsConnectionState.ReconnectPaused -> R.string.notification_state_reconnect_paused
        is AncsConnectionState.Failed -> R.string.notification_state_failed
        is AncsConnectionState.Disconnected -> R.string.notification_state_disconnected
        AncsConnectionState.PairingFailed -> R.string.notification_state_pairing_failed
        AncsConnectionState.PairingNeedsVerification -> R.string.notification_state_pairing_needs_verification
    }
}
