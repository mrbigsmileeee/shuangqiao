package com.shuangqiao.ancsdetector.history

import java.util.UUID

enum class HistoryKind {
    OTP,
    MESSAGE;

    companion object {
        fun fromOtp(otp: String?): HistoryKind = if (otp == null) MESSAGE else OTP
    }
}

data class HistoryRecord(
    val appIdentifier: String,
    val source: String,
    val title: String,
    val body: String,
    val otp: String?,
    val timestampMillis: Long,
    val pinned: Boolean = false,
    val id: String = UUID.randomUUID().toString(),
    val kind: HistoryKind = HistoryKind.fromOtp(otp),
)
