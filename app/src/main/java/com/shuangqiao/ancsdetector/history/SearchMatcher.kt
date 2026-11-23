package com.shuangqiao.ancsdetector.history

/**
 * 通知历史关键字匹配（与来源筛选叠加生效，AND）。
 *
 * - 大小写不敏感、trim 后 contains。
 * - 命中范围：来源、标题、正文、验证码任一字段。
 * - 空查询（含纯空白）恒为 true，等价于不筛选。
 */
fun HistoryRecord.matchesSearch(query: String): Boolean {
    val keyword = query.trim()
    if (keyword.isEmpty()) return true
    return listOfNotNull(source, title, body, otp).any { it.contains(keyword, ignoreCase = true) }
}