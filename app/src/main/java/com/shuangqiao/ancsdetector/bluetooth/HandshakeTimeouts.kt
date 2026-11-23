package com.shuangqiao.ancsdetector.bluetooth

/**
 * 握手三阶段（连接 / 发现服务 / 订阅通知）的有界超时。
 *
 * 为什么需要：这三步只靠 GATT 回调前进，任何一步的回调不来，[AncsConnectionState] 就永久
 * 停在「连接中…」——既不产生 `Failed` 也不排重试，而且 [ConnectionRepository] 的
 * `canBeginConnection()` 在这三个状态下返回 false，于是自动重连和服务重建入口全部被拦，
 * App 自己没有任何出口（真机长时间断开后卡死在「正在连接」的现场形态即此）。
 *
 * 默认值 15s / 10s / 10s 是**待验证的初始参数**，不是已经证明合适的最终值：
 * 上线前需要按真机正常连接的耗时分布再校准，避免正常机器被超时误杀。
 */
data class HandshakeTimeouts(
    val connectingMillis: Long = DEFAULT_CONNECTING_MILLIS,
    val discoveringServicesMillis: Long = DEFAULT_DISCOVERING_SERVICES_MILLIS,
    val subscribingMillis: Long = DEFAULT_SUBSCRIBING_MILLIS,
) {
    init {
        require(connectingMillis > 0) { "connectingMillis must be positive" }
        require(discoveringServicesMillis > 0) { "discoveringServicesMillis must be positive" }
        require(subscribingMillis > 0) { "subscribingMillis must be positive" }
    }

    /** 该状态对应的握手超时；不在握手三阶段返回 null（即不设看门狗）。 */
    fun timeoutFor(state: AncsConnectionState): Long? = when (state) {
        AncsConnectionState.Connecting -> connectingMillis
        AncsConnectionState.DiscoveringServices -> discoveringServicesMillis
        AncsConnectionState.Subscribing -> subscribingMillis
        else -> null
    }

    companion object {
        const val DEFAULT_CONNECTING_MILLIS = 15_000L
        const val DEFAULT_DISCOVERING_SERVICES_MILLIS = 10_000L
        const val DEFAULT_SUBSCRIBING_MILLIS = 10_000L
    }
}
