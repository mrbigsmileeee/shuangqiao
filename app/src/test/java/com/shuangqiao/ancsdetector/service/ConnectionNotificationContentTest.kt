package com.shuangqiao.ancsdetector.service

import com.shuangqiao.ancsdetector.R
import com.shuangqiao.ancsdetector.bluetooth.AncsConnectionState
import org.junit.Assert.assertEquals
import org.junit.Test

class ConnectionNotificationContentTest {
    @Test
    fun `every connection state maps to its own notification string resource`() {
        val samples = listOf(
            AncsConnectionState.Idle to R.string.notification_state_idle,
            AncsConnectionState.Connecting to R.string.notification_state_connecting,
            AncsConnectionState.DiscoveringServices to R.string.notification_state_discovering_services,
            AncsConnectionState.Subscribing to R.string.notification_state_subscribing,
            AncsConnectionState.Ready to R.string.notification_state_ready,
            AncsConnectionState.BluetoothOff to R.string.notification_state_bluetooth_off,
            AncsConnectionState.PermissionRequired to R.string.notification_state_permission_required,
            AncsConnectionState.WaitingToRetry(2, 2_000) to R.string.notification_state_waiting_to_retry,
            AncsConnectionState.ReconnectPaused to R.string.notification_state_reconnect_paused,
            AncsConnectionState.Failed("secret detail") to R.string.notification_state_failed,
            AncsConnectionState.Disconnected("secret detail") to R.string.notification_state_disconnected,
            AncsConnectionState.PairingFailed to R.string.notification_state_pairing_failed,
            AncsConnectionState.PairingNeedsVerification to
                R.string.notification_state_pairing_needs_verification,
        )

        assertEquals(13, samples.map { it.second }.toSet().size)
        samples.forEach { (state, expectedRes) ->
            assertEquals(expectedRes, ConnectionNotificationContent.textRes(state))
        }
    }

    @Test
    fun `notification text ignores payload details carried by the state`() {
        assertEquals(
            ConnectionNotificationContent.textRes(AncsConnectionState.Failed("secret detail")),
            ConnectionNotificationContent.textRes(AncsConnectionState.Failed("AA:BB:CC:DD:EE:FF")),
        )
        assertEquals(
            ConnectionNotificationContent.textRes(AncsConnectionState.Disconnected("secret detail")),
            ConnectionNotificationContent.textRes(AncsConnectionState.Disconnected("")),
        )
    }
}
