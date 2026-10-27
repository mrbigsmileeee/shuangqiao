package com.shuangqiao.ancsdetector.bluetooth

fun interface RetryHandle {
    fun cancel()
}

fun interface RetryScheduler {
    fun schedule(delayMillis: Long, action: () -> Unit): RetryHandle
}
