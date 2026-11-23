package com.shuangqiao.ancsdetector.selfcheck

import com.shuangqiao.ancsdetector.bluetooth.AncsConnectionState
import com.shuangqiao.ancsdetector.bluetooth.AncsLogEntry
import com.shuangqiao.ancsdetector.bluetooth.DisconnectReason

/** 会话内监测信号快照：全部为内存数据，不做持久化、不含敏感内容。 */
data class HealthSignals(
    val lastReadyTime: Long? = null,
    val lastAncsEventTime: Long? = null,
    val lastGattError: GattFailureKind? = null,
    val lastGattErrorTime: Long? = null,
    val lastDisconnectReason: DisconnectReason? = null,
)

/**
 * 纯 Kotlin 连接健康信号记录器。
 * 由极薄的 Android 观察者（观察 ConnectionRepository 状态流、日志流与通知事件流）喂入。
 */
class ConnectionHealthMonitor {
    private var lastReadyTime: Long? = null
    private var lastAncsEventTime: Long? = null
    private var lastGattError: GattFailureKind? = null
    private var lastGattErrorTime: Long? = null
    private var lastDisconnectReason: DisconnectReason? = null

    fun recordReady(nowMillis: Long) {
        lastReadyTime = nowMillis
        // 成功进入 Ready 意味着链路可用，清除此前的失败证据。
        lastGattError = null
        lastGattErrorTime = null
    }

    fun recordAncsEvent(nowMillis: Long) {
        lastAncsEventTime = nowMillis
    }

    fun recordGattError(kind: GattFailureKind, nowMillis: Long) {
        lastGattError = kind
        lastGattErrorTime = nowMillis
    }

    fun recordDisconnect(reason: DisconnectReason, nowMillis: Long) {
        lastDisconnectReason = reason
        if (reason == DisconnectReason.BluetoothOff) {
            lastGattError = GattFailureKind.Local
            lastGattErrorTime = nowMillis
        }
    }

    /**
     * 极薄观察者入口：连接状态流 → 记录 Ready / 断开 / 蓝牙关闭。
     * 不读蓝牙 API、不写日志；failure 归类由 [onTransitLogs] 完成。
     */
    fun onConnectionState(state: AncsConnectionState, nowMillis: Long) {
        when (state) {
            is AncsConnectionState.Ready -> recordReady(nowMillis)
            is AncsConnectionState.BluetoothOff -> recordDisconnect(DisconnectReason.BluetoothOff, nowMillis)
            is AncsConnectionState.Disconnected -> recordDisconnect(DisconnectReason.RemoteClosed, nowMillis)
            else -> Unit
        }
    }

    /**
     * 极薄观察者入口：GATT 错误日志 → 归类 GattFailureKind。
     * 从最近一条含 status 码的日志解析（GATT_CONN_TERMINATE_PEER_USER = 19）。
     */
    fun onTransitLogs(logs: List<AncsLogEntry>) {
        logs.lastOrNull()?.let { entry ->
            classifyGattStatus(entry.message)?.let { kind ->
                recordGattError(kind, entry.timestampMillis)
            }
        }
    }

    fun reset() {
        lastReadyTime = null
        lastAncsEventTime = null
        lastGattError = null
        lastGattErrorTime = null
        lastDisconnectReason = null
    }

    fun snapshot(): HealthSignals = HealthSignals(
        lastReadyTime = lastReadyTime,
        lastAncsEventTime = lastAncsEventTime,
        lastGattError = lastGattError,
        lastGattErrorTime = lastGattErrorTime,
        lastDisconnectReason = lastDisconnectReason,
    )

    companion object {
        private val GATT_STATUS = Regex("GATT connection status (\\d+)")

        /** 从日志消息解析 GATT status 码；非失败日志返回 null（不做错误记录）。 */
        fun classifyGattStatus(message: String): GattFailureKind? {
            val status = GATT_STATUS.find(message)?.groupValues?.get(1)?.toIntOrNull() ?: return null
            if (status == 0) return null
            return when (status) {
                19 -> GattFailureKind.PeerUser
                8, 22, 133 -> GattFailureKind.Timeout
                else -> GattFailureKind.Local
            }
        }
    }
}