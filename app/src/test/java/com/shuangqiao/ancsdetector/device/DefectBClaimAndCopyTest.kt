package com.shuangqiao.ancsdetector.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 复审 193650 P1-D / P1-E：认领保持 + 文案不谎称的隔离测试。
 */
class DefectBClaimAndCopyTest {
    private val addr = "AA:BB:CC:DD:EE:FF"
    private val op = 7L
    private val t0 = 1_700_000_000_000L

    private fun sourceFile(relativePath: String): File {
        val m = File("src/main/$relativePath")
        return if (m.exists()) m else File("app/src/main/$relativePath")
    }

    @Test
    fun `P1-D in-flight connection claim is kept intact through reconciliation`() {
        // debtClaimPending 表示用户连接层正在接管；收口仍配对时必须保持 claim，不重挂补连。
        val state = UnpairState(
            phase = UnpairPhase.AWAITING_STRONG, address = addr, operationId = op,
            requestWishVersion = 3L, openedAtMillis = t0,
            acceptance = RemovalAcceptance.REJECTED,
            debt = true, debtWishVersion = 0L, // 0 是合法代次
            debtClaimPending = true, debtClaimWishVersion = 3L,
            nextCheckAtMillis = t0 + 1_000L,
        )
        val tr = UnpairStateModel.onStaleTransactionSuperseded(
            state,
            BondReading(BondEvidence.BONDED_CONFIRMED, addr, op, 3L, t0 + 5_000L, true, 1L, "i"),
            t0 + 10_000L,
            expectedInstanceId = "i", expectedRequestId = 1L,
        )
        assertFalse(tr.refused)
        assertTrue("in-flight claim must be kept", tr.state.debtClaimPending)
        assertEquals("claim wish version must be kept", 3L, tr.state.debtClaimWishVersion)
        assertTrue("must NOT arm RESTORE_DEBT while user connection is being taken over",
            tr.state.deferred.isEmpty)
    }

    @Test
    fun `P1-E refused copy no longer claims pairing is intact`() {
        for (locale in listOf("values", "values-en", "values-es", "values-fr")) {
            val s = sourceFile("res/$locale/strings.xml").readText()
            val line = s.lines().first { it.contains("name=\"unpair_device_refused_message\"") }
            assertFalse("$locale must not claim pairing intact: $line",
                line.contains("配对仍然完好") || line.contains("is intact") ||
                    line.contains("sigue intacta") || line.contains("est intact"))
        }
    }

    @Test
    fun `P1-E UNREADABLE_STATE maps to its own honest message not aborted`() {
        val text = UnpairOutcomeRenderer.render(
            UnpairRunOutcome.UNREADABLE_STATE("x"),
            UnpairStringProvider { name, _ -> name },
            "iPhone",
        )
        assertEquals(UnpairOutcomeMessage.UNREADABLE_STATE.resourceName, text)
    }

    @Test
    fun `P1-E UNREADABLE_STATE does not throw recovery-unavailable exception`() {
        val src = sourceFile("java/com/shuangqiao/ancsdetector/MainViewModel.kt").readText()
        // 复审 201645：编排抽到 UnpairDriver，MainViewModel 只按 driver 的结构化结果决定。
        // 只有 NOT_SAVED（确认未提交系统解绑）才抛 RecoveryRecordUnavailableException。
        val start = src.indexOf("val result = driver.run")
        val end = src.indexOf("UnpairAttempt(result.outcome)", start)
        val segment = src.substring(start, end)
        assertTrue("only NOT_SAVED maps to recovery-unavailable exception",
            segment.contains("UnpairRunOutcome.NOT_SAVED") &&
                segment.contains("RecoveryRecordUnavailableException"))
        assertFalse("UNREADABLE_STATE must NOT be folded into the 'not executed' exception",
            segment.contains("UnpairRunOutcome.UNREADABLE_STATE"))
    }
}
