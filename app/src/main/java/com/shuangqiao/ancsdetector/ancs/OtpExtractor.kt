package com.shuangqiao.ancsdetector.ancs

/**
 * Extracts a one-time verification code (OTP) from SMS text, with candidate enumeration, lightweight
 * context scoring, and false-positive suppression.
 *
 * The extraction runs entirely in memory and never persists or logs the result. Patterns are
 * ordered from most specific (6-digit standalone) to most permissive (4-8 alphanumeric), and a
 * context score lets a nearby "验证码/code" keyword boost a candidate while nearby "订单/金额/订单号/
 * 手机号/尾号/年" weaken it, so phone numbers, order numbers, amounts, dates, and long numeric runs
 * are not mistaken for OTPs.
 *
 * Contract #11 / #15: this class only returns the matched token; callers must keep it in memory
 * and never write it to logs, notifications, intents, or files.
 */
object OtpExtractor {
    // Standalone 6 decimal digits (most common SMS OTP shape).
    private val SIX_DIGITS = Regex("(?<!\\d)\\d{6}(?!\\d)")

    // Standalone 4-8 decimal digits (not part of a longer number).
    private val DIGITS_4_8 = Regex("(?<!\\d)\\d{4,8}(?!\\d)")

    // Standalone 6-8 alphanumeric code that contains at least one digit (e.g. "G8K2P9"); the digit
    // requirement avoids matching plain words like "receipt".
    private val ALNUM_6_8 = Regex("(?<!\\w)(?=[A-Za-z0-9]*[0-9])[A-Za-z0-9]{6,8}(?!\\w)")

    // Context words that strongly suggest an OTP is present.
    private val POSITIVE = listOf(
        "验证码", "校验", "动态", "口令", "一次性", "登录", "获取", "验证", "效验", "安全码", "激活",
        "code", "otp", "pin", "passcode", "verify", "verification", "login",
    )

    // Context words that suggest a number is NOT an OTP (order/amount/date/phone/card/etc.).
    private val NEGATIVE = listOf(
        "订单", "单号", "金额", "元", "人民币", "尾号", "卡号", "银行卡", "手机号", "手机", "电话",
        "快递", "年", "月", "日", "日期", "有效期", "过期", "消费", "账单",
        "order", "amount", "invoice", "expire", "expires", "year", "phone", "tel", "card",
        "tracking", "parcel", "balance",
    )

    // Below this score a candidate is treated as low-confidence and suppressed.
    private const val THRESHOLD = 35

    private data class Candidate(val value: String, var score: Int, val range: IntRange)

    fun extract(text: String): String? {
        val cleaned = text.trim()
        if (cleaned.isEmpty()) return null

        val lower = cleaned.lowercase()
        val candidates = mutableListOf<Candidate>()
        SIX_DIGITS.findAll(cleaned).forEach { candidates += Candidate(it.value, 45, it.range) }
        DIGITS_4_8.findAll(cleaned).forEach { candidates += Candidate(it.value, 20, it.range) }
        ALNUM_6_8.findAll(cleaned).forEach { candidates += Candidate(it.value, 10, it.range) }
        if (candidates.isEmpty()) return null

        for (c in candidates) {
            c.score += contextScore(cleaned, lower, c.range)
            c.score += valuePenalties(c.value)
        }

        val sorted = candidates.sortedByDescending { it.score }
        val best = sorted.firstOrNull() ?: return null
        if (best.score < THRESHOLD) return null

        // Ambiguous: two candidates nearly tied and neither strongly confident -> suppress.
        val second = sorted.getOrNull(1)
        if (second != null && (best.score - second.score) < 10 && best.score < 60) return null

        return best.value
    }

    private fun contextScore(text: String, lower: String, range: IntRange): Int {
        val start = (range.first - 15).coerceAtLeast(0)
        val end = (range.last + 16).coerceAtMost(text.length)
        val before = lower.substring(start, range.first)
        val after = lower.substring(range.last + 1, end)
        // Count at most one positive and one negative signal so overlapping/generic keywords
        // (e.g. "验证" and "验证码") do not stack and overwhelm the value penalty (low-cost fix #3).
        var score = 0
        if (POSITIVE.any { before.contains(it) || after.contains(it) }) score += 40
        if (NEGATIVE.any { before.contains(it) || after.contains(it) }) score -= 45
        return score
    }

    private fun valuePenalties(value: String): Int {
        var penalty = 0
        // CN mobile number shape (11 digits starting with 1).
        if (value.length == 11 && value.startsWith("1")) penalty -= 40
        // Year shape (19xx / 20xx).
        if (value.length == 4 && (value.startsWith("19") || value.startsWith("20"))) penalty -= 50
        // All-identical digits (e.g. 888888) is a weak signal; when a positive keyword such as
        // "验证码" is also present it could otherwise score high (45 base + 40 context) and slip
        // through. Penalise it hard so it is suppressed even with a positive keyword (low-cost fix).
        if (value.toSet().size == 1) penalty -= 55
        return penalty
    }
}
