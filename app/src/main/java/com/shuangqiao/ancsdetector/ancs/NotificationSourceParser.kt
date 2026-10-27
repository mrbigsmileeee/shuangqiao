package com.shuangqiao.ancsdetector.ancs

object NotificationSourceParser {
    private const val PACKET_SIZE = 8

    fun parse(value: ByteArray): Result<NotificationSourceEvent> = runCatching {
        require(value.size == PACKET_SIZE) {
            "Notification Source packet must be exactly $PACKET_SIZE bytes; was ${value.size}"
        }

        NotificationSourceEvent(
            eventId = value[0].unsignedInt(),
            eventFlags = value[1].unsignedInt(),
            categoryId = value[2].unsignedInt(),
            categoryCount = value[3].unsignedInt(),
            notificationUid = value.readUnsignedLittleEndianInt(offset = 4),
        )
    }

    private fun Byte.unsignedInt(): Int = toInt() and 0xFF

    private fun ByteArray.readUnsignedLittleEndianInt(offset: Int): Long =
        (this[offset].toLong() and 0xFF) or
            ((this[offset + 1].toLong() and 0xFF) shl 8) or
            ((this[offset + 2].toLong() and 0xFF) shl 16) or
            ((this[offset + 3].toLong() and 0xFF) shl 24)
}
