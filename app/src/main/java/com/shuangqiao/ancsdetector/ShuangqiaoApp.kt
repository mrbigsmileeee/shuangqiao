package com.shuangqiao.ancsdetector

import android.app.Application
import com.shuangqiao.ancsdetector.bluetooth.AncsGattClient
import com.shuangqiao.ancsdetector.bluetooth.ConnectionRepository
import com.shuangqiao.ancsdetector.bluetooth.CoroutineRetryScheduler
import com.shuangqiao.ancsdetector.bluetooth.ReconnectBackoff
import com.shuangqiao.ancsdetector.device.AndroidStringPreferences
import com.shuangqiao.ancsdetector.device.LastDeviceStore
import com.shuangqiao.ancsdetector.device.PreferencesLastDeviceStore
import com.shuangqiao.ancsdetector.history.HistoryRepository
import com.shuangqiao.ancsdetector.history.SystemClockImpl
import com.shuangqiao.ancsdetector.onboarding.OnboardingCoordinator
import com.shuangqiao.ancsdetector.onboarding.PermissionRequestHistory
import com.shuangqiao.ancsdetector.onboarding.PreferencesPermissionRequestHistory
import com.shuangqiao.ancsdetector.service.AndroidClipboardWriter
import com.shuangqiao.ancsdetector.service.ClipboardController
import com.shuangqiao.ancsdetector.service.HandlerScheduler
import com.shuangqiao.ancsdetector.startup.StartupCoordinator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

class ShuangqiaoApp : Application() {
    override fun onCreate() {
        super.onCreate()
        historyRepository.loadFromDisk()
    }

    private val connectionScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val persistenceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val clipboardController: ClipboardController by lazy {
        ClipboardController(
            writer = AndroidClipboardWriter(this),
            scheduler = HandlerScheduler(),
            clock = SystemClockImpl,
        )
    }

    val lastDeviceStore: LastDeviceStore by lazy {
        PreferencesLastDeviceStore(
            AndroidStringPreferences(
                getSharedPreferences(LAST_DEVICE_PREFERENCES, MODE_PRIVATE),
            ),
        )
    }

    val permissionRequestHistory: PermissionRequestHistory by lazy {
        PreferencesPermissionRequestHistory(
            AndroidStringPreferences(
                getSharedPreferences(PERMISSION_REQUEST_PREFERENCES, MODE_PRIVATE),
            ),
        )
    }

    val startupCoordinator: StartupCoordinator by lazy { StartupCoordinator() }
    val onboardingCoordinator: OnboardingCoordinator by lazy { OnboardingCoordinator() }

    val historyRepository: HistoryRepository by lazy {
        HistoryRepository.fromContext(
            context = this,
            otpCopier = clipboardController::write,
            scope = persistenceScope,
        )
    }

    val connectionRepository: ConnectionRepository by lazy {
        ConnectionRepository(
            transport = AncsGattClient(this),
            backoff = ReconnectBackoff(),
            retryScheduler = CoroutineRetryScheduler(connectionScope),
        )
    }

    private companion object {
        const val LAST_DEVICE_PREFERENCES = "shuangqiao_last_device"
        const val PERMISSION_REQUEST_PREFERENCES = "shuangqiao_permission_requests"
    }
}
