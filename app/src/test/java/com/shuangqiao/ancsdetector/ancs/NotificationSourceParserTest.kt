package com.shuangqiao.ancsdetector.ancs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationSourceParserTest {
    @Test
    fun `parses valid eight byte notification source packet`() {
        val result = NotificationSourceParser.parse(
            byteArrayOf(
                0x00,
                0x12,
                0x06,
                0x03,
                0x78,
                0x56,
                0x34,
                0x12,
            ),
        )

        assertTrue(result.isSuccess)
        assertEquals(
            NotificationSourceEvent(
                eventId = 0,
                eventFlags = 0x12,
                categoryId = 6,
                categoryCount = 3,
                notificationUid = 0x12345678L,
            ),
            result.getOrThrow(),
        )
    }

    @Test
    fun `preserves unsigned bytes and maximum notification uid`() {
        val event = NotificationSourceParser.parse(
            byteArrayOf(
                0xFF.toByte(),
                0xFE.toByte(),
                0xFD.toByte(),
                0xFC.toByte(),
                0xFF.toByte(),
                0xFF.toByte(),
                0xFF.toByte(),
                0xFF.toByte(),
            ),
        ).getOrThrow()

        assertEquals(255, event.eventId)
        assertEquals(254, event.eventFlags)
        assertEquals(253, event.categoryId)
        assertEquals(252, event.categoryCount)
        assertEquals(0xFFFFFFFFL, event.notificationUid)
    }

    @Test
    fun `rejects packets that are not exactly eight bytes`() {
        assertTrue(NotificationSourceParser.parse(ByteArray(7)).isFailure)
        assertTrue(NotificationSourceParser.parse(ByteArray(9)).isFailure)
    }
}
