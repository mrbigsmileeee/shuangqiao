package com.shuangqiao.ancsdetector.history

class HistoryStore(private val clock: Clock) {
    private val recordsById = LinkedHashMap<String, HistoryRecord>()

    @Synchronized
    fun add(record: HistoryRecord) {
        recordsById[record.id] = record
        normalize()
    }

    @Synchronized
    fun filter(filter: HistoryFilter): List<HistoryRecord> = snapshot().filter { record ->
        when (filter) {
            HistoryFilter.ALL -> true
            HistoryFilter.OTP -> record.otp != null
            HistoryFilter.WECHAT -> record.appIdentifier == WECHAT_APP_IDENTIFIER
            HistoryFilter.QQ -> record.appIdentifier == QQ_APP_IDENTIFIER
        }
    }

    @Synchronized
    fun latestOtp(): HistoryRecord? = snapshot().firstOrNull { it.otp != null }

    @Synchronized
    fun snapshot(): List<HistoryRecord> {
        normalize()
        return recordsById.values.sortedWith(RECORD_ORDER)
    }

    @Synchronized
    fun replaceAll(records: List<HistoryRecord>) {
        recordsById.clear()
        records.forEach { recordsById[it.id] = it }
        normalize()
    }

    private fun normalize() {
        val now = clock.nowMillis()
        recordsById.entries.removeAll { (_, record) ->
            now - record.timestampMillis > RETENTION_MILLIS
        }

        val retained = recordsById.values
            .sortedWith(RECORD_ORDER)
            .take(MAX_RECORDS)
        recordsById.clear()
        retained.forEach { recordsById[it.id] = it }
    }

    companion object {
        const val MAX_RECORDS = 50
        const val RETENTION_MILLIS = 3L * 24L * 60L * 60L * 1_000L
        const val WECHAT_APP_IDENTIFIER = "com.tencent.xin"
        const val QQ_APP_IDENTIFIER = "com.tencent.mqq"

        private val RECORD_ORDER = compareByDescending<HistoryRecord> { it.timestampMillis }
            .thenByDescending { it.id }
    }
}
