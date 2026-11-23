package com.shuangqiao.ancsdetector.history

import org.junit.Assert.assertEquals
import org.junit.Test

class SourceDialogPolicyTest {
    private val candidates = listOf(
        AppSource("com.apple.MobileSMS", "短信"),
        AppSource("com.tencent.mqq", "QQ"),
        AppSource("com.bytedance.lark", "飞书"),
    )

    @Test
    fun `no binding yields no checked item`() {
        assertEquals(-1, SourceDialogPolicy.checkedItemIndex(candidates, null, showClear = true))
        assertEquals(-1, SourceDialogPolicy.checkedItemIndex(candidates, null, showClear = false))
    }

    @Test
    fun `checked item is resolved by appIdentifier not by label`() {
        // label 故意与候选不同（重名/翻译差异），仍须按 identifier 命中。
        val bound = AppSource("com.bytedance.lark", "Lark (translated)")
        assertEquals(2, SourceDialogPolicy.checkedItemIndex(candidates, bound, showClear = false))
    }

    @Test
    fun `clear row shifts checked item by one`() {
        val bound = AppSource("com.apple.MobileSMS", "短信")
        assertEquals(0, SourceDialogPolicy.checkedItemIndex(candidates, bound, showClear = false))
        assertEquals(1, SourceDialogPolicy.checkedItemIndex(candidates, bound, showClear = true))
    }

    @Test
    fun `bound source missing from candidates yields no checked item`() {
        val bound = AppSource("com.unknown.app", "未知")
        assertEquals(-1, SourceDialogPolicy.checkedItemIndex(candidates, bound, showClear = true))
    }
}