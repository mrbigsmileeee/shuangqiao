package com.shuangqiao.ancsdetector.bluetooth

sealed interface AncsConnectionState {
    val label: String
    val isTerminal: Boolean
        get() = false

    data object Idle : AncsConnectionState {
        override val label: String = "Idle"
    }

    data object Connecting : AncsConnectionState {
        override val label: String = "Connecting"
    }

    data object DiscoveringServices : AncsConnectionState {
        override val label: String = "Discovering services"
    }

    data object Subscribing : AncsConnectionState {
        override val label: String = "Subscribing"
    }

    data object Ready : AncsConnectionState {
        override val label: String = "Ready"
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
        override val label: String = "重连等待中（第 $attempt 次，${delayMillis / 1_000}s 后）"
    }

    data class Failed(val message: String) : AncsConnectionState {
        override val label: String = "Failed: $message"
        override val isTerminal: Boolean = true
    }

    data class Disconnected(val reason: String) : AncsConnectionState {
        override val label: String = "Disconnected: $reason"
        override val isTerminal: Boolean = true
    }
}

