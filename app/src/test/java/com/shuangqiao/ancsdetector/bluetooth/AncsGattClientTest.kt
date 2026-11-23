package com.shuangqiao.ancsdetector.bluetooth

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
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
    fun `missing subscription plan cannot declare a bonded device ready`() {
        val outcome = AncsGattClient.classifyDescriptorWrite(
            status = BluetoothGatt.GATT_SUCCESS,
            subscriptionComplete = null,
            bondState = BluetoothDevice.BOND_BONDED,
        )
        assertEquals(DescriptorWriteOutcome.GenericFailure, outcome)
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
    fun `remote termination with an existing bond is not a pairing failure`() {
        assertFalse(AncsGattClient.isPeerTerminatedPairingFailure(19, BluetoothDevice.BOND_BONDED))
        assertFalse(AncsGattClient.isPeerTerminatedPairingFailure(19, BluetoothDevice.BOND_BONDING))
        assertFalse(AncsGattClient.isPeerTerminatedPairingFailure(19, null))
    }

    @Test
    fun `remote termination with a missing bond is a pairing failure`() {
        assertTrue(AncsGattClient.isPeerTerminatedPairingFailure(19, BluetoothDevice.BOND_NONE))
    }

    @Test
    fun `other failure status is not peer termination pairing failure`() {
        assertFalse(AncsGattClient.isPeerTerminatedPairingFailure(8, BluetoothDevice.BOND_NONE))
    }
    @Test
    fun `active service change requests only one recovery for the current session`() {
        var active = true
        var recoveries = 0
        val pending = mutableListOf<() -> Unit>()
        repeat(2) {
            AncsGattClient.scheduleServiceChangedRecovery(
                isCurrent = { active },
                post = { pending += it },
                recover = { recoveries++; active = false },
            )
        }
        assertEquals(2, pending.size)
        pending.forEach { it() }
        assertEquals(1, recoveries)
    }

    @Test
    fun `service change from old session does not recover new session`() {
        var active = true
        var recoveries = 0
        val pending = mutableListOf<() -> Unit>()
        AncsGattClient.scheduleServiceChangedRecovery(
            isCurrent = { active },
            post = { pending += it },
            recover = { recoveries++ },
        )
        active = false
        pending.forEach { it() }
        assertEquals(0, recoveries)
        AncsGattClient.scheduleServiceChangedRecovery(
            isCurrent = { false },
            post = { pending += it },
            recover = { recoveries++ },
        )
        assertEquals(1, pending.size)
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
