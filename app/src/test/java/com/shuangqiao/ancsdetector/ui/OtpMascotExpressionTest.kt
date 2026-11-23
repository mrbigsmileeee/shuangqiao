package com.shuangqiao.ancsdetector.ui

import com.shuangqiao.ancsdetector.history.HistoryRecord
import com.shuangqiao.ancsdetector.service.ClipboardCopyState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class OtpMascotExpressionTest {
    private val record = HistoryRecord(
        id = "mascot-test", appIdentifier = "com.apple.MobileSMS", source = "测试来源",
        title = "测试通知", body = "测试内容", otp = "246813", timestampMillis = 1000L,
    )

    @Test fun `empty card has wide open waiting eyes`() {
        assertEquals(OtpMascotExpression.WAITING, OtpMascotExpression.forCard(OtpCardState.Empty))
    }

    @Test fun `received eyes stay closed for every active countdown tick`() {
        (120 downTo 1).forEach { seconds ->
            assertEquals(OtpMascotExpression.RECEIVED,
                OtpMascotExpression.forCard(OtpCardState.Active(record, seconds)))
        }
    }

    @Test fun `expired card has neutral drooping eyes not received feedback`() {
        val result = OtpMascotExpression.forCard(OtpCardState.Expired(record))
        assertEquals(OtpMascotExpression.EXPIRED, result)
        assertNotEquals(OtpMascotExpression.RECEIVED, result)
    }

    @Test fun `clearing a received record returns to wide open eyes`() {
        val states = listOf(OtpCardState.Empty, OtpCardState.Active(record, 120), OtpCardState.Empty)
        assertEquals(listOf(OtpMascotExpression.WAITING, OtpMascotExpression.RECEIVED, OtpMascotExpression.WAITING),
            states.map(OtpMascotExpression::forCard))
    }

    @Test fun `new code closes eyes again after expiry`() {
        val states = listOf(OtpCardState.Active(record, 1), OtpCardState.Expired(record),
            OtpCardState.Active(record.copy(id = "next", otp = "135790"), 120))
        assertEquals(listOf(OtpMascotExpression.RECEIVED, OtpMascotExpression.EXPIRED, OtpMascotExpression.RECEIVED),
            states.map(OtpMascotExpression::forCard))
    }

    @Test fun `closed eyes last until the existing clipboard expiry boundary`() {
        val active = ClipboardCopyState.Active(1L, record.otp!!, 1000L, 121000L)
        assertEquals(OtpMascotExpression.RECEIVED,
            OtpMascotExpression.forCard(cardState(record, active, 120999L)))
        assertEquals(OtpMascotExpression.EXPIRED,
            OtpMascotExpression.forCard(cardState(record, active, 121000L)))
    }

    @Test fun `restored historical code is not mistaken for a freshly received active code`() {
        assertEquals(OtpMascotExpression.EXPIRED,
            OtpMascotExpression.forCard(cardState(record, ClipboardCopyState.Idle, 200000L)))
    }
}