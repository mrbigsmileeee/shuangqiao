package com.shuangqiao.ancsdetector.ancs

/**
 * One ANCS Notification Source event.
 *
 * [notificationUid] is allocated by the iPhone and is unique only within the current ANCS
 * connection session. Hardware testing showed that values restart from zero after reconnecting,
 * so the UID must never be used as a cross-session deduplication key.
 */
data class NotificationSourceEvent(
    val eventId: Int,
    val eventFlags: Int,
    val categoryId: Int,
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
