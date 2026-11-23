package com.shuangqiao.ancsdetector.bluetooth

import org.junit.Assert.assertEquals
import org.junit.Test

class BondTargetLookupTest {
    private val target = "AA:BB:CC:DD:EE:FF"

    @Test
    fun `empty list is unreadable`() {
        assertEquals(BondTargetLookup.UNREADABLE, classifyBondTarget(emptyList(), target))
    }

    @Test
    fun `list containing target is found`() {
        assertEquals(
            BondTargetLookup.FOUND,
            classifyBondTarget(listOf("11:22:33:44:55:66", target), target),
        )
    }

    @Test
    fun `list containing target with different case is found`() {
        assertEquals(
            BondTargetLookup.FOUND,
            classifyBondTarget(listOf("aa:bb:cc:dd:ee:ff"), target),
        )
    }

    @Test
    fun `non empty list without target is missing`() {
        assertEquals(
            BondTargetLookup.MISSING,
            classifyBondTarget(listOf("11:22:33:44:55:66"), target),
        )
    }
}
