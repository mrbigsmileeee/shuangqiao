package com.shuangqiao.ancsdetector

import android.annotation.SuppressLint
import android.app.Application
import android.bluetooth.BluetoothManager
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.shuangqiao.ancsdetector.bluetooth.AncsConnectionState
import com.shuangqiao.ancsdetector.history.HistoryFilter
import com.shuangqiao.ancsdetector.history.HistoryRecord
import com.shuangqiao.ancsdetector.history.HistorySourceResolver
import com.shuangqiao.ancsdetector.service.ClipboardCopyState
import com.shuangqiao.ancsdetector.ui.OtpCardState
import com.shuangqiao.ancsdetector.ui.cardState
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val bluetoothManager = application.getSystemService(BluetoothManager::class.java)
    private val app = application as ShuangqiaoApp
    private val repository = app.connectionRepository
    private val historyRepository = app.historyRepository
    private val mutableSelectedFilter = MutableStateFlow(HistoryFilter.ALL)
    private val nowMillis = MutableStateFlow(System.currentTimeMillis())

    val state: StateFlow<AncsConnectionState> = repository.state
    val connectionState: StateFlow<String> = state
        .map { connectionState -> connectionState.label }
        .stateIn(viewModelScope, SharingStarted.Eagerly, state.value.label)
    val selectedFilter: StateFlow<HistoryFilter> = mutableSelectedFilter.asStateFlow()
    val historyRecords: StateFlow<List<HistoryRecord>> = combine(
        historyRepository.records,
        selectedFilter,
        ::filterRecords,
    ).stateIn(
        viewModelScope,
        SharingStarted.Eagerly,
        filterRecords(historyRepository.records.value, selectedFilter.value),
    )
    val latestOtp: StateFlow<HistoryRecord?> = historyRepository.records
        .map { records -> records.firstOrNull { it.otp != null } }
        .stateIn(
            viewModelScope,
            SharingStarted.Eagerly,
            historyRepository.records.value.firstOrNull { it.otp != null },
        )
    val clipboardState: StateFlow<ClipboardCopyState> = app.clipboardController.state
    val otpCardState: StateFlow<OtpCardState> = combine(
        latestOtp,
        clipboardState,
        nowMillis,
        ::cardState,
    ).stateIn(
        viewModelScope,
        SharingStarted.Eagerly,
        cardState(latestOtp.value, clipboardState.value, nowMillis.value),
    )

    init {
        viewModelScope.launch {
            while (isActive) {
                nowMillis.value = System.currentTimeMillis()
                delay(CARD_TICK_MILLIS)
            }
        }
    }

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

    fun setFilter(filter: HistoryFilter) {
        mutableSelectedFilter.value = filter
    }

    fun copyOtp(id: String): Boolean = historyRepository.copyOtp(id)

    fun abortConnection(message: String) = repository.abortConnection(message)

    fun onPermissionRequired() = repository.onPermissionRequired()

    fun disconnectByUser() = repository.disconnectByUser()

    private fun filterRecords(
        records: List<HistoryRecord>,
        filter: HistoryFilter,
    ): List<HistoryRecord> = records.filter { record ->
        when (filter) {
            HistoryFilter.ALL -> true
            HistoryFilter.OTP -> record.otp != null
            HistoryFilter.WECHAT -> record.appIdentifier == HistorySourceResolver.WECHAT_APP_IDENTIFIER
            HistoryFilter.QQ -> record.appIdentifier == HistorySourceResolver.QQ_APP_IDENTIFIER
        }
    }

    private companion object {
        const val CARD_TICK_MILLIS = 1_000L
    }
}