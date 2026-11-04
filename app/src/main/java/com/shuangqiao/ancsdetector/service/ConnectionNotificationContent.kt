package com.shuangqiao.ancsdetector.service

import com.shuangqiao.ancsdetector.bluetooth.AncsConnectionState

object ConnectionNotificationContent {
    fun title(state: AncsConnectionState): String = "双机验证码"

    fun text(state: AncsConnectionState): String = when (state) {
        AncsConnectionState.Idle -> "等待连接"
        AncsConnectionState.Connecting -> "正在连接"
        AncsConnectionState.DiscoveringServices -> "正在发现服务"
        AncsConnectionState.Subscribing -> "正在订阅通知"
        AncsConnectionState.Ready -> "已连接"
        AncsConnectionState.BluetoothOff -> "蓝牙已关闭"
        AncsConnectionState.PermissionRequired -> "需要附近设备权限"
        is AncsConnectionState.WaitingToRetry -> "等待重连"
        AncsConnectionState.ReconnectPaused -> "连接遇到困难"
        is AncsConnectionState.Failed -> "连接失败"
        is AncsConnectionState.Disconnected -> "已断开"
        AncsConnectionState.PairingFailed -> "配对失败，请重新配对"
    }
}
