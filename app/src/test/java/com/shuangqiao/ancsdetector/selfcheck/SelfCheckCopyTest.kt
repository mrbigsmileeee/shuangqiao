package com.shuangqiao.ancsdetector.selfcheck

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SelfCheckCopyTest {

    private val forbidden = listOf("ANCS", "GATT", "UID", "退避", "重连风暴", "PEER_USER", "订阅")

    private val allResults = listOf(
        SelfCheckResult.AllGood,
        SelfCheckResult.AdviseEnableBluetooth,
        SelfCheckResult.AdviseGrantPermission,
        SelfCheckResult.AdviseSetup,
        SelfCheckResult.AdviseRetry,
        SelfCheckResult.AdviseRePair,
        SelfCheckResult.AdviseCheckIphoneForeground,
    )

    @Test
    fun `all result copies avoid technical terms`() {
        allResults.forEach { result ->
            val copy = SelfCheckCopy.forResult(result)
            forbidden.forEach { term ->
                assertFalse("copy for $result must not contain $term: $copy", copy.contains(term, true))
            }
        }
    }

    @Test
    fun `repair copy mentions repai without technical terms`() {
        val copy = SelfCheckCopy.forResult(SelfCheckResult.AdviseRePair)
        assertTrue(copy.contains("重新配对"))
        forbidden.forEach { term -> assertFalse(copy.contains(term, true)) }
    }

    @Test
    fun `foreground copy suggests lock screen without mentioning repai`() {
        val copy = SelfCheckCopy.forResult(SelfCheckResult.AdviseCheckIphoneForeground)
        assertTrue(copy.contains("锁屏"))
        assertFalse(copy.contains("重新配对"))
    }
}