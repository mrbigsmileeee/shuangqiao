package com.shuangqiao.ancsdetector

import android.app.Application
import com.shuangqiao.ancsdetector.bluetooth.AncsGattClient
import com.shuangqiao.ancsdetector.bluetooth.ConnectionRepository
import com.shuangqiao.ancsdetector.bluetooth.CoroutineRetryScheduler
import com.shuangqiao.ancsdetector.bluetooth.ReconnectBackoff
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

class ShuangqiaoApp : Application() {
    private val connectionScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val connectionRepository: ConnectionRepository by lazy {
        ConnectionRepository(
            transport = AncsGattClient(this),
            backoff = ReconnectBackoff(),
            retryScheduler = CoroutineRetryScheduler(connectionScope),
        )
    }
}
