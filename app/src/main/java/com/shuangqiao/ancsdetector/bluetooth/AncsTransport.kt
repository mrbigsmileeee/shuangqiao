package com.shuangqiao.ancsdetector.bluetooth

import com.shuangqiao.ancsdetector.ancs.NotificationSourceEvent

interface AncsTransport {
    fun setEventListener(listener: (AncsTransportEvent) -> Unit)
    fun connect(deviceAddress: String): Result<Unit>
    fun close()
}

sealed interface AncsTransportEvent {
    data class StateChanged(val state: AncsConnectionState) : AncsTransportEvent
    data class NotificationReceived(val event: NotificationSourceEvent) : AncsTransportEvent
    data class Log(val entry: AncsLogEntry) : AncsTransportEvent
}
