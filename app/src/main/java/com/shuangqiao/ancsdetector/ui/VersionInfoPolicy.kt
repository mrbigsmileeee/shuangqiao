package com.shuangqiao.ancsdetector.ui

/**
 * 版本信息展示策略（纯函数，便于 JVM 单测）。
 *
 * 隐私底线①：本应用不声明 INTERNET 权限、不联网。因此"更新选项"只展示当前版本与获取渠道
 * 说明，绝不做应用内检查/下载。这里只负责把版本字符串格式化为安全的展示文本，
 * 不接触网络、不读取任何凭据。
 */
object VersionInfoPolicy {
    /** 把 versionName 规范为展示文本；null/空白时给出占位，避免界面出现空白。 */
    fun displayVersion(versionName: String?): String =
        versionName?.trim()?.takeIf { it.isNotEmpty() } ?: "unknown"

    /**
     * 更新说明是否应包含"不联网"提示。任何非空展示都带上该提示，
     * 以免用户误以为点按会触发联网检查。
     */
    fun includeOfflineNotice(displayVersion: String): Boolean = displayVersion.isNotEmpty()
}
