package com.shuangqiao.ancsdetector.history

/** 历史列表空态的分类（纯逻辑，UI 层据此选择字符串资源）。 */
enum class EmptyHistoryKind {
    /** 有搜索词：优先显示「搜索无结果」。 */
    SEARCH,

    /** 无筛选：通用空态。 */
    ALL,

    /** 正在筛自定义来源：显示「该来源暂无记录」。 */
    CUSTOM_SOURCE,

    /** 验证码 / 微信等其他筛选：原有分类空态。 */
    FILTERED,
}

object EmptyHistoryPolicy {
    fun kind(selection: FilterSelection, searchQuery: String): EmptyHistoryKind = when {
        searchQuery.isNotBlank() -> EmptyHistoryKind.SEARCH
        selection == FilterSelection.All -> EmptyHistoryKind.ALL
        selection is FilterSelection.Custom -> EmptyHistoryKind.CUSTOM_SOURCE
        else -> EmptyHistoryKind.FILTERED
    }
}