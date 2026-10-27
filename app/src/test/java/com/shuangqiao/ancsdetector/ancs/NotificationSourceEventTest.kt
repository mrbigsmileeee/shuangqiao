package com.shuangqiao.ancsdetector.ancs

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationSourceEventTest {
    @Test
    fun `pre-existing flag is derived only from event flags bit two`() {
        assertTrue(event(flags = 0x04, uid = 1).isPreExisting)
        assertTrue(event(flags = 0x14, uid = 2).isPreExisting)
        assertTrue(event(flags = 0x15, uid = 3).isPreExisting)
        assertFalse(event(flags = 0x10, uid = 4).isPreExisting)
        assertFalse(event(flags = 0x00, uid = 5).isPreExisting)
    }

    @Test
    fun `notification uid does not affect pre-existing semantics`() {
        assertTrue(event(flags = 0x04, uid = 0).isPreExisting)
        assertTrue(event(flags = 0x04, uid = 0xFFFFFFFFL).isPreExisting)
        assertFalse(event(flags = 0x10, uid = 0).isPreExisting)
        assertFalse(event(flags = 0x10, uid = 0xFFFFFFFFL).isPreExisting)
    }

    private fun event(flags: Int, uid: Long) = NotificationSourceEvent(
        eventId = 0,
        eventFlags = flags,
        categoryId = 0,
        categoryCount = 1,
        notificationUid = uid,
    )
}
