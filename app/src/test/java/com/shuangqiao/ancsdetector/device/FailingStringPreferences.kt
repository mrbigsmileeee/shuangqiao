package com.shuangqiao.ancsdetector.device

/**
 * 可注入失败的**内存** [StringPreferences] 后端（复审 v9 集成批·存储契约）。
 *
 * 它让**真实的** [PreferencesPendingBondRemovalStore] / [RecoveryRecordGate] 能在 JVM 里
 * 跑完整的编码、解码、失败传播、旧数据保留与「用新实例读回」契约，且无需 Robolectric。
 *
 * 语义贴近磁盘写失败：写失败时**不覆盖已有值**（旧数据保留），只是返回 false 或抛异常。
 *
 * **证据边界（务必写准）**：这是内存 Map，不是 Android `SharedPreferences`。
 * 用它得到的结果只能验证「真实 Store 类的编码、解码、失败传播及用新实例读回」，
 * **不能**称为真实 Android `SharedPreferences` 落盘或真实 Service 重建测试。
 * 真实 Android 验证留到后续隔离测试环境，届时按实际测试方案再决定是否引入额外依赖。
 */
class FailingStringPreferences : StringPreferences {
    private val values = mutableMapOf<String, String?>()

    /** 打开后每次 [putStringBlocking] 返回 false，且不改动已有数据。 */
    var failBlockingWrite: Boolean = false

    /**
     * 模拟 Android `SharedPreferencesImpl.commit()` 的真实行为：文件写入失败时仍会更新
     * 内存 Map、却返回 false。打开后 [putStringBlocking] 把值写进内存、但返回 false。
     *
     * 这对应"写失败但内存值变化"——一次"写失败"的事务在内存里读得回来，却从未可靠落盘。
     * 用来覆盖 Codex 本轮第 1 处裁定：这种泄漏值不得被 [UnpairPendingEffects.execute]
     * 当成"已可靠落盘"而放行副作用。
     */
    var failButMutateInMemory: Boolean = false

    /**
     * 模拟 writeDurably 第二次写入（`durableOnDisk=true`）失败却已更新内存的真实
     * `SharedPreferencesImpl.commit()` 语义：只有这次写入会把"已可靠落盘"记录写进内存、
     * 却返回 false；写入"未确认可靠"记录（`durableOnDisk=false`）仍正常成功。
     *
     * 这精确复现旧版"第二次写入结果被忽略"的缺陷：若 writeDurably 不检查第二次写入的返回值，
     * `durableOnDisk=true` 会泄漏进内存，[UnpairPendingEffects.execute] 会把"内存读得回"
     * 误当成"已可靠落盘"而放行副作用。
     */
    var failDurableWriteButMutateInMemory: Boolean = false

    /**
     * 模拟「第二次写入（durableOnDisk=true）失败且回滚也失败」的最坏情况：
     * - 第一次写入（durableOnDisk=false）正常成功；
     * - 第二次写入（durableOnDisk=true）失败却已把 durableOnDisk=true 写进内存（泄漏）；
     * - 随后的回滚写入（durableOnDisk=false）失败且不改内存，于是泄漏的 true 残留。
     *
     * 用于覆盖 writeDurably 回滚本身也失败时，残留 durableOnDisk=true 仍不得被后续回放当可靠依据。
     * 仅当本模式开启时按上述顺序生效；其余写入行为不受影响。
     */
    var failDurableWriteThenFailRollback: Boolean = false

    /** 设置后每次 [putStringBlocking] 抛出它，且不改动已有数据。 */
    var throwOnBlockingWrite: RuntimeException? = null

    /** 设置后每次 [getString] 抛出它。 */
    var throwOnRead: RuntimeException? = null

    var blockingWriteCalls: Int = 0
        private set

    override fun getString(key: String): String? {
        throwOnRead?.let { throw it }
        return values[key]
    }

    override fun putString(key: String, value: String?) {
        values[key] = value
    }

    override fun putStringBlocking(key: String, value: String?): Boolean {
        blockingWriteCalls += 1
        throwOnBlockingWrite?.let { throw it }
        if (failDurableWriteThenFailRollback) {
            // 第一次（durable=false）成功；durable=true 失败却改内存（泄漏）；回滚（durable=false）失败且不改内存。
            return when {
                blockingWriteCalls == 1 -> { values[key] = value; true }
                isDurableRecord(value) -> { values[key] = value; false }
                else -> false
            }
        }
        if (failDurableWriteButMutateInMemory && isDurableRecord(value)) {
            // 仅"已可靠落盘"记录写失败却更新内存：对应第二次 durableOnDisk=true 写入泄漏。
            values[key] = value
            return false
        }
        if (failButMutateInMemory) {
            // 写失败却更新了内存 Map：值泄漏，但调用方看到的是"写入失败"。
            values[key] = value
            return false
        }
        if (failBlockingWrite) return false
        values[key] = value
        return true
    }

    /**
     * 判断这次写入的是不是"已可靠落盘"记录：编码格式 `u1|…|durableOnDisk`，`durableOnDisk`
     * 是最后一段（`FIELD_COUNT = 23`，索引 22）。只有最后一段为 `1` 才是 durableOnDisk=true。
     */
    private fun isDurableRecord(value: String?): Boolean =
        value != null && value.startsWith("u1|") && value.endsWith("|1")

    override fun remove(vararg keys: String) {
        keys.forEach { values.remove(it) }
    }

    /** 设置后 [removeBlocking] 返回 false；[failRemoveButMutateInMemory] 控制是否仍删除内存值。 */
    var failRemoveBlocking: Boolean = false
    var failRemoveButMutateInMemory: Boolean = false

    /**
     * 模拟 commit 删除的落盘语义：失败时可选"内存已删但未落盘"（泄漏），
     * 覆盖 Codex 要求的"commit=false 但内存已变化"场景——此时上层绝不能报 FORGOTTEN。
     */
    override fun removeBlocking(vararg keys: String): Boolean {
        if (failRemoveBlocking) {
            if (failRemoveButMutateInMemory) keys.forEach { values.remove(it) }
            return false
        }
        keys.forEach { values.remove(it) }
        return true
    }

    /** 直接放原始串：用于构造升级前的旧格式数据，绕过编码。 */
    fun seed(key: String, raw: String?) {
        values[key] = raw
    }

    /** 读取原始串：用于断言写失败后旧数据逐字节保留。 */
    fun raw(key: String): String? = values[key]
}
