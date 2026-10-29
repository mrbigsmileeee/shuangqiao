package com.shuangqiao.ancsdetector.service

import android.Manifest
import android.app.NotificationManager
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import com.shuangqiao.ancsdetector.ShuangqiaoApp
import com.shuangqiao.ancsdetector.bluetooth.BluetoothPowerMapper
import com.shuangqiao.ancsdetector.bluetooth.ConnectionIntent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class AncsConnectionService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val app by lazy { application as ShuangqiaoApp }
    private val repository by lazy { app.connectionRepository }
    private val otpPresenter by lazy { SmsOtpPresenter(applicationContext) }
    private val resolvedDispatcher by lazy {
        ResolvedNotificationDispatcher(
            recordStep = app.historyRepository::record,
            copyStep = { otp ->
                app.clipboardController.write(otp)
                Unit
            },
            notifyStep = otpPresenter::onResolved,
        )
    }
    private var notificationJob: Job? = null
    private var otpJob: Job? = null
    private var receiverRegistered = false

    private val bluetoothStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            val adapterState = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
            repository.onBluetoothPowerStateChanged(BluetoothPowerMapper.map(adapterState))
        }
    }

    override fun onCreate() {
        super.onCreate()
        ConnectionNotifications.createChannels(this)
        registerBluetoothStateReceiver()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!hasBluetoothConnectPermission()) {
            repository.onPermissionRequired()
            stopSelf(startId)
            return START_NOT_STICKY
        }

        val initialNotification = ConnectionNotifications.build(this, repository.state.value)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    ConnectionNotifications.NOTIFICATION_ID,
                    initialNotification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
                )
            } else {
                startForeground(ConnectionNotifications.NOTIFICATION_ID, initialNotification)
            }
        } catch (_: SecurityException) {
            repository.onPermissionRequired()
            stopSelf(startId)
            return START_NOT_STICKY
        }

        observeStateForNotification()
        observeResolvedNotifications()
        if (repository.intent.value !is ConnectionIntent.Active) {
            repository.beginConnection()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (receiverRegistered) {
            unregisterReceiver(bluetoothStateReceiver)
            receiverRegistered = false
        }
        notificationJob?.cancel()
        otpJob?.cancel()
        serviceScope.cancel()
        // Drop any pending OTP tokens so a stopped session cannot surface a stale code (rewrite H).
        OtpTokenStore.clearAll()
        if (repository.intent.value != ConnectionIntent.DisconnectedByUser) {
            repository.abortConnection("连接服务已停止")
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun observeStateForNotification() {
        if (notificationJob != null) return
        val manager = getSystemService(NotificationManager::class.java)
        notificationJob = serviceScope.launch {
            repository.state.collectLatest { state ->
                manager.notify(
                    ConnectionNotifications.NOTIFICATION_ID,
                    ConnectionNotifications.build(this@AncsConnectionService, state),
                )
            }
        }
    }

    private fun observeResolvedNotifications() {
        if (otpJob != null) return
        otpJob = serviceScope.launch {
            repository.resolvedNotifications.collect { resolved ->
                resolvedDispatcher.dispatch(resolved)
            }
        }
    }

    private fun registerBluetoothStateReceiver() {
        val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(bluetoothStateReceiver, filter, RECEIVER_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(bluetoothStateReceiver, filter)
        }
        receiverRegistered = true
    }

    private fun hasBluetoothConnectPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
}
