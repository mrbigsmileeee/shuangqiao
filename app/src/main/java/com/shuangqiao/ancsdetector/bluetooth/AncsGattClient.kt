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
import com.shuangqiao.ancsdetector.ancs.AncsUuids
import com.shuangqiao.ancsdetector.ancs.NotificationSourceParser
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
    private var activeGatt: BluetoothGatt? = null
    private var subscriptionPlan: AncsSubscriptionPlan? = null
    private var notificationSource: BluetoothGattCharacteristic? = null
    private var dataSource: BluetoothGattCharacteristic? = null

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
            val controlPoint = service.getCharacteristic(AncsUuids.CONTROL_POINT)
            if (notificationSource == null || dataSource == null || controlPoint == null) {
                fail(gatt, "ANCS characteristics are incomplete")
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
        if (!isActive(gatt) || characteristicUuid != AncsUuids.NOTIFICATION_SOURCE) return
        NotificationSourceParser.parse(value)
            .onSuccess { event ->
                eventListener(AncsTransportEvent.NotificationReceived(event))
                log(
                    "Notification event=${event.eventId} flags=${event.eventFlags} " +
                        "category=${event.categoryId} count=${event.categoryCount} " +
                        "uid=${event.notificationUid}",
                )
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
    }

    private fun closeActiveGatt() {
        activeGatt?.let { gatt ->
            activeGatt = null
            gatt.disconnect()
            gatt.close()
        }
        clearCharacteristics()
    }

    private fun clearCharacteristics() {
        subscriptionPlan = null
        notificationSource = null
        dataSource = null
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
