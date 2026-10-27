package com.shuangqiao.ancsdetector.ancs

data class NotificationSourceEvent(
    val eventId: Int,
    val eventFlags: Int,
    val categoryId: Int,
    val categoryCount: Int,
    val notificationUid: Long,
)
