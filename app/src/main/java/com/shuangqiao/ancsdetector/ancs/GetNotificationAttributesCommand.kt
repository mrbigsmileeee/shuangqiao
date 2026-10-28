package com.shuangqiao.ancsdetector.ancs

/**
 * Builds the Control Point "Get Notification Attributes" command.
 *
 * Wire layout (per Apple ANCS spec):
 *   CommandID (1) | NotificationUID (4, little-endian) | [AttributeID (1) [AttributeMaxLength (2, LE)] ]*
 *
 * The App Identifier attribute is special: it has NO AttributeMaxLength field, only the
 * AttributeID byte. Title / Subtitle / Message carry a 2-byte little-endian max length.
 *
 * Contract #1: CommandID is fixed to 0x00.
 * Contract #2: fixed request of AppIdentifier, Title (<=128), Subtitle (<=128), Message (<=2048).
 */
object GetNotificationAttributesCommand {
    fun build(notificationUid: Long): ByteArray {
        val out = mutableListOf<Byte>()
        out += AncsProtocol.COMMAND_ID_GET_NOTIFICATION_ATTRIBUTES.toByte()
        out += notificationUid.toLittleEndian4()

        // App Identifier: AttributeID only, no length field.
        out += AncsProtocol.ATTR_APP_IDENTIFIER.toByte()

        appendAttribute(out, AncsProtocol.ATTR_TITLE, AncsProtocol.MAX_TITLE_LENGTH)
        appendAttribute(out, AncsProtocol.ATTR_SUBTITLE, AncsProtocol.MAX_SUBTITLE_LENGTH)
        appendAttribute(out, AncsProtocol.ATTR_MESSAGE, AncsProtocol.MAX_MESSAGE_LENGTH)

        return out.toByteArray()
    }

    private fun appendAttribute(out: MutableList<Byte>, attributeId: Int, maxLength: Int) {
        out += attributeId.toByte()
        out += (maxLength and 0xFF).toByte()
        out += ((maxLength ushr 8) and 0xFF).toByte()
    }

    private fun Long.toLittleEndian4(): List<Byte> {
        val v = this and 0xFFFFFFFFL
        return listOf(
            (v and 0xFF).toByte(),
            ((v ushr 8) and 0xFF).toByte(),
            ((v ushr 16) and 0xFF).toByte(),
            ((v ushr 24) and 0xFF).toByte(),
        )
    }
}
