package com.shuangqiao.ancsdetector.history

object HistorySourceResolver {
    const val MOBILE_SMS_APP_IDENTIFIER = "com.apple.MobileSMS"
    const val WECHAT_APP_IDENTIFIER = "com.tencent.xin"
    const val QQ_APP_IDENTIFIER = "com.tencent.mqq"

    val APP_LABELS: Map<String, String> = mapOf(
        MOBILE_SMS_APP_IDENTIFIER to "短信",
        WECHAT_APP_IDENTIFIER to "微信",
        QQ_APP_IDENTIFIER to "QQ",
    )

    val TRACKED_APP_IDENTIFIERS: Set<String> = APP_LABELS.keys

    fun derive(appIdentifier: String, title: String): String {
        val normalizedTitle = title.trim()
        if (normalizedTitle.isNotEmpty()) return normalizedTitle

        val normalizedAppIdentifier = appIdentifier.trim()
        APP_LABELS[normalizedAppIdentifier]?.let { return it }
        return normalizedAppIdentifier
            .substringAfterLast('.')
            .takeIf { it.isNotBlank() }
            ?: "其他"
    }
}
