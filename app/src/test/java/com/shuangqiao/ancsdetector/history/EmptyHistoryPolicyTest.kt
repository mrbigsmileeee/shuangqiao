package com.shuangqiao.ancsdetector.history

import org.junit.Assert.assertEquals
import org.junit.Test

class EmptyHistoryPolicyTest {
    private val custom = FilterSelection.Custom(AppSource("com.apple.MobileSMS", "短信"))

    @Test
    fun `search query wins over any selection`() {
        assertEquals(EmptyHistoryKind.SEARCH, EmptyHistoryPolicy.kind(custom, "95566"))
        assertEquals(EmptyHistoryKind.SEARCH, EmptyHistoryPolicy.kind(FilterSelection.All, "abc"))
    }

    @Test
    fun `all selection shows generic empty text`() {
        assertEquals(EmptyHistoryKind.ALL, EmptyHistoryPolicy.kind(FilterSelection.All, ""))
    }

    @Test
    fun `custom source selection shows source-specific empty text`() {
        assertEquals(EmptyHistoryKind.CUSTOM_SOURCE, EmptyHistoryPolicy.kind(custom, ""))
    }

    @Test
    fun `otp and wechat selections keep existing category empty text`() {
        assertEquals(EmptyHistoryKind.FILTERED, EmptyHistoryPolicy.kind(FilterSelection.Otp, ""))
        assertEquals(EmptyHistoryKind.FILTERED, EmptyHistoryPolicy.kind(FilterSelection.Wechat, ""))
    }
}