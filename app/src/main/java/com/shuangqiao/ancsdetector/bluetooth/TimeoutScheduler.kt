package com.shuangqiao.ancsdetector.bluetooth

/**
 * Schedules a one-shot action after [delayMillis], used to abandon a stuck in-flight request.
 *
 * The production implementation posts to the main-thread [android.os.Handler] so that every mutation
 * of the fetcher's state happens on a single serialized thread, avoiding races with the Binder
 * thread that delivers GATT callbacks.
 */
interface TimeoutScheduler {
    fun schedule(delayMillis: Long, action: () -> Unit): TimeoutHandle
}

interface TimeoutHandle {
    fun cancel()
}
