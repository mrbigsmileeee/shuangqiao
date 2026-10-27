package com.shuangqiao.ancsdetector.bluetooth

sealed interface ConnectionIntent {
    data object Idle : ConnectionIntent
    data class Connecting(val deviceAddress: String) : ConnectionIntent
    data class Active(val deviceAddress: String) : ConnectionIntent
    data object DisconnectedByUser : ConnectionIntent
}
