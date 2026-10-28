package com.shuangqiao.ancsdetector.history

object HistorySourceResolver {
    private val labels = mapOf(
        "com.apple.MobileSMS" to "短信",
        HistoryStore.WECHAT_APP_IDENTIFIER to "微信",
        HistoryStore.QQ_APP_IDENTIFIER to "QQ",
    )

    fun derive(appIdentifier: String, title: String): String {
        val normalizedTitle = title.trim()
        if (normalizedTitle.isNotEmpty()) return normalizedTitle

        val normalizedAppIdentifier = appIdentifier.trim()
        labels[normalizedAppIdentifier]?.let { return it }
        return normalizedAppIdentifier
            .substringAfterLast('.')
            .takeIf { it.isNotBlank() }
            ?: "其他"
    }
}
