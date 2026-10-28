package com.shuangqiao.ancsdetector.bluetooth

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.shuangqiao.ancsdetector.ancs.AncsUuids
import com.shuangqiao.ancsdetector.ancs.NotificationSourceEvent
import com.shuangqiao.ancsdetector.ancs.NotificationSourceParser
import com.shuangqiao.ancsdetector.ancs.ResolvedAncsNotification
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

@SuppressLint("MissingPermission")
class AncsGattClient(context: Context) : AncsTransport {
    private val appContext = context.applicationContext
    private val bluetoothManager = appContext.getSystemService(BluetoothManager::class.java)
    private val mutableState = MutableStateFlow<AncsConnectionState>(AncsConnectionState.Idle)
    private val mutableLogs = MutableStateFlow<List<AncsLogEntry>>(emptyList())

    val state: StateFlow<AncsConnectionState> = mutableState.asStateFlow()
    val logs: StateFlow<List<AncsLogEntry>> = mutableLogs.asStateFlow()

    private var eventListener: (AncsTransportEvent) -> Unit = {}
    @Volatile
    private var activeGatt: BluetoothGatt? = null
    private var subscriptionPlan: AncsSubscriptionPlan? = null
    private var notificationSource: BluetoothGattCharacteristic? = null
    private var dataSource: BluetoothGattCharacteristic? = null
    @Volatile
    private var controlPoint: BluetoothGattCharacteristic? = null

    /**
     * Pending Control Point write callback; only one write is in flight at a time. Accessed from the
     * Binder (GATT) thread and the serialized fetcher thread, so it is volatile and all read/clear/
     * execute operations are funnelled through [dispatchControlPointWriteResult] on [fetcherHandler]
     * (issue #3).
     */
    @Volatile
    private var pendingWriteCallback: ControlPointWriteCallback? = null

    /**
     * All fetcher interactions are serialized onto [fetcherHandler]'s thread (main looper) to avoid
     * racing with the Binder thread that delivers GATT callbacks.
     */
    private val fetcherHandler = Handler(Looper.getMainLooper())
    private val attributeFetcher = AncsAttributeFetcher(
        sender = ControlPointSender { command, callback -> writeControlPoint(command, callback) },
        timeoutScheduler = HandlerTimeoutScheduler(fetcherHandler),
        onResolved = { resolved -> emitResolved(resolved) },
        onSessionRebuildNeeded = { fetcherHandler.post { rebuildSession() } },
    )

    override fun setEventListener(listener: (AncsTransportEvent) -> Unit) {
        eventListener = listener
    }

    override fun connect(deviceAddress: String): Result<Unit> = runCatching {
        val device = bluetoothManager?.adapter?.bondedDevices
            ?.firstOrNull { it.address == deviceAddress }
            ?: error("Selected device is no longer bonded")
        connect(device)
    }

    fun connect(device: BluetoothDevice) {
        closeActiveGatt()
        transition(AncsConnectionState.Connecting)
        log("Connecting to selected paired device")
        activeGatt = device.connectGatt(
            appContext,
            false,
            callback,
            BluetoothDevice.TRANSPORT_LE,
        )
    }

    fun disconnect() {
        closeActiveGatt()
        transition(AncsConnectionState.Disconnected("requested by user"))
        log("Disconnected by user")
    }

