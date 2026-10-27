package com.shuangqiao.ancsdetector.ancs

/**
 * One ANCS Notification Source event.
 *
 * [notificationUid] is allocated by the iPhone and is unique only within the current ANCS
 * connection session. Hardware testing showed that values restart from zero after reconnecting,
 * so the UID must never be used as a cross-session deduplication key.
 */
data class NotificationSourceEvent(
    /** Event type from byte 0: 0 Added, 1 Modified, 2 Removed. */
    val eventId: Int,
    /** Independent bit field from byte 1; it never identifies Added, Modified, or Removed. */
    val eventFlags: Int,
    val categoryId: Int,
    /** Current active notification count for [categoryId], after this event is applied. */
    val categoryCount: Int,
    val notificationUid: Long,
) {
    /** ANCS EventFlags bit 2 (0x04): the notification existed before subscription. */
    val isPreExisting: Boolean
        get() = eventFlags and PRE_EXISTING_FLAG != 0

    private companion object {
        const val PRE_EXISTING_FLAG = 0x04
    }
}
