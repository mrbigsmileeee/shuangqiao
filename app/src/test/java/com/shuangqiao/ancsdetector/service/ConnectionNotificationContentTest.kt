package com.shuangqiao.ancsdetector.service

import com.shuangqiao.ancsdetector.bluetooth.AncsConnectionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class ConnectionNotificationContentTest {
    @Test
    fun `notification text exposes only connection state`() {
        val samples = listOf(
            AncsConnectionState.Idle to "等待连接",
            AncsConnectionState.Connecting to "正在连接",
            AncsConnectionState.DiscoveringServices to "正在发现服务",
            AncsConnectionState.Subscribing to "正在订阅通知",
            AncsConnectionState.Ready to "已连接",
            AncsConnectionState.BluetoothOff to "蓝牙已关闭",
            AncsConnectionState.PermissionRequired to "需要附近设备权限",
            AncsConnectionState.WaitingToRetry(2, 2_000) to "等待重连",
            AncsConnectionState.ReconnectPaused to "连接遇到困难",
            AncsConnectionState.Failed("secret detail") to "连接失败",
            AncsConnectionState.Disconnected("secret detail") to "已断开",
        )

        samples.forEach { (state, expectedText) ->
            assertEquals("双桥", ConnectionNotificationContent.title(state))
            assertEquals(expectedText, ConnectionNotificationContent.text(state))
        }
    }

    @Test
    fun `notification content never includes device or payload details`() {
        val forbidden = listOf(
            "iPhone",
            "AA:BB:CC:DD:EE:FF",
            "验证码",
            "123456",
            "secret detail",
        )

        val content = listOf(
            AncsConnectionState.Ready,
            AncsConnectionState.ReconnectPaused,
            AncsConnectionState.Failed("secret detail"),
            AncsConnectionState.Disconnected("AA:BB:CC:DD:EE:FF"),
        ).flatMap { state ->
            listOf(
                ConnectionNotificationContent.title(state),
                ConnectionNotificationContent.text(state),
            )
        }.joinToString(" ")

        forbidden.forEach { value ->
            assertFalse("content leaked $value", content.contains(value, ignoreCase = true))
        }
    }
}
