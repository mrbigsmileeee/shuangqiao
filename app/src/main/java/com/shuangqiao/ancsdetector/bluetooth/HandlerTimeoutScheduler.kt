package com.shuangqiao.ancsdetector.bluetooth

import android.os.Handler

/**
 * [TimeoutScheduler] backed by a [Handler]. The scheduled [action] runs on the handler's thread,
 * which is the main looper in this app. All fetcher state changes therefore occur on the main
 * thread, serialized with the code that processes incoming Data Source fragments.
 */
class HandlerTimeoutScheduler(private val handler: Handler) : TimeoutScheduler {
    override fun schedule(delayMillis: Long, action: () -> Unit): TimeoutHandle {
        val runnable = Runnable { action() }
        handler.postDelayed(runnable, delayMillis)
        return object : TimeoutHandle {
            override fun cancel() {
                handler.removeCallbacks(runnable)
            }
        }
    }
}
