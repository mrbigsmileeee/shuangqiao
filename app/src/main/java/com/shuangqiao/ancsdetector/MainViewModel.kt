package com.shuangqiao.ancsdetector

import android.annotation.SuppressLint
import android.app.Application
import android.bluetooth.BluetoothManager
import androidx.lifecycle.AndroidViewModel
import com.shuangqiao.ancsdetector.bluetooth.AncsConnectionState
import com.shuangqiao.ancsdetector.bluetooth.AncsGattClient
import com.shuangqiao.ancsdetector.bluetooth.AncsLogEntry
import kotlinx.coroutines.flow.StateFlow

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val bluetoothManager = application.getSystemService(BluetoothManager::class.java)
    private val client = AncsGattClient(application)

    val state: StateFlow<AncsConnectionState> = client.state
    val logs: StateFlow<List<AncsLogEntry>> = client.logs

    val hasBluetoothAdapter: Boolean
        get() = bluetoothManager?.adapter != null

    @get:SuppressLint("MissingPermission")
    val isBluetoothEnabled: Boolean
        get() = bluetoothManager?.adapter?.isEnabled == true

    @SuppressLint("MissingPermission")
    fun bondedDevices(): List<BondedDeviceItem> = bluetoothManager?.adapter?.bondedDevices
        .orEmpty()
        .map { device ->
            BondedDeviceItem(
                name = device.name?.takeIf { it.isNotBlank() } ?: "Unnamed device",
                address = device.address,
            )
        }
        .sortedWith(compareBy(BondedDeviceItem::name, BondedDeviceItem::address))

    @SuppressLint("MissingPermission")
    fun connect(address: String): Result<Unit> = runCatching {
        val device = bluetoothManager?.adapter?.bondedDevices
            ?.firstOrNull { it.address == address }
            ?: error("Selected device is no longer bonded")
        client.connect(device)
    }

    fun disconnect() = client.disconnect()

    override fun onCleared() {
        client.disconnect()
        super.onCleared()
    }
}
