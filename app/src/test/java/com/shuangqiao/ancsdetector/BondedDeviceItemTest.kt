package com.shuangqiao.ancsdetector

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BondedDeviceItemTest {
    @Test
    fun `recognizes iphone names case insensitively`() {
        assertTrue(BondedDeviceItem("iPhone", "AA:BB").isIphoneNamed)
        assertTrue(BondedDeviceItem("Jason's IPHONE 15", "AA:BB").isIphoneNamed)
    }

    @Test
    fun `rejects non iphone names and blank names`() {
        assertFalse(BondedDeviceItem("Galaxy Buds Live", "AA:BB").isIphoneNamed)
        assertFalse(BondedDeviceItem("", "AA:BB").isIphoneNamed)
    }
}
