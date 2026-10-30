package com.shuangqiao.ancsdetector.onboarding

import com.shuangqiao.ancsdetector.BondedDeviceItem
import com.shuangqiao.ancsdetector.startup.DeviceSetupState

sealed interface OnboardingStep {
    data object NotRequired : OnboardingStep
    data object BluetoothUnavailable : OnboardingStep
    data object GrantBluetoothPermission : OnboardingStep
    data object BluetoothPermissionPermanentlyDenied : OnboardingStep
    data object EnableBluetooth : OnboardingStep
    data object PairIphoneInSystemSettings : OnboardingStep
    data class SelectIphoneDevice(val candidates: List<BondedDeviceItem>) : OnboardingStep
}

data class OnboardingInputs(
    val setupState: DeviceSetupState,
    val bluetoothAdapterPresent: Boolean,
    val bluetoothPermission: BluetoothPermissionDisposition,
    val bluetoothEnabled: Boolean,
    val bondedDevices: List<BondedDeviceItem>,
)

class OnboardingCoordinator {
    fun resolve(inputs: OnboardingInputs): OnboardingStep = when {
        !inputs.bluetoothAdapterPresent -> OnboardingStep.BluetoothUnavailable
        inputs.setupState !is DeviceSetupState.Unconfigured -> OnboardingStep.NotRequired
        inputs.bluetoothPermission == BluetoothPermissionDisposition.MustOpenSettings ->
            OnboardingStep.BluetoothPermissionPermanentlyDenied
        inputs.bluetoothPermission == BluetoothPermissionDisposition.CanRequest ->
            OnboardingStep.GrantBluetoothPermission
        !inputs.bluetoothEnabled -> OnboardingStep.EnableBluetooth
        inputs.bondedDevices.isEmpty() -> OnboardingStep.PairIphoneInSystemSettings
        else -> OnboardingStep.SelectIphoneDevice(inputs.bondedDevices)
    }
}
