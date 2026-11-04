package com.shuangqiao.ancsdetector.bluetooth

import com.shuangqiao.ancsdetector.ancs.NotificationSourceEvent
import com.shuangqiao.ancsdetector.ancs.ResolvedAncsNotification
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

class ConnectionRepository(
    private val transport: AncsTransport,
    private val backoff: ReconnectBackoff,
    private val retryScheduler: RetryScheduler,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val maxConsecutiveFailures: Int = DEFAULT_MAX_CONSECUTIVE_FAILURES,
    private val pausedProbeDelayMillis: Long = DEFAULT_PAUSED_PROBE_DELAY_MILLIS,
    private val stallDetector: AncsStallDetector = AncsStallDetector(),
) {
    private val mutableState = MutableStateFlow<AncsConnectionState>(AncsConnectionState.Idle)
    private val mutableIntent = MutableStateFlow<ConnectionIntent>(ConnectionIntent.Idle)
    private val mutableLogs = MutableStateFlow<List<AncsLogEntry>>(emptyList())
    private val mutableNotificationEvents = MutableSharedFlow<NotificationSourceEvent>(
        extraBufferCapacity = NOTIFICATION_EVENT_BUFFER,
    )
    private val mutableResolvedNotifications = MutableSharedFlow<ResolvedAncsNotification>(
        extraBufferCapacity = RESOLVED_EVENT_BUFFER,
    )

    val state: StateFlow<AncsConnectionState> = mutableState.asStateFlow()
    val intent: StateFlow<ConnectionIntent> = mutableIntent.asStateFlow()
    val logs: StateFlow<List<AncsLogEntry>> = mutableLogs.asStateFlow()
    val notificationEvents: SharedFlow<NotificationSourceEvent> =
        mutableNotificationEvents.asSharedFlow()
    val resolvedNotifications: SharedFlow<ResolvedAncsNotification> =
        mutableResolvedNotifications.asSharedFlow()

    private var bluetoothAvailable = true
    private var retryHandle: RetryHandle? = null
    private var connectionAttemptStarted = false
    private var consecutiveFailures = 0

    /** 最近一次收到 ANCS 通知事件的时间（链路心跳）；0 表示尚未建立基线。 */
    private var lastActivityMillis = 0L

    /** 最近一次因假死而自动重建会话的时间；0 表示从未重建。 */
    private var lastStallRebuildMillis = 0L

    init {
        require(maxConsecutiveFailures > 0) { "maxConsecutiveFailures must be positive" }
        require(pausedProbeDelayMillis > 0) { "pausedProbeDelayMillis must be positive" }
        transport.setEventListener(::onTransportEvent)
    }

    fun prepareConnection(deviceAddress: String) {
        require(deviceAddress.isNotBlank()) { "Device address is required" }
        cancelRetry()
        resetFailureCycle()
        connectionAttemptStarted = false
        mutableIntent.value = ConnectionIntent.Connecting(deviceAddress)
        mutableState.value = AncsConnectionState.Connecting
        log("Connection prepared")
    }

    fun beginConnection() {
        if (!canBeginConnection()) return
        connectNow()
    }

    fun abortConnection(message: String) {
        cancelRetry()
        connectionAttemptStarted = false
        transport.close()
        mutableIntent.value = ConnectionIntent.Idle
        mutableState.value = AncsConnectionState.Failed(message)
        log("Connection aborted reason=${sanitize(message)}")
    }

    fun onPermissionRequired() {
        cancelRetry()
        connectionAttemptStarted = false
        transport.close()
        mutableIntent.value = ConnectionIntent.Idle
        mutableState.value = AncsConnectionState.PermissionRequired
        log("Connection blocked reason=PermissionRequired")
    }

    fun retryNow() {
        if (!hasConnectionIntent() || !bluetoothAvailable) return
        cancelRetry()
        connectionAttemptStarted = false
        connectNow()
    }

    fun retryAfterPause() {
        if (mutableState.value != AncsConnectionState.ReconnectPaused) return
        if (!hasConnectionIntent() || !bluetoothAvailable) return

        cancelRetry()
        resetFailureCycle()
        connectionAttemptStarted = false
        connectNow()
    }

    /**
     * 供服务 ticker 调用：Ready 状态下判定链路假死则重建 ANCS 会话。返回是否触发了重建。
     *
     * 假死不是真失败，因此不走 [scheduleBackoffRetry]，不计入失败风暴；
     * 仅复用 [scheduleRetry] 在短暂延迟后重新 [connectNow]（内部会先 close 再 connect）。
     */
    fun maybeRebuildStalledSession(): Boolean {
        if (mutableState.value != AncsConnectionState.Ready) return false
        val now = nowMillis()
        if (!stallDetector.shouldRebuild(lastActivityMillis, lastStallRebuildMillis, now)) return false

        cancelRetry()
        connectionAttemptStarted = false
        lastStallRebuildMillis = now
        log("ANCS stall detected; rebuilding session")
        scheduleRetry(STALL_RECOVERY_DELAY_MILLIS, (backoff.attempt + 1).coerceAtLeast(1))
        return true
    }

    fun disconnectByUser() {
        mutableIntent.value = ConnectionIntent.DisconnectedByUser
        cancelRetry()
        connectionAttemptStarted = false
        transport.close()
        mutableState.value = AncsConnectionState.Disconnected("requested by user")
        log("Disconnected reason=${DisconnectReason.UserRequested}")
    }

    fun onBluetoothPowerStateChanged(powerState: BluetoothPowerState) {
        when (powerState) {
            BluetoothPowerState.Off,
            BluetoothPowerState.TurningOff,
            -> {
                if (mutableIntent.value == ConnectionIntent.DisconnectedByUser) return
                bluetoothAvailable = false
                cancelRetry()
                connectionAttemptStarted = false
                transport.close()
                mutableState.value = AncsConnectionState.BluetoothOff
                log("Bluetooth state=${DisconnectReason.BluetoothOff}")
            }

            BluetoothPowerState.On -> {
                val wasUnavailable = !bluetoothAvailable
                bluetoothAvailable = true
                if (wasUnavailable) {
                    resetFailureCycle()
                    connectionAttemptStarted = false
                    if (hasConnectionIntent()) scheduleFixedRecovery()
                }
            }

            BluetoothPowerState.TurningOn,
            BluetoothPowerState.Unknown,
            -> Unit
        }
    }

    private fun onTransportEvent(event: AncsTransportEvent) {
        when (event) {
            is AncsTransportEvent.Log -> appendLog(event.entry.copy(message = sanitize(event.entry.message)))
            is AncsTransportEvent.NotificationReceived -> {
                lastActivityMillis = nowMillis()
                mutableNotificationEvents.tryEmit(event.event)
            }
            is AncsTransportEvent.NotificationAttributesResolved -> {
                lastActivityMillis = nowMillis()
                mutableResolvedNotifications.tryEmit(event.data)
            }
            is AncsTransportEvent.StateChanged -> onTransportStateChanged(event.state)
        }
    }

    private fun onTransportStateChanged(newState: AncsConnectionState) {
        when (newState) {
            AncsConnectionState.Ready -> {
                cancelRetry()
                resetFailureCycle()
                connectionAttemptStarted = true
                // 刚建立会话时重置心跳基线，避免"刚连上就被判假死"。
                lastActivityMillis = nowMillis()
                currentAddress()?.let { address ->
                    mutableIntent.value = ConnectionIntent.Active(address)
                }
                mutableState.value = AncsConnectionState.Ready
                log("Connection ready")
            }

            is AncsConnectionState.Failed -> scheduleBackoffRetry(DisconnectReason.GattFailed)
            is AncsConnectionState.Disconnected -> scheduleBackoffRetry(DisconnectReason.RemoteClosed)
            AncsConnectionState.BluetoothOff,
            AncsConnectionState.PermissionRequired,
            AncsConnectionState.ReconnectPaused,
            is AncsConnectionState.WaitingToRetry,
            AncsConnectionState.Idle,
            -> Unit

            // PairingFailed is emitted from the transport (AncsGattClient) when the LE bond /
            // link encryption could not be established. It is terminal: surface it without
            // scheduling the backoff reconnect loop.
            AncsConnectionState.PairingFailed -> {
                resetFailureCycle()
                mutableState.value = AncsConnectionState.PairingFailed
                log("Pairing failed; awaiting manual re-pair")
            }

            AncsConnectionState.Connecting,
            AncsConnectionState.DiscoveringServices,
            AncsConnectionState.Subscribing,
            -> mutableState.value = newState
        }
    }

    private fun canBeginConnection(): Boolean {
        if (!bluetoothAvailable || retryHandle != null || connectionAttemptStarted) return false
        if (mutableIntent.value == ConnectionIntent.DisconnectedByUser) return false
        return when (mutableState.value) {
            AncsConnectionState.DiscoveringServices,
            AncsConnectionState.Subscribing,
            AncsConnectionState.Ready,
            AncsConnectionState.ReconnectPaused,
            is AncsConnectionState.WaitingToRetry,
            -> false

            AncsConnectionState.Idle,
            AncsConnectionState.Connecting,
            AncsConnectionState.BluetoothOff,
            AncsConnectionState.PermissionRequired,
            is AncsConnectionState.Failed,
            is AncsConnectionState.Disconnected,
            AncsConnectionState.PairingFailed,
            -> true
        }
    }

    private fun connectNow() {
        val address = currentAddress() ?: return
        if (!bluetoothAvailable || mutableIntent.value == ConnectionIntent.DisconnectedByUser) return

        retryHandle = null
        connectionAttemptStarted = true
        mutableIntent.value = ConnectionIntent.Connecting(address)
        mutableState.value = AncsConnectionState.Connecting
        transport.close()
        log("Connecting to selected paired device")
        transport.connect(address).onFailure {
            scheduleBackoffRetry(DisconnectReason.GattFailed)
        }
    }

    private fun scheduleBackoffRetry(reason: DisconnectReason) {
        if (!bluetoothAvailable || !hasConnectionIntent() || retryHandle != null) return
        // 已处于暂停态：不再走退避序列，仅保持低频探测等待设备回来
        if (mutableState.value == AncsConnectionState.ReconnectPaused) {
            schedulePausedProbe()
            return
        }

        connectionAttemptStarted = false
        consecutiveFailures += 1
        if (consecutiveFailures >= maxConsecutiveFailures) {
            mutableState.value = AncsConnectionState.ReconnectPaused
            log("Reconnect paused reason=$reason failures=$consecutiveFailures")
            schedulePausedProbe()
            return
        }

        val delayMillis = backoff.nextDelayMillis()
        scheduleRetry(delayMillis, backoff.attempt)
        log("Schedule retry reason=$reason attempt=${backoff.attempt} delayMs=$delayMillis")
    }

    /**
     * 暂停态下的低频探测：不改变 [AncsConnectionState.ReconnectPaused] 展示状态，
     * 每 [pausedProbeDelayMillis] 唤醒一次连接尝试。设备回到范围内即可自动恢复，
     * 无需用户手动点击「重新尝试」；连续失败也不会再退回高频风暴。
     */
    private fun schedulePausedProbe(delayMillis: Long = pausedProbeDelayMillis) {
        if (retryHandle != null) return
        if (!bluetoothAvailable || !hasConnectionIntent()) return

        retryHandle = retryScheduler.schedule(delayMillis) {
            retryHandle = null
            if (mutableState.value == AncsConnectionState.ReconnectPaused) {
                connectionAttemptStarted = false
                connectNow()
            }
        }
        log("Paused probe scheduled delayMs=$delayMillis")
    }

    private fun scheduleFixedRecovery() {
        if (retryHandle != null) return
        val attempt = (backoff.attempt + 1).coerceAtLeast(1)
        scheduleRetry(BLUETOOTH_ON_RECOVERY_DELAY_MILLIS, attempt)
        log("Schedule Bluetooth recovery delayMs=$BLUETOOTH_ON_RECOVERY_DELAY_MILLIS")
    }

    private fun scheduleRetry(delayMillis: Long, attempt: Int) {
        mutableState.value = AncsConnectionState.WaitingToRetry(attempt, delayMillis)
        retryHandle = retryScheduler.schedule(delayMillis) {
            retryHandle = null
            connectNow()
        }
    }

    private fun cancelRetry() {
        retryHandle?.cancel()
        retryHandle = null
    }

    private fun resetFailureCycle() {
        consecutiveFailures = 0
        backoff.reset()
    }

    private fun hasConnectionIntent(): Boolean = when (mutableIntent.value) {
        is ConnectionIntent.Connecting,
        is ConnectionIntent.Active,
        -> true

        ConnectionIntent.Idle,
        ConnectionIntent.DisconnectedByUser,
        -> false
    }

    private fun currentAddress(): String? = when (val current = mutableIntent.value) {
        is ConnectionIntent.Connecting -> current.deviceAddress
        is ConnectionIntent.Active -> current.deviceAddress
        ConnectionIntent.Idle,
        ConnectionIntent.DisconnectedByUser,
        -> null
    }

    private fun log(message: String) {
        appendLog(AncsLogEntry(nowMillis(), sanitize(message)))
    }

    private fun appendLog(entry: AncsLogEntry) {
        mutableLogs.value = (mutableLogs.value + entry).takeLast(MAX_LOG_ENTRIES)
    }

    private fun sanitize(message: String): String = BLUETOOTH_ADDRESS.replace(message, "<device>")

    private companion object {
        const val MAX_LOG_ENTRIES = 200
        const val NOTIFICATION_EVENT_BUFFER = 128
        const val RESOLVED_EVENT_BUFFER = 64
        const val BLUETOOTH_ON_RECOVERY_DELAY_MILLIS = 1_000L

        /** 假死自愈的固定延迟：稍作停顿再重建，避免原地打转。 */
        const val STALL_RECOVERY_DELAY_MILLIS = 1_500L
        const val DEFAULT_MAX_CONSECUTIVE_FAILURES = 24
        /**
         * 暂停态低频探测间隔。此前为 5 分钟一次，导致 iPhone 在范围内却因连接短暂掉线而进入暂停态时，
         * 新短信/验证码最长要等 5 分钟才被同步（即「最新短信未同步 / 同步很慢」）。
         * 改为 30 秒一次轻量探测：设备回到范围内即可在 30 秒内自动恢复并收到最新通知，
         * 同时仍远低于高频风暴节奏（暂停态每次只尝试一次连接，不会雪崩）。
         */
        const val DEFAULT_PAUSED_PROBE_DELAY_MILLIS = 30_000L
        val BLUETOOTH_ADDRESS = Regex("(?i)\\b(?:[0-9a-f]{2}:){5}[0-9a-f]{2}\\b")
    }
}
