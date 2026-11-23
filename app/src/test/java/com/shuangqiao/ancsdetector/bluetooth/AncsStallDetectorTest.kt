package com.shuangqiao.ancsdetector.bluetooth

import org.junit.Assert.assertFalse
import org.junit.Test

class AncsStallDetectorTest {
    private val detector = AncsStallDetector()

    @Test
    fun `notification silence is never proof of stalled connection`() {
        val baseline = 1_000_000L
        for (elapsed in listOf(0L, 10 * 60_000L, 24 * 60 * 60_000L)) {
            assertFalse(detector.shouldRebuild(baseline, 0L, baseline + elapsed))
        }
    }

    @Test
    fun `unknown activity baseline does not rebuild`() {
        assertFalse(detector.shouldRebuild(0L, 0L, Long.MAX_VALUE))
    }
}