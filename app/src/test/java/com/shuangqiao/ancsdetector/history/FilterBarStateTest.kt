package com.shuangqiao.ancsdetector.history

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FilterBarStateTest {

    @Test
    fun `default state has no selection`() {
        val state = FilterBarState.default()
        assertEquals(FilterSelection.All, state.selection)
        assertTrue(state.matches(SMS_RECORD))
        assertTrue(state.matches(WECHAT_RECORD))
        assertTrue(state.matches(OTP_RECORD))
    }

    @Test
    fun `selecting otp filters only otp records`() {
        val state = FilterBarState().selectOtp()
        assertEquals(FilterSelection.Otp, state.selection)
        assertTrue(state.matches(OTP_RECORD))
        assertFalse(state.matches(WECHAT_RECORD))
        assertFalse(state.matches(SMS_RECORD))
    }

    @Test
    fun `tapping otp again clears selection back to all`() {
        val state = FilterBarState().selectOtp().selectOtp()
        assertEquals(FilterSelection.All, state.selection)
    }

    @Test
    fun `selectAll clears any filter and shows every record`() {
        val state = FilterBarState().selectWechat().selectAll()
        assertEquals(FilterSelection.All, state.selection)
        assertTrue(state.matches(SMS_RECORD))
        assertTrue(state.matches(WECHAT_RECORD))
        assertTrue(state.matches(OTP_RECORD))
    }

    @Test
    fun `selecting wechat filters only wechat records`() {
        val state = FilterBarState().selectWechat()
        assertEquals(FilterSelection.Wechat, state.selection)
        assertTrue(state.matches(WECHAT_RECORD))
        assertFalse(state.matches(SMS_RECORD))
        assertFalse(state.matches(OTP_RECORD))
    }

    @Test
    fun `tapping wechat again clears selection back to all`() {
        val state = FilterBarState().selectWechat().selectWechat()
        assertEquals(FilterSelection.All, state.selection)
    }

    @Test
    fun `restore defaults to all when preferences empty`() {
        val state = FilterBarState.restore(FilterBarPreferences())
        assertEquals(FilterSelection.All, state.selection)
    }

    @Test
    fun `restore restores wechat active filter after restart`() {
        val state = FilterBarState.restore(
            FilterBarPreferences(activeFilter = FilterBarState.ACTIVE_FILTER_WECHAT),
        )
        assertEquals(FilterSelection.Wechat, state.selection)
        assertTrue(state.matches(WECHAT_RECORD))
        assertFalse(state.matches(SMS_RECORD))
    }

    @Test
    fun `restore restores otp active filter after restart`() {
        val state = FilterBarState.restore(
            FilterBarPreferences(activeFilter = FilterBarState.ACTIVE_FILTER_OTP),
        )
        assertEquals(FilterSelection.Otp, state.selection)
    }

    @Test
    fun `custom chip asks to pick a source when nothing is bound`() {
        assertEquals(CustomChipAction.PICK_SOURCE, FilterBarState().customChipAction())
    }

    @Test
    fun `custom chip applies bound source directly when bound but inactive`() {
        val state = FilterBarState(
            customSource = AppSource("com.apple.MobileSMS", "短信"),
            selection = FilterSelection.All,
        )

        assertEquals(CustomChipAction.APPLY_BOUND, state.customChipAction())
    }

    @Test
    fun `custom chip offers rebinding when it is already active`() {
        val source = AppSource("com.apple.MobileSMS", "短信")
        val state = FilterBarState(
            customSource = source,
            selection = FilterSelection.Custom(source),
        )

        assertEquals(CustomChipAction.REBIND, state.customChipAction())
    }

    @Test
    fun `activeFilterOf maps each selection to a persistable key name`() {
        assertEquals(null, FilterBarState.activeFilterOf(FilterSelection.All))
        assertEquals(FilterBarState.ACTIVE_FILTER_OTP, FilterBarState.activeFilterOf(FilterSelection.Otp))
        assertEquals(FilterBarState.ACTIVE_FILTER_WECHAT, FilterBarState.activeFilterOf(FilterSelection.Wechat))
        val custom = AppSource("com.a.b", "B")
        assertEquals(FilterBarState.ACTIVE_FILTER_CUSTOM, FilterBarState.activeFilterOf(FilterSelection.Custom(custom)))
    }

    @Test
    fun `picking a custom source binds and filters it`() {
        val source = AppSource("com.awesome.feishu", "飞书")
        val state = FilterBarState().pickCustom(source)
        assertEquals(source, state.customSource)
        assertEquals(FilterSelection.Custom(source), state.selection)
        assertTrue(state.matches(recordOf(source.appIdentifier, otp = null)))
        assertFalse(state.matches(SMS_RECORD))
    }

    @Test
    fun `custom binding survives switching to another filter`() {
        // 关键回归：切换筛选不得丢失自定义绑定（此前绑定只在 selection==Custom 时持久化而丢失）。
        val source = AppSource("com.laiwang.DingTalk", "钉钉")
        val state = FilterBarState().pickCustom(source).selectAll()
        assertEquals(source, state.customSource)
        assertEquals(FilterSelection.All, state.selection)
    }

    @Test
    fun `clearCustom keeps the binding for quick reuse`() {
        val source = AppSource("com.laiwang.DingTalk", "钉钉")
        val state = FilterBarState().pickCustom(source).clearCustom()
        assertEquals(source, state.customSource)
        assertEquals(FilterSelection.All, state.selection)
    }

    @Test
    fun `unsetCustom removes the binding`() {
        val source = AppSource("com.laiwang.DingTalk", "钉钉")
        val state = FilterBarState().pickCustom(source).unsetCustom()
        assertEquals(null, state.customSource)
        assertEquals(FilterSelection.All, state.selection)
    }

    @Test
    fun `unsetCustom returns to all only when the custom filter is active`() {
        val source = AppSource("com.laiwang.DingTalk", "钉钉")
        val state = FilterBarState(
            customSource = source,
            selection = FilterSelection.Custom(source),
        ).unsetCustom()

        assertEquals(null, state.customSource)
        assertEquals(FilterSelection.All, state.selection)
    }

    @Test
    fun `unsetCustom preserves otp wechat and all selections`() {
        val source = AppSource("com.laiwang.DingTalk", "钉钉")
        val selections = listOf(
            FilterSelection.Otp,
            FilterSelection.Wechat,
            FilterSelection.All,
        )

        selections.forEach { selection ->
            val state = FilterBarState(customSource = source, selection = selection).unsetCustom()
            assertEquals(null, state.customSource)
            assertEquals(selection, state.selection)
        }
    }

    @Test
    fun `custom source cannot occupy the locked wechat key`() {
        val state = FilterBarState().pickCustom(AppSource(HistorySourceResolver.WECHAT_APP_IDENTIFIER, "微信"))
        assertEquals(null, state.customSource)
        assertEquals(FilterSelection.All, state.selection)
    }

    @Test
    fun `restore keeps custom binding even when last filter was wechat`() {
        // 重启后即使上次选中的是微信，自定义绑定也必须保留并展示。
        val state = FilterBarState.restore(
            FilterBarPreferences(
                customAppIdentifier = "com.laiwang.DingTalk",
                activeFilter = FilterBarState.ACTIVE_FILTER_WECHAT,
            ),
        )
        assertEquals("com.laiwang.DingTalk", state.customSource?.appIdentifier)
        assertEquals("钉钉", state.customSource?.label)
        assertEquals(FilterSelection.Wechat, state.selection)
    }

    @Test
    fun `restore returns to custom filter when it was the active one`() {
        val state = FilterBarState.restore(
            FilterBarPreferences(
                customAppIdentifier = "com.laiwang.DingTalk",
                activeFilter = FilterBarState.ACTIVE_FILTER_CUSTOM,
            ),
        )
        assertEquals(FilterSelection.Custom(AppSource("com.laiwang.DingTalk", "钉钉")), state.selection)
    }

    @Test
    fun `restore ignores legacy custom binding that collided with locked wechat`() {
        val state = FilterBarState.restore(
            FilterBarPreferences(
                customAppIdentifier = HistorySourceResolver.WECHAT_APP_IDENTIFIER,
                activeFilter = FilterBarState.ACTIVE_FILTER_CUSTOM,
            ),
        )
        assertEquals(null, state.customSource)
        assertEquals(FilterSelection.All, state.selection)
    }

    @Test
    fun `candidates exclude locked wechat and merge presets with history`() {
        val history = listOf(
            AppSource("com.tencent.xin", "微信"),
            AppSource("com.some.new.app", "新App"),
        )
        val candidates = FilterBarState().customCandidates(history)
        assertFalse(candidates.any { it.appIdentifier == HistorySourceResolver.WECHAT_APP_IDENTIFIER })
        assertTrue(candidates.any { it.appIdentifier == "com.some.new.app" })
        assertEquals(candidates.size, candidates.distinctBy { it.appIdentifier }.size)
    }

    @Test
    fun `labelForApp prefers preset label then bundle tail`() {
        assertEquals("钉钉", FilterBarState.labelForApp("com.laiwang.DingTalk"))
        assertEquals("微信", FilterBarState.labelForApp(HistorySourceResolver.WECHAT_APP_IDENTIFIER))
        assertEquals("B", FilterBarState.labelForApp("com.unknown.B"))
    }

    private companion object {
        val SMS_RECORD = recordOf(HistorySourceResolver.MOBILE_SMS_APP_IDENTIFIER, otp = null)
        val WECHAT_RECORD = recordOf(HistorySourceResolver.WECHAT_APP_IDENTIFIER, otp = null)
        val OTP_RECORD = recordOf("com.apple.mobilesms", otp = "123456")

        fun recordOf(appIdentifier: String, otp: String? = "123456"): HistoryRecord =
            HistoryRecord(
                id = appIdentifier,
                timestampMillis = 0,
                appIdentifier = appIdentifier,
                source = "来源",
                title = "标题",
                body = "正文",
                otp = otp,
            )
    }
}