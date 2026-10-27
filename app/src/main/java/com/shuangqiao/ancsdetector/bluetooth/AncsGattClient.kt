package com.shuangqiao.ancsdetector.bluetooth

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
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
class AncsGattClient(context: Context) {
    private val appContext = context.applicationContext
    private val mutableState = MutableStateFlow<AncsConnectionState>(AncsConnectionState.Idle)
    private val mutableLogs = MutableStateFlow<List<AncsLogEntry>>(emptyList())

    val state: StateFlow<AncsConnectionState> = mutableState.asStateFlow()
    val logs: StateFlow<List<AncsLogEntry>> = mutableLogs.asStateFlow()

    private var activeGatt: BluetoothGatt? = null
    private var subscriptionPlan: AncsSubscriptionPlan? = null
    private var notificationSource: BluetoothGattCharacteristic? = null
    private var dataSource: BluetoothGattCharacteristic? = null

    fun connect(device: BluetoothDevice) {
        closeActiveGatt()
        mutableState.value = AncsConnectionState.Connecting
        log("Connecting to ${device.address}")
        activeGatt = device.connectGatt(
            appContext,
            false,
            callback,
            BluetoothDevice.TRANSPORT_LE,
        )
    }

    fun disconnect() {
        val gatt = activeGatt
        activeGatt = null
        subscriptionPlan = null
        notificationSource = null
        dataSource = null
        if (gatt != null) {
            gatt.disconnect()
            gatt.close()
        }
        mutableState.value = AncsConnectionState.Disconnected("requested by user")
        log("Disconnected by user")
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
                    mutableState.value = AncsConnectionState.DiscoveringServices
                    log("Connected; discovering services")
                    if (!gatt.discoverServices()) {
                        fail(gatt, "Could not start service discovery")
                    }
                }

                BluetoothProfile.STATE_DISCONNECTED -> {
                    close(gatt)
                    mutableState.value = AncsConnectionState.Disconnected("remote device closed")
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
            mutableState.value = AncsConnectionState.Subscribing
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
                mutableState.value = AncsConnectionState.Ready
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
        mutableState.value = AncsConnectionState.Failed(message)
        log(message)
        close(gatt)
    }

    private fun close(gatt: BluetoothGatt) {
        if (activeGatt === gatt) activeGatt = null
        subscriptionPlan = null
        notificationSource = null
        dataSource = null
        gatt.close()
    }

    private fun closeActiveGatt() {
        activeGatt?.let { gatt ->
            activeGatt = null
            gatt.disconnect()
            gatt.close()
        }
        subscriptionPlan = null
        notificationSource = null
        dataSource = null
    }

    private fun log(message: String) {
        mutableLogs.value = (mutableLogs.value + AncsLogEntry(System.currentTimeMillis(), message))
            .takeLast(MAX_LOG_ENTRIES)
    }

    private companion object {
        const val MAX_LOG_ENTRIES = 200
    }
}
