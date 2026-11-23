package com.shuangqiao.ancsdetector.history

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HistorySerializerTest {
    @Test
    fun `binary round trip preserves unicode newlines quotes long bodies and otp`() {
        val records = listOf(
            record(
                id = "otp",
                source = "豆瓣",
                title = "登录“提醒”",
                body = "第一行\n第二行 ${"长内容".repeat(200)}",
                otp = "246813",
                kind = HistoryKind.OTP,
            ),
            record(id = "message", source = "微信", title = "项目群", body = "普通消息", otp = null),
        )

        val encoded = HistorySerializer.encode(records)

        assertEquals(records, HistorySerializer.decode(encoded))
        assertArrayEquals(byteArrayOf('S'.code.toByte(), 'Q'.code.toByte(), 'H'.code.toByte(), '1'.code.toByte()), encoded.copyOfRange(0, 4))
        assertEquals(HistorySerializer.VERSION.toInt(), encoded[4].toInt())
    }

    @Test
    fun `malformed inputs return an empty list instead of throwing`() {
        val valid = HistorySerializer.encode(listOf(record(id = "one")))
        val wrongMagic = valid.copyOf().also { it[0] = 'X'.code.toByte() }
        val wrongVersion = valid.copyOf().also { it[4] = 99.toByte() }
        val truncated = valid.copyOf(valid.size - 2)
        val garbage = byteArrayOf(7, 3, 9, 1, 4, 8)

        listOf(byteArrayOf(), wrongMagic, wrongVersion, truncated, garbage).forEach { input ->
            assertTrue(HistorySerializer.decode(input).isEmpty())
        }
    }

    @Test
    fun `unknown kind byte falls back to message`() {
        val encoded = HistorySerializer.encode(listOf(record(id = "one", otp = "246813", kind = HistoryKind.OTP)))
        // The pinned flag is now the final byte; the kind byte is immediately before it.
        encoded[encoded.lastIndex - 1] = 99.toByte()

        val decoded = HistorySerializer.decode(encoded)

        assertEquals(HistoryKind.MESSAGE, decoded.single().kind)
    }

    @Test
    fun `legacy version one payload decodes with pinned defaulting to false`() {
        // An older build wrote history without a pinned flag (VERSION = 1). The decoder must still
        // load it instead of rejecting it, defaulting pinned to false (rework: pin persistence v2).
        val v2 = HistorySerializer.encode(listOf(record(id = "one", otp = "246813", kind = HistoryKind.OTP)))
        val v1 = v2.copyOf(v2.size - 1).also { it[4] = 1 }

        val decoded = HistorySerializer.decode(v1)

        assertEquals(1, decoded.size)
        assertEquals("one", decoded.single().id)
        assertFalse(decoded.single().pinned)
    }

    private fun record(
        id: String,
        source: String = "来源",
        title: String = "标题",
        body: String = "正文",
        otp: String? = null,
        kind: HistoryKind = HistoryKind.fromOtp(otp),
    ) = HistoryRecord(
        id = id,
        appIdentifier = "com.example.app",
        source = source,
        title = title,
        body = body,
        otp = otp,
        timestampMillis = 123_456L,
        kind = kind,
    )
}
