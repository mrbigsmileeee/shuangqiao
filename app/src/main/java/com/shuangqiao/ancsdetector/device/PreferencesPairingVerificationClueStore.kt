package com.shuangqiao.ancsdetector.device

/**
 * [PairingVerificationClue] 的偏好存储实现。
 *
 * 编码：`地址|首次观测时刻|最近核对时刻|重查次数|NONE 标记`，多条用 `;` 分隔。
 * 与 [PreferencesPendingBondRemovalStore] 一样**逐条容错**：单条损坏只丢那一条，
 * 不整体回退——一条脏数据不该把其他设备的核对责任一起抹掉。
 *
 * 写入用 [StringPreferences.putStringBlocking] 并返回成功与否：线索的价值同样是
 * 「写完立刻被杀也不丢」，异步 apply() 等于没落盘。
 */
class PreferencesPairingVerificationClueStore(
    private val preferences: StringPreferences,
) : PairingVerificationClueStore {

    override fun read(): List<PairingVerificationClue> {
        val raw = preferences.getString(KEY_CLUES) ?: return emptyList()
        if (raw.isBlank()) return emptyList()
        return raw.split(RECORD_SEPARATOR)
            .mapNotNull(::decode)
            .groupBy { it.address.lowercase() }
            // 同一地址多条时保留「听过 BOND_NONE」的那条：证据越多越不该降级。
            .map { (_, clues) -> clues.firstOrNull { it.bondNoneObserved } ?: clues.first() }
    }

    override fun write(records: List<PairingVerificationClue>): Boolean {
        if (records.isEmpty()) {
            return preferences.putStringBlocking(KEY_CLUES, null)
        }
        return preferences.putStringBlocking(
            KEY_CLUES,
            records.joinToString(RECORD_SEPARATOR.toString()) { encode(it) },
        )
    }

    private fun encode(clue: PairingVerificationClue): String = buildString {
        append(clue.address)
        append(FIELD_SEPARATOR)
        append(clue.firstObservedMillis.toString())
        append(FIELD_SEPARATOR)
        append(clue.lastCheckedMillis.toString())
        append(FIELD_SEPARATOR)
        append(clue.checks.toString())
        append(FIELD_SEPARATOR)
        append(if (clue.bondNoneObserved) FLAG_YES else FLAG_NO)
    }

    private fun decode(raw: String): PairingVerificationClue? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val parts = trimmed.split(FIELD_SEPARATOR)
        if (parts.size < 2) return null
        val address = parts[0].trim()
        if (address.isEmpty()) return null
        return PairingVerificationClue(
            address = address,
            // 代次不落盘：恢复时由仓库用当前进程代次重新锚定。
            wishVersion = 0L,
            firstObservedMillis = parts.getOrNull(1)?.trim()?.toLongOrNull() ?: 0L,
            lastCheckedMillis = parts.getOrNull(2)?.trim()?.toLongOrNull() ?: 0L,
            checks = parts.getOrNull(3)?.trim()?.toIntOrNull()?.coerceAtLeast(0) ?: 0,
            // 缺省按「没听过」处理：宁可按不可判定等待，也不凭缺省字段去定性。
            bondNoneObserved = parts.getOrNull(4)?.trim() == FLAG_YES,
        )
    }

    companion object {
        /** 与连接意愿共用同一份偏好文件：线索必须与「用户是否主动暂停」一起跨进程存活。 */
        const val PREFERENCES_NAME = PreferencesConnectionIntentStore.PREFERENCES_NAME

        private const val KEY_CLUES = "pairing_verification_clues"
        private const val RECORD_SEPARATOR = ';'
        private const val FIELD_SEPARATOR = '|'
        private const val FLAG_YES = "1"
        private const val FLAG_NO = "0"
    }
}
