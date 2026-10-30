package com.shuangqiao.ancsdetector.onboarding

import com.shuangqiao.ancsdetector.BondedDeviceItem
import com.shuangqiao.ancsdetector.device.SavedDevice
import com.shuangqiao.ancsdetector.startup.DeviceSetupState
import org.junit.Assert.assertEquals
import org.junit.Test

class OnboardingCoordinatorTest {
    private val coordinator = OnboardingCoordinator()
    private val iphone = BondedDeviceItem("iPhone", "AA:BB:CC:DD:EE:FF")
    private val headset = BondedDeviceItem("Headset", "11:22:33:44:55:66")

    @Test fun `unconfigured requestable permission asks for permission`() = assertEquals(
        OnboardingStep.GrantBluetoothPermission,
        resolve(permission = BluetoothPermissionDisposition.CanRequest),
    )

    @Test fun `unconfigured permanently denied permission opens settings`() = assertEquals(
        OnboardingStep.BluetoothPermissionPermanentlyDenied,
        resolve(permission = BluetoothPermissionDisposition.MustOpenSettings),
    )

    @Test fun `granted permission with disabled Bluetooth asks to enable`() = assertEquals(
        OnboardingStep.EnableBluetooth,
        resolve(bluetoothEnabled = false),
    )

    @Test fun `granting permission advances to Bluetooth state`() = assertEquals(
        OnboardingStep.EnableBluetooth,
        resolve(permission = BluetoothPermissionDisposition.Granted, bluetoothEnabled = false),
    )

    @Test fun `empty bonded list asks for system pairing`() = assertEquals(
        OnboardingStep.PairIphoneInSystemSettings,
        resolve(devices = emptyList()),
    )

    @Test fun `all bonded candidates are preserved for user selection`() = assertEquals(
        OnboardingStep.SelectIphoneDevice(listOf(iphone, headset)),
        resolve(devices = listOf(iphone, headset)),
    )

    @Test fun `configured setup bypasses onboarding`() = assertEquals(
        OnboardingStep.NotRequired,
        resolve(setupState = DeviceSetupState.Configured(SavedDevice(iphone.address, iphone.name))),
    )

    @Test fun `repair setup bypasses onboarding`() = assertEquals(
        OnboardingStep.NotRequired,
        resolve(setupState = DeviceSetupState.NeedsRepair(SavedDevice(iphone.address, iphone.name))),
    )

    @Test fun `missing Bluetooth adapter has highest priority`() = assertEquals(
        OnboardingStep.BluetoothUnavailable,
        resolve(adapterPresent = false, setupState = DeviceSetupState.Configured(SavedDevice(iphone.address, iphone.name))),
    )

    @Test fun `same inputs resolve idempotently`() {
        val inputs = inputs(devices = listOf(iphone, headset))
        assertEquals(coordinator.resolve(inputs), coordinator.resolve(inputs))
    }

    @Test fun `enabling Bluetooth advances to pairing`() = assertEquals(
        OnboardingStep.PairIphoneInSystemSettings,
        resolve(bluetoothEnabled = true, devices = emptyList()),
    )

    @Test fun `notification permission is not an onboarding input`() {
        assertEquals(OnboardingStep.PairIphoneInSystemSettings, resolve(devices = emptyList()))
    }

    @Test fun `legacy Android granted disposition skips permission step`() = assertEquals(
        OnboardingStep.PairIphoneInSystemSettings,
        resolve(permission = BluetoothPermissionDisposition.Granted, devices = emptyList()),
    )

    @Test fun `requestable and permanent denial remain distinct`() {
        val requestable = resolve(permission = BluetoothPermissionDisposition.CanRequest)
        val permanent = resolve(permission = BluetoothPermissionDisposition.MustOpenSettings)
        assertEquals(OnboardingStep.GrantBluetoothPermission, requestable)
        assertEquals(OnboardingStep.BluetoothPermissionPermanentlyDenied, permanent)
    }

    @Test fun `permanent denial is handled before disabled Bluetooth`() = assertEquals(
        OnboardingStep.BluetoothPermissionPermanentlyDenied,
        resolve(permission = BluetoothPermissionDisposition.MustOpenSettings, bluetoothEnabled = false),
    )

    private fun resolve(
        setupState: DeviceSetupState = DeviceSetupState.Unconfigured,
        adapterPresent: Boolean = true,
        permission: BluetoothPermissionDisposition = BluetoothPermissionDisposition.Granted,
        bluetoothEnabled: Boolean = true,
        devices: List<BondedDeviceItem> = emptyList(),
    ) = coordinator.resolve(inputs(setupState, adapterPresent, permission, bluetoothEnabled, devices))

    private fun inputs(
        setupState: DeviceSetupState = DeviceSetupState.Unconfigured,
        adapterPresent: Boolean = true,
        permission: BluetoothPermissionDisposition = BluetoothPermissionDisposition.Granted,
        bluetoothEnabled: Boolean = true,
        devices: List<BondedDeviceItem> = emptyList(),
    ) = OnboardingInputs(setupState, adapterPresent, permission, bluetoothEnabled, devices)
}
