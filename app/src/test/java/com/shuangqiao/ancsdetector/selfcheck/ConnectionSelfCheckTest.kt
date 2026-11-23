package com.shuangqiao.ancsdetector.selfcheck

import com.shuangqiao.ancsdetector.bluetooth.AncsConnectionState
import com.shuangqiao.ancsdetector.device.SavedDevice
import com.shuangqiao.ancsdetector.startup.BondedDeviceSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class ConnectionSelfCheckTest {

    private val saved = SavedDevice(address = "AA:BB:CC:DD:EE:FF", label = "iPhone")
    private val bonded = listOf(BondedDeviceSnapshot(address = "AA:BB:CC:DD:EE:FF", label = "iPhone"))
    private val now = 10_000_000L

    private fun inputs(
        bluetoothEnabled: Boolean = true,
        hasPermission: Boolean = true,
        savedDevice: SavedDevice? = saved,
        bondedDevices: List<BondedDeviceSnapshot> = bonded,
        state: AncsConnectionState = AncsConnectionState.Ready,
        lastReadyTime: Long? = now - 60_000L,
        lastAncsEventTime: Long? = now - 5_000L,
        lastGattError: GattFailureKind? = null,
        lastGattErrorTime: Long? = null,
    ) = SelfCheckInputs(
        isBluetoothEnabled = bluetoothEnabled,
        hasBluetoothConnectPermission = hasPermission,
        savedDevice = savedDevice,
        bondedDevices = bondedDevices,
        connectionState = state,
        lastReadyTime = lastReadyTime,
        lastAncsEventTime = lastAncsEventTime,
        lastGattError = lastGattError,
        lastGattErrorTime = lastGattErrorTime,
    )

    @Test
    fun `bluetooth off resolves to enable bluetooth`() {
        val result = ConnectionSelfCheck.resolve(inputs(bluetoothEnabled = false), now)
        assertEquals(SelfCheckResult.AdviseEnableBluetooth, result)
    }

    @Test
    fun `missing permission resolves to grant permission`() {
        val result = ConnectionSelfCheck.resolve(inputs(hasPermission = false), now)
        assertEquals(SelfCheckResult.AdviseGrantPermission, result)
    }

    @Test
    fun `no saved device resolves to setup`() {
        val result = ConnectionSelfCheck.resolve(inputs(savedDevice = null), now)
        assertEquals(SelfCheckResult.AdviseSetup, result)
    }

    @Test
    fun `saved device not in bonded list resolves to repai`() {
        val result = ConnectionSelfCheck.resolve(
            inputs(bondedDevices = listOf(BondedDeviceSnapshot("11:22:33:44:55:66", "Other"))),
            now,
        )
        assertEquals(SelfCheckResult.AdviseRePair, result)
    }

    @Test
    fun `recent peer termination alone should advise retry not re-pair`() {
        val result = ConnectionSelfCheck.resolve(
            inputs(
                state = AncsConnectionState.ReconnectPaused,
                lastGattError = GattFailureKind.PeerUser,
                lastGattErrorTime = now - 30_000L,
            ),
            now,
        )
        assertEquals(SelfCheckResult.AdviseRetry, result)
    }

    @Test
    fun `explicit pairing failure still advises repair`() {
        val result = ConnectionSelfCheck.resolve(inputs(state = AncsConnectionState.PairingFailed), now)
        assertEquals(SelfCheckResult.AdviseRePair, result)
    }
    @Test
    fun `failed without peer user evidence resolves to retry`() {
        val result = ConnectionSelfCheck.resolve(
            inputs(state = AncsConnectionState.ReconnectPaused, lastGattError = null),
            now,
        )
        assertEquals(SelfCheckResult.AdviseRetry, result)
    }

    @Test
    fun `connected with stale ancs and fresh ready resolves to check iphone`() {
        val result = ConnectionSelfCheck.resolve(
            inputs(lastAncsEventTime = now - 40 * 60_000L),
            now,
        )
        assertEquals(SelfCheckResult.AdviseCheckIphoneForeground, result)
    }

    @Test
    fun `connected with fresh ancs resolves to all good`() {
        val result = ConnectionSelfCheck.resolve(inputs(lastAncsEventTime = now - 5_000L), now)
        assertEquals(SelfCheckResult.AllGood, result)
    }

    @Test
    fun `connected stale ancs but never truly ready falls back to failure branch`() {
        val result = ConnectionSelfCheck.resolve(
            inputs(lastAncsEventTime = now - 40 * 60_000L, lastReadyTime = null),
            now,
        )
        assertNotEquals(SelfCheckResult.AllGood, result)
    }

    @Test
    fun `bluetooth off takes priority over missing permission`() {
        val result = ConnectionSelfCheck.resolve(
            inputs(bluetoothEnabled = false, hasPermission = false),
            now,
        )
        assertEquals(SelfCheckResult.AdviseEnableBluetooth, result)
    }

    @Test
    fun `missing permission takes priority over no saved device`() {
        val result = ConnectionSelfCheck.resolve(
            inputs(hasPermission = false, savedDevice = null),
            now,
        )
        assertEquals(SelfCheckResult.AdviseGrantPermission, result)
    }

    @Test
    fun `peer user before ready is not binding failure evidence`() {
        val result = ConnectionSelfCheck.resolve(
            inputs(
                state = AncsConnectionState.ReconnectPaused,
                lastGattError = GattFailureKind.PeerUser,
                lastGattErrorTime = null,
                lastReadyTime = null,
            ),
            now,
        )
        assertEquals(SelfCheckResult.AdviseRetry, result)
    }

    @Test
    fun `resolve is idempotent`() {
        val input = inputs()
        assertEquals(
            ConnectionSelfCheck.resolve(input, now),
            ConnectionSelfCheck.resolve(input, now),
        )
    }

    @Test
    fun `normal healthy path never resolves to repai`() {
        val input = inputs()
        assertNotEquals(SelfCheckResult.AdviseRePair, ConnectionSelfCheck.resolve(input, now))
    }
}