package com.shuangqiao.ancsdetector.service

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** 前台连接通知中最新的验证码摘要，字段由通知构建层用字符串模板组装。 */
data class LatestOtpLine(
    val otpText: String?,
    val sourceText: String,
    val timeText: String,
    val expired: Boolean,
)

/** 单次收到的验证码，供通知构建层从历史记录中选中并按说明组装。 */
data class LatestOtpSnapshot(
    val otp: String,
    val source: String,
    val timestampMillis: Long,
)

/** 通知栏"复制验证码"操作的结果状态：决定正文是否追加"（已复制）/（复制失败）"后缀。 */
enum class CopyStatus { NONE, COPIED, FAILED }

object LatestOtpContent {
    const val EXPIRY_MILLIS = 10L * 60L * 1_000L
    const val MAX_SOURCE_LENGTH = 12
    const val MASKED_OTP = "••••••"
    /** 复制失败提示在通知正文中最多展示的时长。 */
    const val COPY_FAILED_VISIBLE_MILLIS = 15_000L
    private const val ELLIPSIS = "…"

    fun build(
        otp: String?,
        source: String,
        timestampMillis: Long,
        nowMillis: Long,
        masked: Boolean,
        timeZone: TimeZone = TimeZone.getDefault(),
    ): LatestOtpLine = LatestOtpLine(
        otpText = when {
            otp == null -> null
            masked -> MASKED_OTP
            else -> otp
        },
        sourceText = truncateSource(source),
        timeText = formatTime(timestampMillis, timeZone),
        expired = nowMillis - timestampMillis >= EXPIRY_MILLIS,
    )

    /**
     * 复制状态判定（纯函数，可单测）。
     * - 最近一次复制成功的验证码与当前展示验证码一致 → COPIED；
     * - 最近一次复制失败且在展示窗口内 → FAILED；
     * - 否则 NONE（新验证码到达或窗口过期后自动恢复普通展示）。
     */
    fun copyStatus(
        latestOtp: String?,
        copiedOtp: String?,
        copyFailedAtMillis: Long?,
        nowMillis: Long,
        failedWindowMillis: Long = COPY_FAILED_VISIBLE_MILLIS,
    ): CopyStatus = when {
        latestOtp == null -> CopyStatus.NONE
        copiedOtp != null && copiedOtp == latestOtp -> CopyStatus.COPIED
        copyFailedAtMillis != null && nowMillis - copyFailedAtMillis < failedWindowMillis -> CopyStatus.FAILED
        else -> CopyStatus.NONE
    }

    private fun truncateSource(source: String): String =
        if (source.length > MAX_SOURCE_LENGTH) {
            source.take(MAX_SOURCE_LENGTH) + ELLIPSIS
        } else {
            source
        }

    private fun formatTime(timestampMillis: Long, timeZone: TimeZone): String =
        SimpleDateFormat("HH:mm", Locale.ROOT).apply {
            this.timeZone = timeZone
        }.format(Date(timestampMillis))
}