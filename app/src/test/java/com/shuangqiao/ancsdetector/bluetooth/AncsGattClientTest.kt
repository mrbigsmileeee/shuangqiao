package com.shuangqiao.ancsdetector.bluetooth

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import com.shuangqiao.ancsdetector.selfcheck.ConnectionSelfCheck
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AncsGattClientTest {
    @Test
    fun `insufficient encryption on descriptor write is a pairing failure`() {
        assertEquals(
            DescriptorWriteOutcome.PairingFailed,
            AncsGattClient.classifyDescriptorWrite(
                status = BluetoothGatt.GATT_INSUFFICIENT_ENCRYPTION,
                subscriptionComplete = true,
                bondState = BluetoothDevice.BOND_BONDED,
            ),
        )
    }

    @Test
    fun `insufficient authentication on descriptor write is a pairing failure`() {
        assertEquals(
            DescriptorWriteOutcome.PairingFailed,
            AncsGattClient.classifyDescriptorWrite(
                status = BluetoothGatt.GATT_INSUFFICIENT_AUTHENTICATION,
                subscriptionComplete = true,
                bondState = BluetoothDevice.BOND_BONDED,
            ),
        )
    }

    @Test
    fun `other descriptor write error is a generic failure, not a pairing failure`() {
        assertEquals(
            DescriptorWriteOutcome.GenericFailure,
            AncsGattClient.classifyDescriptorWrite(
                status = 133,
                subscriptionComplete = true,
                bondState = BluetoothDevice.BOND_BONDED,
            ),
        )
    }

    @Test
    fun `subscription complete with a verified bond is Ready`() {
        assertEquals(
            DescriptorWriteOutcome.Ready,
            AncsGattClient.classifyDescriptorWrite(
                status = BluetoothGatt.GATT_SUCCESS,
                subscriptionComplete = true,
                bondState = BluetoothDevice.BOND_BONDED,
            ),
        )
    }

    @Test
    fun `subscription complete without a bond is a pairing failure, never Ready`() {
        assertEquals(
            DescriptorWriteOutcome.PairingFailed,
            AncsGattClient.classifyDescriptorWrite(
                status = BluetoothGatt.GATT_SUCCESS,
                subscriptionComplete = true,
                bondState = BluetoothDevice.BOND_NONE,
            ),
        )
    }

    @Test
    fun `subscription not yet complete keeps subscribing`() {
        assertEquals(
            DescriptorWriteOutcome.ContinueSubscribing,
            AncsGattClient.classifyDescriptorWrite(
                status = BluetoothGatt.GATT_SUCCESS,
                subscriptionComplete = false,
                bondState = BluetoothDevice.BOND_NONE,
            ),
        )
    }

    @Test
    fun `peer termination shortly after Ready is a pairing failure`() {
        val ready = System.currentTimeMillis() - 1_000L
        assertTrue(AncsGattClient.isPeerTerminatedPairingFailure(19, ready))
    }

    @Test
    fun `peer termination long after Ready is not a pairing failure`() {
        val ready = System.currentTimeMillis() - (ConnectionSelfCheck.PEER_USER_WINDOW_MILLIS + 1_000L)
        assertFalse(AncsGattClient.isPeerTerminatedPairingFailure(19, ready))
    }

    @Test
    fun `peer termination with no prior Ready is not a pairing failure`() {
        assertFalse(AncsGattClient.isPeerTerminatedPairingFailure(19, null))
    }

    @Test
    fun `a non peer termination status is never a pairing failure`() {
        val ready = System.currentTimeMillis() - 1_000L
        assertFalse(AncsGattClient.isPeerTerminatedPairingFailure(8, ready))
    }

    @Test
    fun `gatt status 0x08 decodes to connection timeout`() {
        assertEquals("CONNECTION_TIMEOUT(0x08)", AncsGattClient.gattStatusText(0x08))
    }

    @Test
    fun `gatt status 0x3e decodes to connection failed establishment`() {
        assertEquals("CONNECTION_FAILED_ESTABLISHMENT(0x3e)", AncsGattClient.gattStatusText(0x3e))
    }

    @Test
    fun `gatt status 0 decodes to success`() {
        assertEquals("GATT_SUCCESS", AncsGattClient.gattStatusText(0))
    }

    @Test
    fun `peer termination status 19 decodes to peer user terminate`() {
        assertEquals("PEER_USER_TERMINATE(0x13)", AncsGattClient.gattStatusText(19))
    }
}
