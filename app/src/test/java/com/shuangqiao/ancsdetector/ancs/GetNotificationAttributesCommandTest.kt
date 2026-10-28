package com.shuangqiao.ancsdetector.ancs

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class GetNotificationAttributesCommandTest {
    @Test
    fun `builds command with command id, little endian uid and fixed attributes`() {
        val bytes = GetNotificationAttributesCommand.build(1)

        // CommandID (0x00) | UID (1 little-endian) | AppIdentifier (0x00)
        // Title 0x01 len 128 (0x80 0x00) | Subtitle 0x02 len 128 | Message 0x03 len 2048 (0x00 0x08)
        val expected = byteArrayOf(
            0x00,
            0x01, 0x00, 0x00, 0x00,
            0x00,
            0x01, 0x80.toByte(), 0x00,
            0x02, 0x80.toByte(), 0x00,
            0x03, 0x00, 0x08,
        )

        assertArrayEquals(expected, bytes)
    }

    @Test
    fun `encodes high uid in little endian`() {
        val bytes = GetNotificationAttributesCommand.build(0x12345678)
        assertEquals(0x78, bytes[1].toInt() and 0xFF)
        assertEquals(0x56, bytes[2].toInt() and 0xFF)
        assertEquals(0x34, bytes[3].toInt() and 0xFF)
        assertEquals(0x12, bytes[4].toInt() and 0xFF)
    }

    @Test
    fun `requested max lengths match the contract`() {
        val bytes = GetNotificationAttributesCommand.build(0)
        // Title max (offset 6) = 128, Subtitle max = 128, Message max (offset 12) = 2048
        assertEquals(128, (bytes[7].toInt() and 0xFF) or ((bytes[8].toInt() and 0xFF) shl 8))
        assertEquals(128, (bytes[10].toInt() and 0xFF) or ((bytes[11].toInt() and 0xFF) shl 8))
        assertEquals(2048, (bytes[13].toInt() and 0xFF) or ((bytes[14].toInt() and 0xFF) shl 8))
    }
}
