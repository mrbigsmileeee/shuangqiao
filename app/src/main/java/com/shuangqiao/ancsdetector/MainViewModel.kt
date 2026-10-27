package com.shuangqiao.ancsdetector

import android.annotation.SuppressLint
import android.app.Application
import android.bluetooth.BluetoothManager
import androidx.lifecycle.AndroidViewModel
import com.shuangqiao.ancsdetector.bluetooth.AncsConnectionState
import com.shuangqiao.ancsdetector.bluetooth.AncsLogEntry
import kotlinx.coroutines.flow.StateFlow

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val bluetoothManager = application.getSystemService(BluetoothManager::class.java)
    private val repository = (application as ShuangqiaoApp).connectionRepository

    val state: StateFlow<AncsConnectionState> = repository.state
    val logs: StateFlow<List<AncsLogEntry>> = repository.logs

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
    fun prepareConnection(address: String): Result<Unit> = runCatching {
        val stillBonded = bluetoothManager?.adapter?.bondedDevices
            ?.any { it.address == address } == true
        check(stillBonded) { "Selected device is no longer bonded" }
        repository.prepareConnection(address)
    }

    fun abortConnection(message: String) = repository.abortConnection(message)

    fun onPermissionRequired() = repository.onPermissionRequired()

    fun disconnectByUser() = repository.disconnectByUser()
}
