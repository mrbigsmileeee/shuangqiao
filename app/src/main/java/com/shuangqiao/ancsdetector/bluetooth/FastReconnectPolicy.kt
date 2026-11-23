package com.shuangqiao.ancsdetector.bluetooth

/**
 * 物理断连后的「快速重连窗口」策略（纯逻辑，便于单测）。
 *
 * 背景：GATT 以 autoConnect=false 建立，系统不会替我们重连；常规退避最长 60 秒，
 * 设备回到范围后可能还要等一分钟才开始下一次连接。本策略让断连后的前若干次重试
 * 保持在 2 秒级，使「走开再回来」能在数秒内恢复，之后退回常规退避以省电。
 */
object FastReconnectPolicy {
    /** 快速窗口内每次重试的间隔：2 秒。 */
    const val FAST_RETRY_DELAY_MILLIS = 2_000L

    /** 快速窗口允许的重试次数：10 次，约覆盖断连后 20 秒。 */
    const val FAST_RETRY_ATTEMPTS = 10

    /** 是否仍处于快速窗口（尚未用完配额）。 */
    fun shouldUseFastRetry(fastRetriesUsed: Int): Boolean = fastRetriesUsed < FAST_RETRY_ATTEMPTS
}