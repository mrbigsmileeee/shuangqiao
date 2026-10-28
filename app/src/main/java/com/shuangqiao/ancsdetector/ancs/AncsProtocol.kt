package com.shuangqiao.ancsdetector.ancs

/**
 * Wire constants and limits for the ANCS (Apple Notification Center Service) protocol,
 * matching the P1 contract.
 *
 * Reference: Apple ANCS specification.
 */
object AncsProtocol {
    /** Control Point CommandID for "Get Notification Attributes". */
    const val COMMAND_ID_GET_NOTIFICATION_ATTRIBUTES = 0x00

    /** Data Source attribute IDs. */
    const val ATTR_APP_IDENTIFIER = 0x00
    const val ATTR_TITLE = 0x01
    const val ATTR_SUBTITLE = 0x02
    const val ATTR_MESSAGE = 0x03

    /** Maximum requested attribute lengths (bytes), per contract. */
    const val MAX_TITLE_LENGTH = 128
    const val MAX_SUBTITLE_LENGTH = 128
    const val MAX_MESSAGE_LENGTH = 2048

    /** Notification Source EventID values. */
    const val EVENT_ID_ADDED = 0
    const val EVENT_ID_MODIFIED = 1
    const val EVENT_ID_REMOVED = 2

    /** Only this app identifier is acted upon during P1. */
    const val MOBILE_SMS_APP_IDENTIFIER = "com.apple.MobileSMS"

    /** Single response reassembly buffer cap (bytes), per contract. */
    const val DATA_SOURCE_BUFFER_CAPACITY = 8192

    /** Outstanding request queue capacity, per contract. */
    const val REQUEST_QUEUE_CAPACITY = 32

    /** Time after which an in-flight request is abandoned and the session reset, per contract #9. */
    const val IN_FLIGHT_TIMEOUT_MILLIS = 10_000L
}
