package com.shuangqiao.ancsdetector.history

import com.shuangqiao.ancsdetector.device.StringPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 持久化闭环回归（Codex 复核要求）：
 * 绑定来源 → 切到「全部」 → 经 Store 写入/读回 → restore 恢复状态 →
 * 确认绑定仍在、选中态为 All、点击意图为 APPLY_BOUND → 再应用后筛选正确。
 */
class FilterBarPersistenceRegressionTest {
    private val source = AppSource("com.apple.MobileSMS", "短信")

    private fun record(appIdentifier: String, otp: String? = "123456") = HistoryRecord(
        appIdentifier = appIdentifier,
        source = appIdentifier,
        title = "",
        body = "",
        otp = otp,
        timestampMillis = 1_000L,
    )

    @Test
    fun `bound source survives all-filter persistence and reapplies correctly`() {
        val store = PreferencesFilterBarStore(FakeStringPreferences())

        // 1) 绑定来源，然后切到「全部」：绑定必须保留、选中态必须变为 All。
        val bound = FilterBarState().pickCustom(source)
        val all = bound.selectAll()
        assertEquals(FilterSelection.All, all.selection)
        assertEquals(source.appIdentifier, all.customSource?.appIdentifier)
        assertTrue(all.matches(record("com.tencent.mqq")))

        // 2) 按 ViewModel 的持久化口径，用真实 PreferencesFilterBarStore 写入并读回
        //    （底层为内存 FakeStringPreferences，验证持久化协议，不是 SharedPreferences 落盘）。
        store.write(
            FilterBarPreferences(
                customAppIdentifier = all.customSource?.appIdentifier,
                activeFilter = FilterBarState.activeFilterOf(all.selection),
            ),
        )
        val read = store.read()
        assertEquals(source.appIdentifier, read.customAppIdentifier)
        assertNull(read.activeFilter) // All 不写 activeFilter

        // 3) 按持久化偏好恢复状态（状态恢复逻辑等效，非真正的杀进程读回）。
        val restored = FilterBarState.restore(read)
        assertEquals(source.appIdentifier, restored.customSource?.appIdentifier)
        assertEquals(FilterSelection.All, restored.selection)

        // 4) 切回已绑定来源的点击意图：直接应用，不弹窗。
        assertEquals(CustomChipAction.APPLY_BOUND, restored.customChipAction())

        // 5) 应用后筛选正确：只保留该来源，其余来源被排除。
        val applied = restored.pickCustom(restored.customSource!!)
        assertEquals(FilterSelection.Custom(restored.customSource!!), applied.selection)
        assertTrue(applied.matches(record(source.appIdentifier)))
        assertFalse(applied.matches(record("com.tencent.mqq")))
        assertEquals(CustomChipAction.REBIND, applied.customChipAction())
    }

    private class FakeStringPreferences : StringPreferences {
        private val values = mutableMapOf<String, String?>()

        override fun getString(key: String): String? = values[key]

        override fun putString(key: String, value: String?) {
            values[key] = value
        }

        override fun remove(vararg keys: String) {
            keys.forEach { values.remove(it) }
        }
    }
}