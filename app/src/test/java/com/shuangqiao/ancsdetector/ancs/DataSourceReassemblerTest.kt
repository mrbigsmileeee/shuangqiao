package com.shuangqiao.ancsdetector.ancs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DataSourceReassemblerTest {
    private fun fullResponse(
        uid: Long,
        appId: String = "com.apple.MobileSMS",
        title: String = "",
        subtitle: String = "",
        message: String = "",
    ): ByteArray {
        val out = mutableListOf<Byte>()
        out += AncsProtocol.COMMAND_ID_GET_NOTIFICATION_ATTRIBUTES.toByte()
        out += (uid and 0xFF).toByte()
        out += ((uid ushr 8) and 0xFF).toByte()
        out += ((uid ushr 16) and 0xFF).toByte()
        out += ((uid ushr 24) and 0xFF).toByte()

        fun attr(id: Int, value: String) {
            val bytes = value.toByteArray(Charsets.UTF_8)
            out += id.toByte()
            out += (bytes.size and 0xFF).toByte()
            out += ((bytes.size ushr 8) and 0xFF).toByte()
            out += bytes.toList()
        }

        attr(AncsProtocol.ATTR_APP_IDENTIFIER, appId)
        attr(AncsProtocol.ATTR_TITLE, title)
        attr(AncsProtocol.ATTR_SUBTITLE, subtitle)
        attr(AncsProtocol.ATTR_MESSAGE, message)
        return out.toByteArray()
    }

    @Test
    fun `parses a single fragment response`() {
        val bytes = fullResponse(0x12345678, message = "123456")
        val result = DataSourceParser.parse(bytes)
        assertTrue(result is DataSourceParser.Result.Complete)
        val response = (result as DataSourceParser.Result.Complete).response
        assertEquals(0x12345678L, response.notificationUid)
        assertEquals("com.apple.MobileSMS", response.appIdentifier())
        assertEquals("123456", response.stringOf(AncsProtocol.ATTR_MESSAGE))
    }

    @Test
    fun `reassembles a response split across multiple fragments`() {
        val bytes = fullResponse(7, message = "Your code 654321")
        val mid = bytes.size / 2
        val reassembler = DataSourceReassembler()

        assertEquals(DataSourceReassembler.Outcome.Incomplete, reassembler.append(bytes.copyOfRange(0, mid)))
        val finalOutcome = reassembler.append(bytes.copyOfRange(mid, bytes.size))

        assertTrue(finalOutcome is DataSourceReassembler.Outcome.Complete)
        val response = (finalOutcome as DataSourceReassembler.Outcome.Complete).response
        assertEquals(7, response.notificationUid)
        assertEquals("Your code 654321", response.stringOf(AncsProtocol.ATTR_MESSAGE))
    }

    @Test
    fun `decodes utf-8 correctly when a multibyte character straddles a fragment boundary`() {
        // "你好" -> UTF-8 bytes E4 BD A0 E5 A5 BD (6 bytes); split inside the first character.
        val bytes = fullResponse(9, title = "你好")
        val splitAt = 3
        val reassembler = DataSourceReassembler()

        reassembler.append(bytes.copyOfRange(0, splitAt))
        val outcome = reassembler.append(bytes.copyOfRange(splitAt, bytes.size))

        assertTrue(outcome is DataSourceReassembler.Outcome.Complete)
        val title = (outcome as DataSourceReassembler.Outcome.Complete).response.stringOf(AncsProtocol.ATTR_TITLE)
        assertEquals("你好", title)
    }

    @Test
    fun `reports overflow when a fragment exceeds the buffer capacity`() {
        val reassembler = DataSourceReassembler(capacity = 4)
        val outcome = reassembler.append(ByteArray(5))
        assertTrue(outcome is DataSourceReassembler.Outcome.Overflow)
    }

    @Test
    fun `reports incomplete when trailing bytes remain after a complete response`() {
        // Trailing bytes that do not yet form a complete attribute keep the parse incomplete; the
        // caller waits for further fragments and the in-flight timeout resets a stuck response.
        val bytes = fullResponse(1) + byteArrayOf(0x00)
        val result = DataSourceParser.parse(bytes)
        assertTrue(result is DataSourceParser.Result.Incomplete)
    }

    @Test
    fun `reports incomplete when an attribute value is shorter than declared`() {
        val bytes = fullResponse(2, message = "abcdef")
        // Drop the last two value bytes so the declared length is not satisfied.
        val truncated = bytes.copyOf(bytes.size - 2)
        val result = DataSourceParser.parse(truncated)
        assertTrue(result is DataSourceParser.Result.Incomplete)
    }

    @Test
    fun `reports malformed when command id is not get notification attributes`() {
        // Only CommandID 0x00 is valid for a Get Notification Attributes result.
        val bytes = fullResponse(1, message = "123456")
        bytes[0] = 0x01.toByte()
        val result = DataSourceParser.parse(bytes)
        assertTrue(result is DataSourceParser.Result.Malformed)
    }

    @Test
    fun `reassembler surfaces a malformed outcome`() {
        val bytes = fullResponse(2, message = "123456")
        bytes[0] = 0x01.toByte()
        val reassembler = DataSourceReassembler()
        val outcome = reassembler.append(bytes)
        assertTrue(outcome is DataSourceReassembler.Outcome.Malformed)
    }

    // ---- Low-cost fix #2: prove reassembly is correct at *every* byte boundary, including inside
    //      multi-byte UTF-8 characters and inside attribute header/length fields. ----

    private fun assertReassembled(bytes: ByteArray, uid: Long, title: String, message: String) {
        val reassembler = DataSourceReassembler()
        reassembler.append(bytes.copyOfRange(0, bytes.size / 2))
        val outcome = reassembler.append(bytes.copyOfRange(bytes.size / 2, bytes.size))
        assertTrue(outcome is DataSourceReassembler.Outcome.Complete)
        val response = (outcome as DataSourceReassembler.Outcome.Complete).response
        assertEquals(uid, response.notificationUid)
        assertEquals(title, response.stringOf(AncsProtocol.ATTR_TITLE))
        assertEquals(message, response.stringOf(AncsProtocol.ATTR_MESSAGE))
    }

    @Test
    fun `reassembles correctly when a multibyte character straddles every single byte boundary`() {
        // Payload mixes a Chinese title (3 bytes each) and an ASCII message so splits land inside
        // UTF-8 sequences as well as between them. Every single byte-boundary split must still
        // decode correctly because the reassembler accumulates raw bytes.
        val title = "验证码"
        val message = "您的验证码是123456"
        val bytes = fullResponse(0x0A0B0C0D, title = title, message = message)
        for (split in 1 until bytes.size) {
            val reassembler = DataSourceReassembler()
            reassembler.append(bytes.copyOfRange(0, split))
            val outcome = reassembler.append(bytes.copyOfRange(split, bytes.size))
            assertTrue("split at $split should be Complete", outcome is DataSourceReassembler.Outcome.Complete)
            val response = (outcome as DataSourceReassembler.Outcome.Complete).response
            assertEquals("split at $split uid", 0x0A0B0C0D, response.notificationUid)
            assertEquals("split at $split title", title, response.stringOf(AncsProtocol.ATTR_TITLE))
            assertEquals("split at $split message", message, response.stringOf(AncsProtocol.ATTR_MESSAGE))
        }
    }

    @Test
    fun `reassembles from per-byte fragments`() {
        val title = "你好世界"
        val message = "code 654321"
        val bytes = fullResponse(42, title = title, message = message)
        val reassembler = DataSourceReassembler()
        for (i in bytes.indices) {
            reassembler.append(byteArrayOf(bytes[i]))
        }
        val outcome = reassembler.append(byteArrayOf()) // finalise with an empty tail fragment
        assertTrue(outcome is DataSourceReassembler.Outcome.Complete)
        val response = (outcome as DataSourceReassembler.Outcome.Complete).response
        assertEquals(42, response.notificationUid)
        assertEquals(title, response.stringOf(AncsProtocol.ATTR_TITLE))
        assertEquals(message, response.stringOf(AncsProtocol.ATTR_MESSAGE))
    }

    @Test
    fun `reassembles when split inside an attribute header and length field`() {
        // fullResponse layout: [cmd(1)][uid(4)][appId attr][title attr][subtitle attr][message attr].
        // A split inside the title attribute's id/length header (offset 6 is inside the first
        // attribute's length field) must not corrupt the result.
        val title = "验证码"
        val message = "您的验证码是123456"
        val bytes = fullResponse(7, title = title, message = message)

        // Split points inside the first attribute's (id + 2-byte length) header region.
        for (split in 5..8) {
            val reassembler = DataSourceReassembler()
            reassembler.append(bytes.copyOfRange(0, split))
            val outcome = reassembler.append(bytes.copyOfRange(split, bytes.size))
            assertTrue("split $split should be Complete", outcome is DataSourceReassembler.Outcome.Complete)
            val response = (outcome as DataSourceReassembler.Outcome.Complete).response
            assertEquals("split $split title", title, response.stringOf(AncsProtocol.ATTR_TITLE))
            assertEquals("split $split message", message, response.stringOf(AncsProtocol.ATTR_MESSAGE))
        }
    }
}
