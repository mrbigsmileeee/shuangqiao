package com.shuangqiao.ancsdetector.bluetooth

import com.shuangqiao.ancsdetector.ancs.NotificationSourceEvent
import com.shuangqiao.ancsdetector.ancs.ResolvedAncsNotification

interface AncsTransport {
    fun setEventListener(listener: (AncsTransportEvent) -> Unit)
    fun connect(deviceAddress: String): Result<Unit>
    /** true only when one system-managed wait has actually been started. */
    fun connectWhenAvailable(deviceAddress: String): Result<Boolean> = Result.success(false)
    fun close()

    /**
     * 当前传输会话的身份（单调递增，每次拆会话/开新会话都会变）。
     *
     * 用途只有一个：让仓库能判断一条迟到的状态事件是不是**已经被拆掉的那个会话**发出的。
     * 仓库在受理 [AncsTransportEvent.StateChanged] 时会拿事件自带的 [AncsTransportEvent.StateChanged.sessionId]
     * 与这里的实时值比对，不一致一律丢弃。
     *
     * 默认实现返回 0，只是为了不让 JVM 假传输都必须实现它；**生产实现 [AncsGattClient]
     * 必须覆盖为真实会话号**，这一点由源码策略测试锁定（MainActivitySourcePolicyTest）。
     * 0 表示"未标注"，只在测试替身里出现。
     */
    fun currentSessionId(): Long = 0L
}

sealed interface AncsTransportEvent {
    /**
     * @param sessionId 发出这条事件时传输层所处的会话号。默认 0 = 未标注（仅测试替身）。
     *   生产实现 [AncsGattClient] 必须填写真实会话号，否则仓库无法区分迟到事件。
     */
    data class StateChanged(val state: AncsConnectionState, val sessionId: Long = 0L) : AncsTransportEvent
    data class NotificationReceived(val event: NotificationSourceEvent) : AncsTransportEvent
    data class NotificationAttributesResolved(val data: ResolvedAncsNotification) : AncsTransportEvent
    data class Log(val entry: AncsLogEntry) : AncsTransportEvent
}
