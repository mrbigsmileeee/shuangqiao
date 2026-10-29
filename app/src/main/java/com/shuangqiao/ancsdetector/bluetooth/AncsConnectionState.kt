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

    data class Failed(val message: String) : AncsConnectionState {
        override val label: String = "连接遇到困难"
        override val isTerminal: Boolean = true
    }

    data class Disconnected(val reason: String) : AncsConnectionState {
        override val label: String = "已断开"
        override val isTerminal: Boolean = true
    }
}
