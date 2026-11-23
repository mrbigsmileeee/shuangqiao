package com.shuangqiao.ancsdetector.ancs

import com.shuangqiao.ancsdetector.history.HistorySourceResolver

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

    /** Known iOS app identifiers used by filters and source labels. Attribute fetching accepts every app. */
    const val MOBILE_SMS_APP_IDENTIFIER = HistorySourceResolver.MOBILE_SMS_APP_IDENTIFIER
    const val WECHAT_APP_IDENTIFIER = HistorySourceResolver.WECHAT_APP_IDENTIFIER
    const val QQ_APP_IDENTIFIER = HistorySourceResolver.QQ_APP_IDENTIFIER

    val APP_LABELS: Map<String, String> = HistorySourceResolver.APP_LABELS
    val TRACKED_APP_IDENTIFIERS: Set<String> = HistorySourceResolver.TRACKED_APP_IDENTIFIERS

    fun deriveSource(appIdentifier: String, title: String): String =
        HistorySourceResolver.derive(appIdentifier, title)

    /** Single response reassembly buffer cap (bytes), per contract. */
    const val DATA_SOURCE_BUFFER_CAPACITY = 8192

    /**
     * Outstanding request queue capacity, per contract.
     *
     * 32 → 64（P1.2 收口）：微信/QQ 群消息可能在一两秒内连发几十条通知源事件，
     * 原容量会「丢最旧保最新」，把排队中的较早通知直接挤掉，表现为「微信通知没有全部进记录」。
     * 放大队列让突发窗口内的通知都能被逐个拉取属性；拉取仍然串行、单飞，不会放大并发。
     */
    const val REQUEST_QUEUE_CAPACITY = 64

    /**
     * Time after which an in-flight request is abandoned/skipped (contract #9).
     *
     * 10s → 4s（缩小超时破坏半径）：单条超时 4 秒即跳过，宁丢单条不拖垮整批；
     * ANCS Control Point 本就要求串行，不放开并发。
     */
    const val IN_FLIGHT_TIMEOUT_MILLIS = 4_000L
}
