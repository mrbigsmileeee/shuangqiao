package com.shuangqiao.ancsdetector.ancs

/**
 * A fully resolved ANCS notification, produced after the Data Source response is parsed.
 *
 * This object exists only in memory and is handed to the UI/presenter layer. None of its fields
 * may be written to logs, files, or notification content (contract #11 / #12 / #15). Only the
 * fact that an OTP was identified may be recorded, using a placeholder such as "<已识别验证码>".
 *
 * @param notificationUid the ANCS session UID this response answered
 * @param appIdentifier the resolved app bundle id (e.g. com.apple.MobileSMS)
 * @param title decoded Title attribute (may be empty)
 * @param subtitle decoded Subtitle attribute (may be empty)
 * @param message decoded Message attribute (may be empty)
 * @param otp extracted one-time code, or null if none was recognized
 */
data class ResolvedAncsNotification(
    val notificationUid: Long,
    val appIdentifier: String,
    val title: String,
    val subtitle: String,
    val message: String,
    val otp: String?,
    /** Transient identity for this notification instance; never use UID alone across sessions. */
    val notificationInstanceId: String = "",
)
