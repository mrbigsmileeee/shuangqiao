package com.shuangqiao.ancsdetector.bluetooth

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class CoroutineRetryScheduler(
    private val scope: CoroutineScope,
) : RetryScheduler {
    override fun schedule(delayMillis: Long, action: () -> Unit): RetryHandle {
        val job = scope.launch {
            delay(delayMillis)
            action()
        }
        return RetryHandle(job::cancel)
    }
}
