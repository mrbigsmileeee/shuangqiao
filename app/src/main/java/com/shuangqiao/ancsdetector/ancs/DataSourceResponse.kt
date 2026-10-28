package com.shuangqiao.ancsdetector.ancs

/**
 * One fully reassembled Data Source response for a single Get Notification Attributes request.
 *
 * @param commandId must equal [AncsProtocol.COMMAND_ID_GET_NOTIFICATION_ATTRIBUTES]
 * @param notificationUid the UID this response answers
 * @param attributes ordered list of attribute triples (id, value bytes)
 */
data class DataSourceResponse(
    val commandId: Int,
    val notificationUid: Long,
    val attributes: List<DataSourceAttribute>,
) {
    /** Returns the value bytes for the first attribute matching [attributeId], or null. */
    fun valueOf(attributeId: Int): ByteArray? =
        attributes.firstOrNull { it.attributeId == attributeId }?.value

    /** Decoded App Identifier string, or null if absent. */
    fun appIdentifier(): String? = valueOf(AncsProtocol.ATTR_APP_IDENTIFIER)?.toString(Charsets.UTF_8)

    /** Decoded string for an attribute, or null if absent. */
    fun stringOf(attributeId: Int): String? = valueOf(attributeId)?.toString(Charsets.UTF_8)
}

data class DataSourceAttribute(
    val attributeId: Int,
    val value: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false
        other as DataSourceAttribute
        return attributeId == other.attributeId && value.contentEquals(other.value)
    }

    override fun hashCode(): Int = 31 * attributeId + value.contentHashCode()
}
