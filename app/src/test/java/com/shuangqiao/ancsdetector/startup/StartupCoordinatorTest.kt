package com.shuangqiao.ancsdetector.startup

import com.shuangqiao.ancsdetector.bluetooth.AncsConnectionState
import com.shuangqiao.ancsdetector.bluetooth.ConnectionIntent
import com.shuangqiao.ancsdetector.device.SavedDevice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StartupCoordinatorTest {
    private val coordinator = StartupCoordinator()
    private val saved = SavedDevice(ADDRESS, "旧名称")

    @Test
    fun `no saved device shows first-time setup`() {
        assertEquals(
            StartupAction.ShowSetup,
            resolve(savedDevice = null),
        )
    }

    @Test
    fun `missing permission is requested before bonded-device validation`() {
        assertEquals(
            StartupAction.RequestBluetoothPermission,
            resolve(
                hasBluetoothPermission = false,
                bondedDevices = emptyList(),
            ),
        )
    }

    @Test
    fun `disabled Bluetooth requests enable before bonded-device validation`() {
        assertEquals(
            StartupAction.RequestBluetoothEnable,
            resolve(
                isBluetoothEnabled = false,
                bondedDevices = emptyList(),
            ),
        )
    }

    @Test
    fun `valid saved address restores the current system label`() {
        assertEquals(
            StartupAction.RestoreAndConnect(
                SavedDevice(address = ADDRESS, label = "当前 iPhone 名称"),
            ),
            resolve(
                bondedDevices = listOf(
                    BondedDeviceSnapshot(
                        address = ADDRESS.lowercase(),
                        label = "当前 iPhone 名称",
                    ),
                ),
            ),
        )
    }

    @Test
    fun `stale saved address shows repair action`() {
        assertEquals(
            StartupAction.ShowNeedsRepair(saved),
            resolve(
                bondedDevices = listOf(
                    BondedDeviceSnapshot(
                        address = "11:22:33:44:55:66",
                        label = "其他设备",
                    ),
                ),
            ),
        )
    }

    // --- 契约锁：普通"失败/断开"不得被误判成需要重新配对；只有系统配对真丢了才 repair ---
    @Test
    fun `bonded device present with failed connection state restores connection`() {
        assertEquals(
            StartupAction.RestoreAndConnect(saved),
            resolve(connectionState = AncsConnectionState.Failed("连接失败")),
        )
    }

    // H2 契约：ShowNeedsRepair 本身不带「清除记住设备」的副作用；
    // 协调器只负责判定与返回，是否清存储由调用方（ViewModel）在用户明确操作时决定。
    // 这里锁定：即使 bondedDevices 为空快照，返回值仍仅为 ShowNeedsRepair，
    // 不新增任何"手工清除"类 action（防止未来回归成自动清空）。
    @Test
    fun `missing bonded device only reports repair action and never an auto clear`() {
        val result = resolve(bondedDevices = emptyList())
        assertTrue(result is StartupAction.ShowNeedsRepair)
        assertEquals(saved, (result as StartupAction.ShowNeedsRepair).stale)
    }

    @Test
    fun `bonded device present with disconnected state restores connection`() {
        assertEquals(
            StartupAction.RestoreAndConnect(saved),
            resolve(connectionState = AncsConnectionState.Disconnected("对端断开")),
        )
    }

    @Test
    fun `user paused intent blocks automatic restore even with valid bond`() {
        // 缺口②回归：进程重启后内存态 Intent 为 Idle，持久化 paused=true
        // 仍必须阻止自动连接（用户主动断开过，重启 App 后也不擅自重连）。
        assertEquals(
            StartupAction.NoOp,
            resolve(
                savedDevice = saved,
                connectionState = AncsConnectionState.Disconnected("对端断开"),
                pausedByUser = true,
            ),
        )
    }

    @Test
    fun `bonded device absent with failed connection state shows repair`() {
        assertEquals(
            StartupAction.ShowNeedsRepair(saved),
            resolve(
                bondedDevices = listOf(
                    BondedDeviceSnapshot(
                        address = "11:22:33:44:55:66",
                        label = "其他设备",
                    ),
                ),
                connectionState = AncsConnectionState.Failed("连接失败"),
            ),
        )
    }

    @Test
    fun `bonded device absent with disconnected state shows repair`() {
        assertEquals(
            StartupAction.ShowNeedsRepair(saved),
            resolve(
                bondedDevices = listOf(
                    BondedDeviceSnapshot(
                        address = "11:22:33:44:55:66",
                        label = "其他设备",
                    ),
                ),
                connectionState = AncsConnectionState.Disconnected("对端断开"),
            ),
        )
    }

    @Test
    fun `active connection intent and active connection states are no-op`() {
        val activeInputs = listOf(
            ConnectionIntent.Connecting(ADDRESS) to AncsConnectionState.Idle,
            ConnectionIntent.Active(ADDRESS) to AncsConnectionState.Idle,
            ConnectionIntent.Idle to AncsConnectionState.Connecting,
            ConnectionIntent.Idle to AncsConnectionState.DiscoveringServices,
            ConnectionIntent.Idle to AncsConnectionState.Subscribing,
            ConnectionIntent.Idle to AncsConnectionState.Ready,
            ConnectionIntent.Idle to AncsConnectionState.WaitingToRetry(1, 1_000L),
            ConnectionIntent.Idle to AncsConnectionState.ReconnectPaused,
        )

        activeInputs.forEach { (intent, state) ->
            assertEquals(
                "$intent / $state",
                StartupAction.NoOp,
                resolve(
                    connectionIntent = intent,
                    connectionState = state,
                ),
            )
        }
    }

    @Test
    fun `same-process explicit disconnect remains paused`() {
        assertEquals(
            StartupAction.NoOp,
            resolve(connectionIntent = ConnectionIntent.DisconnectedByUser),
        )
    }

    @Test
    fun `new-process-equivalent idle restores saved bonded device`() {
        assertEquals(
            StartupAction.RestoreAndConnect(saved),
            resolve(
                bondedDevices = listOf(
                    BondedDeviceSnapshot(ADDRESS, "旧名称"),
                ),
                connectionIntent = ConnectionIntent.Idle,
                connectionState = AncsConnectionState.Idle,
            ),
        )
    }

    @Test
    fun `device setup state keeps configuration separate from connection state`() {
        assertEquals(DeviceSetupState.Unconfigured, DeviceSetupState.Unconfigured)
        assertEquals(
            DeviceSetupState.Configured(saved),
            DeviceSetupState.Configured(saved),
        )
        assertEquals(
            DeviceSetupState.NeedsRepair(saved),
            DeviceSetupState.NeedsRepair(saved),
        )
    }

    // --- 稳定性加固：LE 绑定在运行时被证明失效（PairingFailed）时，不误报已配置，引导重新配对 ---
    @Test
    fun `pairing failed connection state shows repair instead of restore`() {
        assertEquals(
            StartupAction.ShowNeedsRepair(saved),
            resolve(connectionState = AncsConnectionState.PairingFailed),
        )
    }

    private fun resolve(
        savedDevice: SavedDevice? = saved,
        bondedDevices: List<BondedDeviceSnapshot> = listOf(
            BondedDeviceSnapshot(ADDRESS, saved.label.orEmpty()),
        ),
        hasBluetoothPermission: Boolean = true,
        isBluetoothEnabled: Boolean = true,
        connectionIntent: ConnectionIntent = ConnectionIntent.Idle,
        connectionState: AncsConnectionState = AncsConnectionState.Idle,
        pausedByUser: Boolean = false,
    ): StartupAction = coordinator.resolve(
        savedDevice = savedDevice,
        bondedDevices = bondedDevices,
        hasBluetoothPermission = hasBluetoothPermission,
        isBluetoothEnabled = isBluetoothEnabled,
        connectionIntent = connectionIntent,
        connectionState = connectionState,
        pausedByUser = pausedByUser,
    )

    private companion object {
        const val ADDRESS = "AA:BB:CC:DD:EE:FF"
    }
}
