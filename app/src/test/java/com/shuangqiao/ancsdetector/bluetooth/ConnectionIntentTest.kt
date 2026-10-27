package com.shuangqiao.ancsdetector.bluetooth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class ConnectionIntentTest {
    @Test
    fun `connection intent distinguishes no intent connecting active and user disconnect`() {
        val connecting = ConnectionIntent.Connecting("internal-address")
        val active = ConnectionIntent.Active("internal-address")

        assertEquals("internal-address", connecting.deviceAddress)
        assertEquals("internal-address", active.deviceAddress)
        assertNotEquals(ConnectionIntent.Idle, connecting)
        assertNotEquals(connecting, active)
        assertNotEquals(active, ConnectionIntent.DisconnectedByUser)
    }
}
