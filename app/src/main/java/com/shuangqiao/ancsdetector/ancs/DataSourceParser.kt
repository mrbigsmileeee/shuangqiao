package com.shuangqiao.ancsdetector.ancs

/**
 * Parses a single, fully received Data Source response (ANCS Get Notification Attributes result).
 *
 * Wire layout:
 *   CommandID (1) | NotificationUID (4, LE) | [ AttributeID (1) | AttributeLength (2, LE) | AttributeValue (Length) ]*
 *
 * Strictness (per contract #3 and review rework A):
 *  - A response is only [Result.Complete] when *all four* requested attributes
 *    (AppIdentifier, Title, Subtitle, Message) are present AND the buffer is fully consumed
 *    (pos == end). A buffer holding the 5-byte header, or 1/2/3 attributes, or a partial attribute,
 *    yields [Result.Incomplete] so the caller keeps waiting for more GATT fragments.
 *  - A non-zero CommandID is [Result.Malformed] (only 0x00 is valid for this response).
 *  - The parser never logs raw bytes; callers must likewise avoid surfacing sensitive content.
 */
object DataSourceParser {
    sealed interface Result {
        data class Complete(val response: DataSourceResponse) : Result
        object Incomplete : Result
        object Malformed : Result
    }

    /** The exact attribute set our fixed Get Notification Attributes request asks for. */
    private val REQUIRED_ATTRIBUTE_IDS = setOf(
        AncsProtocol.ATTR_APP_IDENTIFIER,
        AncsProtocol.ATTR_TITLE,
        AncsProtocol.ATTR_SUBTITLE,
        AncsProtocol.ATTR_MESSAGE,
    )

    fun parse(bytes: ByteArray, startIndex: Int = 0): Result {
        var pos = startIndex
        val end = bytes.size

        // 5-byte header: CommandID (1) + NotificationUID (4, LE).
        if (end - pos < 5) return Result.Incomplete

        val commandId = bytes[pos].toInt() and 0xFF
        if (commandId != AncsProtocol.COMMAND_ID_GET_NOTIFICATION_ATTRIBUTES) return Result.Malformed
        pos += 1
        val uid = readLittleEndianInt(bytes, pos)
        pos += 4

        val attributes = mutableListOf<DataSourceAttribute>()
        val seen = mutableSetOf<Int>()
        while (pos < end) {
            // Need AttributeID (1) + AttributeLength (2) before a value can begin.
            if (end - pos < 3) return Result.Incomplete
            val attributeId = bytes[pos].toInt() and 0xFF
            pos += 1
            val length = readLittleEndianShort(bytes, pos)
            pos += 2
            if (length < 0 || end - pos < length) return Result.Incomplete
            val value = bytes.copyOfRange(pos, pos + length)
            pos += length
            attributes += DataSourceAttribute(attributeId, value)
            seen += attributeId
        }

        // Only complete once every requested attribute is present and the buffer is consumed.
        return if (seen.containsAll(REQUIRED_ATTRIBUTE_IDS)) {
            Result.Complete(DataSourceResponse(commandId, uid, attributes))
        } else {
            Result.Incomplete
        }
    }

    private fun readLittleEndianInt(bytes: ByteArray, offset: Int): Long =
        (bytes[offset].toLong() and 0xFF) or
            ((bytes[offset + 1].toLong() and 0xFF) shl 8) or
            ((bytes[offset + 2].toLong() and 0xFF) shl 16) or
            ((bytes[offset + 3].toLong() and 0xFF) shl 24)

    private fun readLittleEndianShort(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8)
}
