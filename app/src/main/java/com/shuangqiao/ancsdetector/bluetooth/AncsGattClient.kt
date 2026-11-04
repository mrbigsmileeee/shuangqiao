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
import com.shuangqiao.ancsdetector.selfcheck.ConnectionSelfCheck
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Result of deciding what to do after an ANCS CCCD descriptor write. Kept as a testable pure
 * function ([classifyDescriptorWrite]) so the GATT callback only dispatches side effects.
 */
internal sealed class DescriptorWriteOutcome {
    data object ContinueSubscribing : DescriptorWriteOutcome()
    data object GenericFailure : DescriptorWriteOutcome()
    data object PairingFailed : DescriptorWriteOutcome()
    data object Ready : DescriptorWriteOutcome()
}

/** GATT_CONN_TERMINATE_PEER_USER — peer (the iPhone) terminated the link. */
private const val GATT_CONN_TERMINATE_PEER_USER = 19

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

    /** Set when the link reaches Ready; used to attribute a later peer-terminated disconnect. */
    @Volatile
    private var lastReadyTimeMillis: Long? = null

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
        lastReadyTimeMillis = null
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
                val reason = gattStatusText(status)
                // A peer-initiated termination (status 19) shortly after Ready is the iPhone
                // dropping an unencrypted/non-bonded LE link. Surface it as a pairing failure
                // instead of looping through the normal reconnect path.
                if (isPeerTerminatedPairingFailure(status, lastReadyTimeMillis)) {
                    pairingFailed(gatt, "Link terminated by iPhone (status $status=${gattStatusText(status)}) — LE bonding/encryption failed")
                    return
                }
                // 记录断线原因码（0x08=超时 / 0x3e=建立失败 等），便于日后诊断链路抖动。
                // 不打印任何验证码或通知正文。
                fail(gatt, "BLE link down status=$status ($reason)")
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
                    transition(AncsConnectionState.Disconnected("remote device closed", statusCode = status))
                    log("Remote device disconnected status=$status (${gattStatusText(status)})")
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

            val subscriptionComplete = subscriptionPlan?.isCurrentLast() ?: true
            when (classifyDescriptorWrite(status, subscriptionComplete, gatt.device.bondState)) {
                DescriptorWriteOutcome.GenericFailure -> {
                    fail(gatt, "CCCD write status $status for ${descriptor.characteristic.uuid}")
                }

                DescriptorWriteOutcome.PairingFailed -> {
                    pairingFailed(
                        gatt,
                        "ANCS requires an encrypted LE link; bonding/encryption failed (CCCD status $status)",
                    )
                }

                DescriptorWriteOutcome.ContinueSubscribing -> {
                    runCatching { subscriptionPlan?.advanceAfter(descriptor.characteristic.uuid) }
                        .onFailure { fail(gatt, it.message ?: "Unexpected CCCD callback"); return }
                    subscribeCurrent(gatt)
                }

                DescriptorWriteOutcome.Ready -> {
                    runCatching { subscriptionPlan?.advanceAfter(descriptor.characteristic.uuid) }
                        .onFailure { fail(gatt, it.message ?: "Unexpected CCCD callback"); return }
                    // Only declare Ready once the subscription is complete AND the device is actually
                    // LE-bonded. Without a verified bond the iPhone will terminate the link and no
                    // ANCS events ever arrive, so do not falsely report 已连接.
                    lastReadyTimeMillis = System.currentTimeMillis()
                    transition(AncsConnectionState.Ready)
                    fetcherHandler.post { attributeFetcher.setReady(true) }
                    log("ANCS subscriptions ready")
                }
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

    private fun pairingFailed(gatt: BluetoothGatt, message: String) {
        transition(AncsConnectionState.PairingFailed)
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

    companion object {
        const val MAX_LOG_ENTRIES = 200

        /**
         * 将底层 HCI/GATT 断线/连接原因码翻译成可读文本，便于日志与诊断。
         * 覆盖本次抖动最常见的原因：0x08 监督超时、0x3e 建立失败、0x13 对端掐断、0x16 本地断开。
         * 不承载任何验证码或通知正文。
         */
        internal fun gattStatusText(status: Int): String = when (status) {
            BluetoothGatt.GATT_SUCCESS -> "GATT_SUCCESS"
            GATT_CONN_TERMINATE_PEER_USER -> "PEER_USER_TERMINATE(0x13)"
            0x08 -> "CONNECTION_TIMEOUT(0x08)"
            0x3e -> "CONNECTION_FAILED_ESTABLISHMENT(0x3e)"
            0x16 -> "LOCAL_HOST_TERMINATED(0x16)"
            BluetoothGatt.GATT_INSUFFICIENT_AUTHENTICATION -> "INSUFFICIENT_AUTHENTICATION(0x05)"
            BluetoothGatt.GATT_INSUFFICIENT_ENCRYPTION -> "INSUFFICIENT_ENCRYPTION(0x0F)"
            133 -> "GATT_ERROR(133)"
            else -> "0x%02X".format(status)
        }

        /**
         * Pure decision for an ANCS CCCD write result. Surfaces [DescriptorWriteOutcome.PairingFailed]
         * when iOS rejects the write due to a missing encrypted LE link (status 5 / 15), or when the
         * subscription completes but the device is not actually bonded. Tested directly in
         * [AncsGattClientTest].
         */
        internal fun classifyDescriptorWrite(
            status: Int,
            subscriptionComplete: Boolean,
            bondState: Int,
        ): DescriptorWriteOutcome = when {
            status != BluetoothGatt.GATT_SUCCESS -> when (status) {
                BluetoothGatt.GATT_INSUFFICIENT_ENCRYPTION,
                BluetoothGatt.GATT_INSUFFICIENT_AUTHENTICATION,
                -> DescriptorWriteOutcome.PairingFailed
                else -> DescriptorWriteOutcome.GenericFailure
            }

            !subscriptionComplete -> DescriptorWriteOutcome.ContinueSubscribing
            bondState == BluetoothDevice.BOND_BONDED -> DescriptorWriteOutcome.Ready
            else -> DescriptorWriteOutcome.PairingFailed
        }

        /**
         * A peer-initiated disconnect (GATT status 19) within
         * [ConnectionSelfCheck.PEER_USER_WINDOW_MILLIS] of the last Ready is the iPhone dropping an
         * unencrypted / non-bonded LE link — i.e. a pairing failure, not a transient dropout.
         */
        internal fun isPeerTerminatedPairingFailure(gattStatus: Int, lastReadyTimeMillis: Long?): Boolean {
            if (gattStatus != GATT_CONN_TERMINATE_PEER_USER) return false
            val ready = lastReadyTimeMillis ?: return false
            return System.currentTimeMillis() - ready <= ConnectionSelfCheck.PEER_USER_WINDOW_MILLIS
        }
    }
}
