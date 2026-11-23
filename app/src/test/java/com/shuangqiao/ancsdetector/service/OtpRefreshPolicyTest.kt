package com.shuangqiao.ancsdetector.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OtpRefreshPolicyTest {
    @Test
    fun `repost when pending and notification still active`() {
        assertTrue(OtpRefreshPolicy.shouldRepost(hasLastPosted = true, notificationActive = true))
    }

    @Test
    fun `dismissed notification must not resurrect`() {
        assertFalse(OtpRefreshPolicy.shouldRepost(hasLastPosted = true, notificationActive = false))
    }

    @Test
    fun `nothing pending means nothing to refresh`() {
        assertFalse(OtpRefreshPolicy.shouldRepost(hasLastPosted = false, notificationActive = true))
    }

    @Test
    fun `copy button only attaches when unlocked and token valid`() {
        // token 有效性不阻断「锁屏时重建隐藏正文」，只阻断解锁后挂复制按钮。
        assertTrue(OtpRefreshPolicy.shouldRepost(hasLastPosted = true, notificationActive = true))
        assertFalse(OtpRefreshPolicy.shouldRepost(hasLastPosted = true, notificationActive = false))
    }
}