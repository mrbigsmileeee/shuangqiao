package com.shuangqiao.ancsdetector

import android.annotation.SuppressLint
import android.app.Application
import android.bluetooth.BluetoothManager
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.shuangqiao.ancsdetector.bluetooth.AncsConnectionState
import com.shuangqiao.ancsdetector.device.SavedDevice
import com.shuangqiao.ancsdetector.history.HistoryFilter
import com.shuangqiao.ancsdetector.history.HistoryRecord
import com.shuangqiao.ancsdetector.history.HistorySourceResolver
import com.shuangqiao.ancsdetector.onboarding.BluetoothPermissionDisposition
import com.shuangqiao.ancsdetector.onboarding.OnboardingInputs
import com.shuangqiao.ancsdetector.onboarding.OnboardingStep
import com.shuangqiao.ancsdetector.service.ClipboardCopyState
import com.shuangqiao.ancsdetector.startup.BondedDeviceSnapshot
import com.shuangqiao.ancsdetector.startup.DeviceSetupState
import com.shuangqiao.ancsdetector.startup.StartupAction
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
    private val lastDeviceStore = app.lastDeviceStore
    private val startupCoordinator = app.startupCoordinator
    private val onboardingCoordinator = app.onboardingCoordinator
    private val mutableSelectedFilter = MutableStateFlow(HistoryFilter.ALL)
    private val mutableDeviceSetupState = MutableStateFlow<DeviceSetupState>(
        lastDeviceStore.read()?.let(DeviceSetupState::Configured) ?: DeviceSetupState.Unconfigured,
    )
    private val nowMillis = MutableStateFlow(System.currentTimeMillis())

    val state: StateFlow<AncsConnectionState> = repository.state
    val deviceSetupState: StateFlow<DeviceSetupState> = mutableDeviceSetupState.asStateFlow()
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
                name = device.name?.trim().orEmpty(),
                address = device.address,
            )
        }
        .sortedWith(compareBy(BondedDeviceItem::name, BondedDeviceItem::address))

    fun resolveOnboardingStep(permission: BluetoothPermissionDisposition): OnboardingStep {
        val permissionGranted = permission == BluetoothPermissionDisposition.Granted
        val enabled = permissionGranted && isBluetoothEnabled
        val devices = if (enabled) bondedDevices() else emptyList()
        return onboardingCoordinator.resolve(
            OnboardingInputs(
                setupState = mutableDeviceSetupState.value,
                bluetoothAdapterPresent = hasBluetoothAdapter,
                bluetoothPermission = permission,
                bluetoothEnabled = enabled,
                bondedDevices = devices,
            ),
        )
    }
    fun resolveStartupAction(hasBluetoothPermission: Boolean): StartupAction {
        val savedDevice = lastDeviceStore.read()
        val existingSetupState = mutableDeviceSetupState.value
        if (savedDevice == null && existingSetupState is DeviceSetupState.NeedsRepair) {
            return StartupAction.ShowNeedsRepair(existingSetupState.staleDevice)
        }
        val snapshots = if (hasBluetoothPermission) {
            bondedDevices().map { item ->
                BondedDeviceSnapshot(address = item.address, label = item.name)
            }
        } else {
            emptyList()
        }
        val action = startupCoordinator.resolve(
            savedDevice = savedDevice,
            bondedDevices = snapshots,
            hasBluetoothPermission = hasBluetoothPermission,
            isBluetoothEnabled = hasBluetoothPermission && isBluetoothEnabled,
            connectionIntent = repository.intent.value,
            connectionState = repository.state.value,
        )

        when (action) {
            StartupAction.ShowSetup -> mutableDeviceSetupState.value = DeviceSetupState.Unconfigured
            is StartupAction.RestoreAndConnect -> {
                lastDeviceStore.save(action.device)
                mutableDeviceSetupState.value = DeviceSetupState.Configured(action.device)
            }
            is StartupAction.ShowNeedsRepair -> {
                lastDeviceStore.clear()
                mutableDeviceSetupState.value = DeviceSetupState.NeedsRepair(action.stale)
            }
            StartupAction.RequestBluetoothPermission,
            StartupAction.RequestBluetoothEnable,
            StartupAction.NoOp,
            -> Unit
        }
        return action
    }

    @SuppressLint("MissingPermission")
    fun rememberAndPrepareConnection(item: BondedDeviceItem): Result<Unit> = runCatching {
        val current = requireBondedDevice(item.address)
        val saved = SavedDevice(address = current.address, label = current.name.takeIf(String::isNotBlank))
        lastDeviceStore.save(saved)
        mutableDeviceSetupState.value = DeviceSetupState.Configured(saved)
        repository.prepareConnection(saved.address)
    }

    @SuppressLint("MissingPermission")
    fun prepareRememberedConnection(device: SavedDevice): Result<Unit> = runCatching {
        val current = requireBondedDevice(device.address)
        val refreshed = SavedDevice(address = current.address, label = current.name.takeIf(String::isNotBlank))
        lastDeviceStore.save(refreshed)
        mutableDeviceSetupState.value = DeviceSetupState.Configured(refreshed)
        repository.prepareConnection(refreshed.address)
    }

    fun retryConfiguredConnection(): Result<Unit> {
        val configured = mutableDeviceSetupState.value as? DeviceSetupState.Configured
            ?: return Result.failure(IllegalStateException("No configured device"))
        return prepareRememberedConnection(configured.device)
    }

    fun retryAfterPause() = repository.retryAfterPause()

    fun clearRememberedDeviceForRepair() {
        lastDeviceStore.clear()
        mutableDeviceSetupState.value = DeviceSetupState.Unconfigured
    }

    fun setFilter(filter: HistoryFilter) {
        mutableSelectedFilter.value = filter
    }

    fun copyOtp(id: String): Boolean = historyRepository.copyOtp(id)

    fun abortConnection(message: String) = repository.abortConnection(message)

    fun onPermissionRequired() = repository.onPermissionRequired()

    fun disconnectByUser() = repository.disconnectByUser()

    @SuppressLint("MissingPermission")
    private fun requireBondedDevice(address: String): BondedDeviceItem = bondedDevices()
        .firstOrNull { it.address.equals(address, ignoreCase = true) }
        ?: error("Selected device is no longer bonded")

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
