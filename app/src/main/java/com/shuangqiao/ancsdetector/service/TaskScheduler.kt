package com.shuangqiao.ancsdetector.service

import android.os.Handler
import android.os.Looper

fun interface TaskScheduler {
    fun schedule(delayMillis: Long, action: () -> Unit)
}

class HandlerScheduler(
    private val handler: Handler = Handler(Looper.getMainLooper()),
) : TaskScheduler {
    override fun schedule(delayMillis: Long, action: () -> Unit) {
        handler.postDelayed(action, delayMillis)
    }
}
