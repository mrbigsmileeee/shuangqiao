package com.shuangqiao.ancsdetector.device

import org.junit.Assert.assertEquals
import org.junit.Test

/** 004249：异步保存回执的迟到/失败/连续选择决策，纯策略确定性测试。 */
class DeviceMemorySaveReceiptPolicyTest {
    @Test fun successfulCurrentReceiptCommits() {
        assertEquals("成功且 generation 匹配才提交",
            DeviceMemorySaveReceiptPolicy.Decision.COMMIT,
            DeviceMemorySaveReceiptPolicy.decide(true, 5L, 5L))
    }

    @Test fun lateReceiptFromPreviousSelectionIsDiscarded() {
        // 用户先选 A(gen=5)，再选 B(gen=6)；A 的回执晚到必须丢弃，不能覆盖 B。
        assertEquals("迟到回执必须丢弃，否则会覆盖新目标",
            DeviceMemorySaveReceiptPolicy.Decision.DISCARD_STALE,
            DeviceMemorySaveReceiptPolicy.decide(true, 5L, 6L))
    }

    @Test fun failedSaveNeverCommitsEvenIfGenerationMatches() {
        assertEquals("保存失败即使 generation 匹配也不能提交",
            DeviceMemorySaveReceiptPolicy.Decision.DISCARD_FAILED,
            DeviceMemorySaveReceiptPolicy.decide(false, 5L, 5L))
    }

    @Test fun failedAndStalePrefersFailed() {
        // 失败优先判定：避免把"失败且过期"误当普通过期而掩盖失败。
        assertEquals("失败优先于过期",
            DeviceMemorySaveReceiptPolicy.Decision.DISCARD_FAILED,
            DeviceMemorySaveReceiptPolicy.decide(false, 5L, 6L))
    }
}
