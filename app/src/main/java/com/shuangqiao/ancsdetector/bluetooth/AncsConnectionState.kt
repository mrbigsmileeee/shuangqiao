package com.shuangqiao.ancsdetector.bluetooth

sealed interface AncsConnectionState {
    val label: String
    val isTerminal: Boolean
        get() = false

    data object Idle : AncsConnectionState {
        override val label: String = "未连接"
    }

    data object Connecting : AncsConnectionState {
        override val label: String = "连接中…"
    }

    data object DiscoveringServices : AncsConnectionState {
        override val label: String = "连接中…"
    }

    data object Subscribing : AncsConnectionState {
        override val label: String = "连接中…"
    }

    data object Ready : AncsConnectionState {
        override val label: String = "已连接"
    }

    data object BluetoothOff : AncsConnectionState {
        override val label: String = "蓝牙已关闭"
    }

    data object PermissionRequired : AncsConnectionState {
        override val label: String = "需要附近设备权限"
    }

    data class WaitingToRetry(
        val attempt: Int,
        val delayMillis: Long,
    ) : AncsConnectionState {
        override val label: String = "正在尝试恢复连接"
    }

    data object ReconnectPaused : AncsConnectionState {
        override val label: String = "连接遇到困难"
        override val isTerminal: Boolean = true
    }

    /**
     * LE 配对 / 链路加密未能建立。ANCS 要求加密的 LE 链路；iPhone 会在未加密时短暂接受连接后掐断。
     * 这是终态：不会自动退避重连，必须由用户去系统蓝牙重新配对后再连。
     */
    data object PairingFailed : AncsConnectionState {
        override val label: String = "配对失败，请重新配对"
        override val isTerminal: Boolean = true
    }

    data class Failed(val message: String) : AncsConnectionState {
        override val label: String = "连接遇到困难"
        override val isTerminal: Boolean = true
    }

    /**
     * 链路断开（对端或本地主动断开，非失败）。
     * [statusCode] 携带底层 HCI/GATT 断线原因码（0 表示优雅断开），便于诊断抖动，
     * 默认 null 以保持既有调用点向后兼容。绝不承载任何验证码/通知正文。
     */
    data class Disconnected(val reason: String, val statusCode: Int? = null) : AncsConnectionState {
        override val label: String = "已断开"
        override val isTerminal: Boolean = true
    }
}
