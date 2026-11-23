package com.shuangqiao.ancsdetector.ui

import com.shuangqiao.ancsdetector.history.HistoryRecord
import com.shuangqiao.ancsdetector.service.ClipboardController
import com.shuangqiao.ancsdetector.service.ClipboardCopyState

sealed interface OtpCardState {
    data object Empty : OtpCardState

    data class Active(
        val record: HistoryRecord,
        val remainingSeconds: Int,
    ) : OtpCardState

    data class Available(
        val record: HistoryRecord,
        val remainingSeconds: Int,
    ) : OtpCardState

    data class Expired(
        val record: HistoryRecord,
    ) : OtpCardState
}

fun cardState(
    record: HistoryRecord?,
    clipboardState: ClipboardCopyState,
    nowMillis: Long,
    autoCopyEnabled: Boolean = true,
    manualCopyRetentionMillis: Long = ClipboardController.RETENTION_MILLIS,
): OtpCardState {
    if (record == null) return OtpCardState.Empty
    if (!autoCopyEnabled) {
        val activeManualCopy = clipboardState as? ClipboardCopyState.Active
        if (activeManualCopy != null && activeManualCopy.copiedValue == record.otp) {
            val remainingMillis = activeManualCopy.expiresAtMillis - nowMillis
            if (remainingMillis > 0L) {
                val remainingSeconds = ((remainingMillis + 999L) / 1_000L).toInt()
                return OtpCardState.Active(record, remainingSeconds)
            }
        }
        val remainingMillis = record.timestampMillis + manualCopyRetentionMillis - nowMillis
        if (remainingMillis <= 0L) return OtpCardState.Expired(record)
        val remainingSeconds = ((remainingMillis + 999L) / 1_000L).toInt()
        return OtpCardState.Available(record, remainingSeconds)
    }
    val activeCopy = clipboardState as? ClipboardCopyState.Active
        ?: return OtpCardState.Expired(record)
    if (activeCopy.copiedValue != record.otp) return OtpCardState.Expired(record)
    val remainingMillis = activeCopy.expiresAtMillis - nowMillis
    if (remainingMillis <= 0L) return OtpCardState.Expired(record)
    val remainingSeconds = ((remainingMillis + 999L) / 1_000L).toInt()
    return OtpCardState.Active(record, remainingSeconds)
}