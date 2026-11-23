package com.shuangqiao.ancsdetector.history

/**
 * 来源选择弹窗的纯逻辑：按 [AppSource.appIdentifier] 计算当前应勾选的条目。
 *
 * 身份一律用 appIdentifier 比较，绝不使用可能重名、可能随语言变化的 label。
 * 返回值直接作为 AlertDialog 的 checkedItem；-1 表示当前没有可回显的绑定项。
 */
object SourceDialogPolicy {
    /**
     * @param candidates 弹窗中的候选来源（不含「清除自定义来源」项）
     * @param bound 当前绑定的来源；null 表示未绑定
     * @param showClear 弹窗首行是否为「清除自定义来源」占位项
     */
    fun checkedItemIndex(
        candidates: List<AppSource>,
        bound: AppSource?,
        showClear: Boolean,
    ): Int {
        if (bound == null) return -1
        val index = candidates.indexOfFirst { it.appIdentifier == bound.appIdentifier }
        if (index < 0) return -1
        return index + if (showClear) 1 else 0
    }
}