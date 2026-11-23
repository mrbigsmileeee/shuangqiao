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

    /**
     * 系统侧配对记录消失：服务收到**当前目标**的 BOND_NONE 广播，且当时配对表可读、
     * 确实已不含该地址（区别于 [PairingFailed] 的「LE 加密/绑定建立失败」）。
     * 终态：不再自动重连；用户到系统蓝牙重新配对后（BOND_BONDED 且身份匹配）自动接回。
     * 连接意图保持不变——记住的地址就是 BOND_BONDED 时身份匹配的依据，绝不能在这里丢。
     */
    data object PairingNeedsVerification : AncsConnectionState {
        override val label: String = "iPhone 配对状态需要核对"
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
