package com.shuangqiao.ancsdetector.device

/**
 * [PendingBondRemovalStore] 的偏好存储实现。
 *
 * [StringPreferences] 只支持字符串，故每条记录编码为
 * `地址|欠账|成因|进入不确定的时刻`，多条用 `;` 分隔。
 * 后两段可缺省：只有两段的旧格式按「结论已确定」解码，不丢数据。
 * 解码逐条容错：单条损坏只丢那一条，不整体回退——否则一条脏数据会把所有设备的欠账一起抹掉。
 *
 * 写入走 [StringPreferences.putStringBlocking] 并且**把成功与否返回给上层**：
 * 这条记录的全部价值就在于「写完立刻被杀也不丢」，用异步的 apply() 等于没落盘，
 * 写失败还当成功继续，会让用户在没有恢复依据的情况下被删配对（fix9 P1-4）。
 */
class PreferencesPendingBondRemovalStore(
    private val preferences: StringPreferences,
) : PendingBondRemovalStore {

    override fun read(): List<PendingBondRemoval> {
        val raw = preferences.getString(KEY_PENDING) ?: return emptyList()
        if (raw.isBlank()) return emptyList()
        return raw.split(RECORD_SEPARATOR)
            .mapNotNull(::decode)
            .groupBy { it.address.lowercase() }
            // 同一地址出现多条时保留带欠账的那条：宁可多恢复一次，也不能丢用户的欠账。
            .map { (_, records) -> records.firstOrNull { it.deferredReconnect } ?: records.first() }
    }

    override fun write(records: List<PendingBondRemoval>): Boolean {
        if (records.isEmpty()) {
            return preferences.putStringBlocking(KEY_PENDING, null)
        }
        return preferences.putStringBlocking(
            KEY_PENDING,
            records.joinToString(RECORD_SEPARATOR.toString()) { encode(it) },
        )
    }

    private fun encode(record: PendingBondRemoval): String = buildString {
        append(record.address)
        append(FIELD_SEPARATOR)
        append(if (record.deferredReconnect) FLAG_YES else FLAG_NO)
        append(FIELD_SEPARATOR)
        append(certaintyCode(record.certainty))
        append(FIELD_SEPARATOR)
        append(record.uncertainSinceMillis.toString())
    }

    private fun decode(raw: String): PendingBondRemoval? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val parts = trimmed.split(FIELD_SEPARATOR)
        if (parts.size < 2) return null
        val address = parts[0].trim()
        if (address.isEmpty()) return null
        // 代次不落盘：恢复时由 ConnectionRepository 用当前进程代次重新锚定。
        return PendingBondRemoval(
            address = address,
            wishVersion = 0L,
            deferredReconnect = parts[1].trim() == FLAG_YES,
            certainty = if (parts.size >= 3) {
                decodeCertainty(parts[2].trim())
            } else {
                PendingBondCertainty.SETTLED
            },
            uncertainSinceMillis = parts.getOrNull(3)?.trim()?.toLongOrNull() ?: 0L,
        )
    }

    private fun certaintyCode(certainty: PendingBondCertainty): String = when (certainty) {
        PendingBondCertainty.SETTLED -> "S"
        PendingBondCertainty.AWAITING -> "A"
        PendingBondCertainty.CONTRADICTED -> "C"
    }

    private fun decodeCertainty(code: String): PendingBondCertainty = when (code) {
        "A" -> PendingBondCertainty.AWAITING
        "C" -> PendingBondCertainty.CONTRADICTED
        // fix8 曾用 0/1 表示「已确定 / 结论不确定」，按矛盾证据继续保守处理。
        "1" -> PendingBondCertainty.CONTRADICTED
        else -> PendingBondCertainty.SETTLED
    }

    companion object {
        /**
         * 与连接意愿共用同一份偏好文件：解绑记录与「用户是否主动暂停」在同一个
         * SharedPreferences 里，避免两份文件落盘时序不一致导致误自动重连。
         */
        const val PREFERENCES_NAME = PreferencesConnectionIntentStore.PREFERENCES_NAME

        private const val KEY_PENDING = "pending_bond_removals"
        private const val RECORD_SEPARATOR = ';'
        private const val FIELD_SEPARATOR = '|'
        private const val FLAG_YES = "1"
        private const val FLAG_NO = "0"
    }
}