    override fun close() {
        closeActiveGatt()
    }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (!isActive(gatt)) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                fail(gatt, "GATT connection status $status")
                return
            }

            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    transition(AncsConnectionState.DiscoveringServices)
                    log("Connected; discovering services")
                    if (!gatt.discoverServices()) {
                        fail(gatt, "Could not start service discovery")
                    }
                }

                BluetoothProfile.STATE_DISCONNECTED -> {
                    close(gatt)
                    transition(AncsConnectionState.Disconnected("remote device closed"))
                    log("Remote device disconnected")
                }
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (!isActive(gatt)) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                fail(gatt, "Service discovery status $status")
                return
            }

            val service = gatt.getService(AncsUuids.SERVICE)
            if (service == null) {
                fail(gatt, "ANCS service not found")
                return
            }

            notificationSource = service.getCharacteristic(AncsUuids.NOTIFICATION_SOURCE)
            dataSource = service.getCharacteristic(AncsUuids.DATA_SOURCE)
            controlPoint = service.getCharacteristic(AncsUuids.CONTROL_POINT)
            if (notificationSource == null || dataSource == null || controlPoint == null) {
                fail(gatt, "ANCS characteristics are incomplete")
                return
            }
            // The Control Point must be writable *with response* (PROPERTY_WRITE) before we declare
            // Ready: the request state machine depends on the onCharacteristicWrite() acknowledgement
            // callback, which is only delivered for write-with-response. Accepting
            // WRITE_NO_RESPONSE would leave in-flight requests waiting for a callback that never
            // comes (issue #5).
            val cpProps = controlPoint!!.properties
            val writableWithResponse = cpProps and BluetoothGattCharacteristic.PROPERTY_WRITE != 0
            if (!writableWithResponse) {
                fail(gatt, "ANCS Control Point is not writable with response")
                return
            }

            subscriptionPlan = AncsSubscriptionPlan()
            transition(AncsConnectionState.Subscribing)
            log("ANCS discovered; subscribing to characteristics")
            subscribeCurrent(gatt)
        }

        override fun onDescriptorWrite(
            gatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int,
        ) {
            if (!isActive(gatt)) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                fail(gatt, "CCCD write status $status for ${descriptor.characteristic.uuid}")
                return
            }

            val next = runCatching {
                subscriptionPlan?.advanceAfter(descriptor.characteristic.uuid)
            }.getOrElse {
                fail(gatt, it.message ?: "Unexpected CCCD callback")
                return
            }

            if (next == null) {
                transition(AncsConnectionState.Ready)
                fetcherHandler.post { attributeFetcher.setReady(true) }
                log("ANCS subscriptions ready")
            } else {
                subscribeCurrent(gatt)
            }
        }

        @Deprecated("Deprecated in Android 13")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
        ) {
            handleCharacteristicChanged(gatt, characteristic.uuid, characteristic.value ?: return)
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            handleCharacteristicChanged(gatt, characteristic.uuid, value)
        }

        @Deprecated("Deprecated in Android 13")
        @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION")
        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            handleControlPointWrite(gatt, characteristic, status)
        }
    }

    private fun handleControlPointWrite(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        status: Int,
    ) {
        if (!isActive(gatt)) return
        if (characteristic.uuid != AncsUuids.CONTROL_POINT) return
        // Hand the entire callback bookkeeping to the serialized fetcher thread (issue #3): the read,
        // clear, and invocation of the pending callback all happen on fetcherHandler, so no Binder
        // thread races a writeControlPoint running on that thread.
        val success = status == BluetoothGatt.GATT_SUCCESS
        fetcherHandler.post { dispatchControlPointWriteResult(success) }
    }

    private fun dispatchControlPointWriteResult(success: Boolean) {
        val callback = pendingWriteCallback
        pendingWriteCallback = null
        callback?.onComplete(success)
    }

    private fun subscribeCurrent(gatt: BluetoothGatt) {
        val uuid = subscriptionPlan?.current()
        val characteristic = when (uuid) {
            AncsUuids.NOTIFICATION_SOURCE -> notificationSource
            AncsUuids.DATA_SOURCE -> dataSource
            else -> null
        }
        if (characteristic == null) {
            fail(gatt, "Missing characteristic for subscription $uuid")
            return
        }
        if (!gatt.setCharacteristicNotification(characteristic, true)) {
            fail(gatt, "Could not enable local notification for $uuid")
            return
        }

        val descriptor = characteristic.getDescriptor(AncsUuids.CLIENT_CHARACTERISTIC_CONFIGURATION)
        if (descriptor == null) {
            fail(gatt, "CCCD not found for $uuid")
            return
        }
        if (!writeEnableNotificationDescriptor(gatt, descriptor)) {
            fail(gatt, "Could not start CCCD write for $uuid")
        }
    }

    private fun writeEnableNotificationDescriptor(
        gatt: BluetoothGatt,
        descriptor: BluetoothGattDescriptor,
    ): Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        gatt.writeDescriptor(
            descriptor,
            BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE,
        ) == BluetoothStatusCodes.SUCCESS
    } else {
        @Suppress("DEPRECATION")
        descriptor.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
        @Suppress("DEPRECATION")
        gatt.writeDescriptor(descriptor)
    }

    private fun handleCharacteristicChanged(
        gatt: BluetoothGatt,
        characteristicUuid: java.util.UUID,
        value: ByteArray,
    ) {
        if (!isActive(gatt)) return
        when (characteristicUuid) {
            AncsUuids.NOTIFICATION_SOURCE -> handleNotificationSource(value)
            AncsUuids.DATA_SOURCE -> fetcherHandler.post { attributeFetcher.onDataSourceFragment(value) }
        }
    }

    private fun handleNotificationSource(value: ByteArray) {
        NotificationSourceParser.parse(value)
            .onSuccess { event ->
                eventListener(AncsTransportEvent.NotificationReceived(event))
                log(
                    "Notification event=${event.eventId} flags=${event.eventFlags} " +
                        "category=${event.categoryId} count=${event.categoryCount} " +
                        "uid=${event.notificationUid}",
                )
                // Feed every Added/Modified/Removed event to the attribute fetcher. It decides what
                // to fetch, void, or skip based on the P1 contract.
                fetcherHandler.post { attributeFetcher.onNotification(event) }
            }
            .onFailure { error -> log("Ignored malformed Notification Source packet: ${error.message}") }
    }

    private fun isActive(gatt: BluetoothGatt): Boolean = activeGatt === gatt

    private fun fail(gatt: BluetoothGatt, message: String) {
        transition(AncsConnectionState.Failed(message))
        log(message)
        close(gatt)
    }

    private fun close(gatt: BluetoothGatt) {
        if (activeGatt === gatt) activeGatt = null
        clearCharacteristics()
        gatt.close()
        fetcherHandler.post { attributeFetcher.setReady(false) }
    }

    private fun closeActiveGatt() {
        activeGatt?.let { gatt ->
            activeGatt = null
            gatt.disconnect()
            gatt.close()
        }
        clearCharacteristics()
        fetcherHandler.post { attributeFetcher.setReady(false) }
    }

    private fun clearCharacteristics() {
        subscriptionPlan = null
        notificationSource = null
        dataSource = null
        controlPoint = null
        // Drop any pending Control Point write callback so a stale callback from a closed GATT cannot
        // block the next session's write (issue #3).
        pendingWriteCallback = null
    }

    private fun writeControlPoint(command: ByteArray, callback: ControlPointWriteCallback): Unit {
        val gatt = activeGatt
        val cp = controlPoint
        if (gatt == null || cp == null) {
            callback.onComplete(false)
            return
        }
        if (pendingWriteCallback != null) {
            // A previous write has not completed; refuse to overlap.
            callback.onComplete(false)
            return
        }
        pendingWriteCallback = callback
        val accepted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeCharacteristic(
                cp,
                command,
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT,
            ) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            cp.setValue(command)
            @Suppress("DEPRECATION")
            gatt.writeCharacteristic(cp)
        }
        if (!accepted) {
            pendingWriteCallback = null
            callback.onComplete(false)
        }
        // Success path: wait for onCharacteristicWrite to deliver the result.
    }

    /**
     * Triggered by the fetcher when the session must be rebuilt (e.g. an in-flight timeout, a
     * persistent Control Point write failure, or an unrecoverable Data Source error). Tearing the
     * GATT down is not enough on its own: the repository only schedules a reconnect on a terminal
     * [AncsConnectionState.Failed]/[AncsConnectionState.Disconnected] transition, so without an
     * explicit Failed the app could hang in a fake Ready state forever (issue #1). Emitting Failed
     * lets the repository's backoff retry re-establish the link and call setReady(true) again with a
     * fresh session id.
     */
    private fun rebuildSession() {
        closeActiveGatt()
        transition(AncsConnectionState.Failed("ANCS session rebuild requested"))
    }

    private fun emitResolved(resolved: ResolvedAncsNotification) {
        eventListener(AncsTransportEvent.NotificationAttributesResolved(resolved))
    }

    private fun transition(state: AncsConnectionState) {
        mutableState.value = state
        eventListener(AncsTransportEvent.StateChanged(state))
    }

    private fun log(message: String) {
        val entry = AncsLogEntry(System.currentTimeMillis(), message)
        mutableLogs.value = (mutableLogs.value + entry).takeLast(MAX_LOG_ENTRIES)
        eventListener(AncsTransportEvent.Log(entry))
    }

    private companion object {
        const val MAX_LOG_ENTRIES = 200
    }
}
