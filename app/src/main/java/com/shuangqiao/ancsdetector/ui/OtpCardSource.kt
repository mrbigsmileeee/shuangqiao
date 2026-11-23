package com.shuangqiao.ancsdetector.ui

import com.shuangqiao.ancsdetector.history.HistorySourceResolver

/**
 * 卡片顶部「来源」文案解析（按 Codex 规格 2026-11-05 收紧）：
 *
 * - **仅对短信**（com.apple.MobileSMS）做正文「明确签名」提取；
 *   非短信一律显示实际来源应用（微信/QQ 等应用名；未知 → 「其他」），
 *   不做任何正文猜测（微信正文提到「优酷」≠ 发送方是优酷）。
 * - 短信正文只有出现以下「明确签名」才显示服务名：
 *      ① 首个 【名称】 括号（如 【豆瓣网】、【XX银行】）；
 *      ② 正文开头「名称：」形式（如「优酷：您的验证码…」）。
 *    签名须包含至少一个非数字字符；纯数字 / 号码样式的签名拒绝
 *    （如 【10690001】、【验证码】 这类泛指词也拒绝）。
 * - 品牌词仅出现在正文中间 ≠ 发送方；证据不足时显示「短信」。
 * - 名称截断到 [MAX_LABEL_LENGTH]。
 */
object OtpCardSource {
    const val MAX_LABEL_LENGTH = 12

    private const val SMS_APP_IDENTIFIER = HistorySourceResolver.MOBILE_SMS_APP_IDENTIFIER

    private val BRACKET_REGEX = Regex("【([^】]{1,20})】")
    private val LEADING_NAME_REGEX = Regex("^\\s*([^\\s：:，,。]{1,12}?)[：:]")
    private val NUMERIC_STYLE = Regex("^[\\d+\\-()\\s]{3,}$")

    /** 泛指/无信息量的词，不作为服务名签名。 */
    private val GENERIC_NAMES = setOf(
        "验证码", "动态密码", "动态验证码", "短信", "通知", "提醒", "系统",
        "尊敬", "亲爱的", "用户", "客服", "欢迎",
    )

    fun displayName(appIdentifier: String, body: String): String {
        val appId = appIdentifier.trim()
        if (appId != SMS_APP_IDENTIFIER) {
            // 非短信：显示实际来源应用，不猜正文。
            return HistorySourceResolver.APP_LABELS[appId] ?: "其他"
        }
        val normalizedBody = body.trim()
        if (normalizedBody.isNotBlank()) {
            BRACKET_REGEX.find(normalizedBody)?.groupValues?.get(1)?.trim()?.let { raw ->
                if (isQualifiedSignature(raw)) return raw.take(MAX_LABEL_LENGTH)
            }
            LEADING_NAME_REGEX.find(normalizedBody)?.groupValues?.get(1)?.trim()?.let { raw ->
                if (isQualifiedSignature(raw)) return raw.take(MAX_LABEL_LENGTH)
            }
        }
        return "短信"
    }

    private fun isQualifiedSignature(raw: String): Boolean {
        if (raw.isEmpty()) return false
        if (NUMERIC_STYLE.matches(raw)) return false // 纯数字 / 号码样式（如 1069xxxx、手机号）
        if (raw in GENERIC_NAMES) return false        // 泛指词
        return raw.any { it.isLetterOrDigit() && !it.isDigit() } // 必须含至少一个非数字字符
    }
}