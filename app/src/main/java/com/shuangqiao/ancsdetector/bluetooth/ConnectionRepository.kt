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

    init {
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
            is AncsTransportEvent.NotificationReceived -> mutableNotificationEvents.tryEmit(event.event)
            is AncsTransportEvent.NotificationAttributesResolved ->
                mutableResolvedNotifications.tryEmit(event.data)
            is AncsTransportEvent.StateChanged -> onTransportStateChanged(event.state)
        }
    }

    private fun onTransportStateChanged(newState: AncsConnectionState) {
        when (newState) {
            AncsConnectionState.Ready -> {
                cancelRetry()
                resetFailureCycle()
                connectionAttemptStarted = true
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
        if (mutableState.value == AncsConnectionState.ReconnectPaused) return

        connectionAttemptStarted = false
        consecutiveFailures += 1
        if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
            mutableState.value = AncsConnectionState.ReconnectPaused
            log("Reconnect paused reason=$reason failures=$consecutiveFailures")
            return
        }

        val delayMillis = backoff.nextDelayMillis()
        scheduleRetry(delayMillis, backoff.attempt)
        log("Schedule retry reason=$reason attempt=${backoff.attempt} delayMs=$delayMillis")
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
        const val NOTIFICATION_EVENT_BUFFER = 64
        const val RESOLVED_EVENT_BUFFER = 16
        const val BLUETOOTH_ON_RECOVERY_DELAY_MILLIS = 1_000L
        const val MAX_CONSECUTIVE_FAILURES = 24
        val BLUETOOTH_ADDRESS = Regex("(?i)\\b(?:[0-9a-f]{2}:){5}[0-9a-f]{2}\\b")
    }
}
