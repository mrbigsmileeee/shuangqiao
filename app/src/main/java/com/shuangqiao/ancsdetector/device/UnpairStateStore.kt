package com.shuangqiao.ancsdetector.device

/**
 * 统一解绑事务状态的持久化（复审 v9 隔离集成批复核·第 3 处）。
 *
 * 与旧式 [PendingBondRemovalStore] 的区别：这里保存的是 [UnpairState] 的**完整窗口状态和
 * 操作身份**（phase / operationId / requestWishVersion / openedAtMillis / acceptance / 欠账 /
 * 期限 / 待执行副作用），而不是只有「地址 + 欠账 + 成因 + 时刻」的旧记录。
 *
 * **读取结果必须可识别**（Codex 本轮第 3 处）：
 * - [UnpairStateRead.ABSENT]：确实没有记录，才允许开新事务；
 * - [UnpairStateRead.RESTORED]：正常解码，或已知旧格式按明确规则迁移；
 * - [UnpairStateRead.NEEDS_CONFIRMATION]：未知版本、关键字段损坏、读取异常。
 *   这种情况**绝不**静默变成空事务，也不清空磁盘上的恢复依据；调用方必须停下并报待确认。
 *
 * **纯 Kotlin**：只依赖 [StringPreferences]，不含 Android 类型，便于在隔离 JVM 测试中
 * 用可注入失败的后端验证编码、解码、失败传播与重建读取。
 */
interface UnpairStateStore {
    /**
     * 底层存储的稳定身份（复审 184851 P1-3）：指向同一份数据的多个 Store 实例必须相等。
     * 用于在同后端的协调器之间共享"收口写失败"警报。默认返回本对象（独立后端）。
     */
    val storageIdentity: Any get() = this

    fun read(): UnpairStateRead

    /** @return 是否确实写成功。写失败时调用方必须当成「恢复依据不可靠」。 */
    fun write(state: UnpairState): Boolean

    fun clear(): Boolean

    /**
     * 共享互斥边界：在**同一把锁**内执行整段「读旧事务 → 写新事务 → 调系统端口」。
     *
     * 锁按 [StringPreferences.storageIdentity]（底层存储身份）共享，因此指向**同一份
     * 底层存储**的多个 Store 实例 —— 哪怕它们各自是独立的包装对象 —— 也共用一把锁；
     * 两个编排器并发 begin 时后到者必定读到前者已落盘的事务，从而被
     * 「未完成事务不许覆盖」规则挡住，端口最多被调用一次。
     *
     * **只保护进程内**；跨进程不保护，见 [UnpairTransactionMutexes]。
     */
    fun <T> serialized(block: () -> T): T
}

/**
 * 按**底层存储身份**共享的可重入锁注册表（Codex 本轮第 2 处）。
 *
 * 键是 [StringPreferences.storageIdentity]，**不是** `StringPreferences` 包装对象本身。
 * 上一版直接拿包装对象当键：`AndroidStringPreferences` 是薄包装，同一个
 * `SharedPreferences` 可以造出多个包装实例，各拿一把锁 —— 那等于没有互斥。
 * 现在指向同一份底层存储的任意多个包装都落到同一把锁上。
 *
 * **边界（不得夸大）**：这是**进程内**锁，只保护同一进程里的编排器。
 * 跨进程并发写同一份偏好（多进程应用、多 APK 共用一个文件）**没有**被本锁保护，
 * 也不得把本锁说成跨进程保护。真要做跨进程互斥得靠文件锁/单写者进程。
 *
 * 用弱键避免长期持有已废弃的后端；键的相等性依赖身份对象的 equals/hashCode。
 * 即便将来两个不同存储意外合并到一把锁，后果也只是更保守地串行化，不破坏正确性。
 */
object UnpairTransactionMutexes {
    private val locks = java.util.Collections.synchronizedMap(
        java.util.WeakHashMap<Any, java.util.concurrent.locks.ReentrantLock>(),
    )

    fun forBackend(backend: StringPreferences): java.util.concurrent.locks.ReentrantLock =
        forIdentity(backend.storageIdentity)

    /** 按键本身的稳定身份取锁；同身份必得同一把锁。 */
    fun forIdentity(identity: Any): java.util.concurrent.locks.ReentrantLock =
        synchronized(locks) {
            locks.getOrPut(identity) { java.util.concurrent.locks.ReentrantLock() }
        }
}

/**
 * 收口写失败警报：按底层存储身份共享（复审 2026-11-18-184851 P1-3）。
 *
 * 当一次"过期事务收口"的可靠落盘失败、且内存可能被污染成终态时，在此登记警报。
 * 指向同一份存储的**任何**协调器实例（哪怕是新构造的）在 begin 时都能查到警报，
 * 从而不把可能泄漏的终态当可靠结论。这与 [UnpairTransactionMutexes] 一样是**进程内**共享：
 * 进程重建后静态集合丢失，跨进程/真实磁盘重启的可靠性仍未被本机制覆盖，须如实说明。
 */
object UnpairReconcileAlarms {
    /** 用后端稳定身份登记：同存储的不同 Store 包装落到同一个键。 */
    private val byIdentity = java.util.Collections.synchronizedMap(java.util.WeakHashMap<Any, Boolean>())

    fun mark(identity: Any) { synchronized(byIdentity) { byIdentity[identity] = true } }
    fun isMarked(identity: Any): Boolean = synchronized(byIdentity) { byIdentity[identity] == true }
    fun clear(identity: Any) { synchronized(byIdentity) { byIdentity.remove(identity) } }
}

/** 读取统一事务状态的三态结果；`null` 不再被用作「没有记录」的含糊表达。 */
sealed class UnpairStateRead {
    /** 仅供断言观察：只有 [RESTORED] 才有可用状态，其余一律 null。 */
    open val stateOrNull: UnpairState? get() = null

    /** 磁盘上确实没有这条记录。 */
    object ABSENT : UnpairStateRead()

    /** 成功解码。[migratedFromLegacy] 为真表示按明确规则迁移了已知旧格式。 */
    data class RESTORED(
        val state: UnpairState,
        val migratedFromLegacy: Boolean = false,
    ) : UnpairStateRead() {
        override val stateOrNull: UnpairState get() = state
    }

    /** 未知版本／关键字段损坏／读取异常：必须停下，等可靠证据，不许静默清空恢复依据。 */
    data class NEEDS_CONFIRMATION(val diagnostic: String) : UnpairStateRead()
}

/**
 * [UnpairStateStore] 的字符串后端实现。
 *
 * 编码格式 `u1|` 起头的定长字段串。地址用 MAC 形式（不含 `|`），故 `|` 可安全作分隔符。
 * 写入一律走 [StringPreferences.putStringBlocking]（同步、返回成功与否）。
 * 解码对**版本与关键字段**做严格校验；只有已知旧格式（无版本前缀、首段为合法 phase）
 * 才按缺省值迁移，其余一律 [UnpairStateRead.NEEDS_CONFIRMATION]。
 */
class PreferencesUnpairStateStore(
    private val preferences: StringPreferences,
    private val mutex: java.util.concurrent.locks.ReentrantLock =
        UnpairTransactionMutexes.forBackend(preferences),
) : UnpairStateStore {

    override val storageIdentity: Any get() = preferences.storageIdentity

    override fun <T> serialized(block: () -> T): T {
        mutex.lock()
        try {
            return block()
        } finally {
            mutex.unlock()
        }
    }

    // 读写异常一律**透明传播**给编排层处理成 NEEDS_CONFIRMATION；
    // Store 自己吞异常会让上层误以为「什么都没发生」，那正是 fix9 P1-4 要堵的洞。
    override fun read(): UnpairStateRead {
        val raw = try {
            preferences.getString(KEY_TRANSACTION)
        } catch (e: Exception) {
            return UnpairStateRead.NEEDS_CONFIRMATION("transaction read failed: ${e.javaClass.simpleName}")
        } ?: return UnpairStateRead.ABSENT
        // 键存在但内容为空/全空白，无法解释成"没有旧事务"；必须停下并保留原始记录。
        if (raw.isBlank()) return UnpairStateRead.NEEDS_CONFIRMATION("blank transaction record")
        return decode(raw)
    }

    override fun write(state: UnpairState): Boolean =
        preferences.putStringBlocking(KEY_TRANSACTION, encode(state))

    override fun clear(): Boolean =
        preferences.putStringBlocking(KEY_TRANSACTION, null)

    private fun encode(state: UnpairState): String = listOf(
        VERSION,
        state.phase.name,
        state.address.orEmpty(),
        state.operationId.toString(),
        state.requestWishVersion.toString(),
        state.openedAtMillis.toString(),
        state.acceptance.name,
        state.debt.flag(),
        state.debtWishVersion.toString(),
        state.debtClaimPending.flag(),
        state.debtClaimWishVersion.toString(),
        state.awaitingSinceMillis.toString(),
        state.strongReads.toString(),
        state.nextCheckAtMillis.toString(),
        state.guardChecks.toString(),
        state.effectHeldByUser.flag(),
        state.windowChecks.toString(),
        state.windowFirstCheckAtMillis.toString(),
        state.deferred.effect.name,
        state.deferred.operationId.toString(),
        state.deferred.address,
        state.deferred.wishVersion.toString(),
        state.deferred.guard.name,
        state.durableOnDisk.flag(),
    ).joinToString(SEPARATOR.toString())

    private fun decode(raw: String): UnpairStateRead = try {
        decodeOrThrow(raw)
    } catch (e: DecodeFailure) {
        UnpairStateRead.NEEDS_CONFIRMATION(e.diagnostic)
    }

    private fun decodeOrThrow(raw: String): UnpairStateRead {
        val parts = raw.split(SEPARATOR)
        val head = parts.firstOrNull().orEmpty()

        // ① 版本判定：`u<数字>` 但不是当前版本 → 未知版本，必须停下。
        val versionLike = head.length >= 2 && head[0] == 'u' && head.drop(1).all { it.isDigit() }
        val (rawFields, legacy) = when {
            head == VERSION -> parts.drop(1) to false
            versionLike -> throw DecodeFailure("unknown transaction version: $head")
            // ② 已知旧格式：首段必须是合法 phase，否则是损坏记录。
            UnpairPhase.values().none { it.name == head } ->
                throw DecodeFailure("corrupt phase field: $head")

            else -> parts to true
        }

        // ②b 上一版（无 durableOnDisk 字段）的 u1 记录补一个"未确认可靠落盘"标记，
        // 按当前格式解码——这是保守且正确的默认：旧记录一律当作"尚未确认可靠落盘"，
        // 不会凭空放行副作用；新写入的记录会打上 durableOnDisk=true。
        val fields = if (!legacy && rawFields.size == FIELD_COUNT - 1) rawFields + "0" else rawFields

        // ③ 当前版本必须字段齐全；旧格式允许缺项按受控缺省值迁移。
        if (!legacy && fields.size < FIELD_COUNT) {
            throw DecodeFailure("truncated transaction record: ${fields.size}/$FIELD_COUNT fields")
        }

        // ④ 当前版本的必填字段为空一律判损坏，不许静默替换成默认值。
        //    仅地址（1）与 deferred.address（19）允许为空：encode 对 IDLE/空副作用
        //    本来就写空串。其余字段由 encode 恒写入具体值，空了只可能是损坏。
        if (!legacy) {
            for (index in MANDATORY_FIELD_INDICES) {
                if (fields.getOrNull(index).isNullOrEmpty()) {
                    throw DecodeFailure("empty mandatory field at $index")
                }
            }
        }

        // ⑤ 关键字段严格校验：数值字段不可解析、枚举非法、flag 非法、活动事务缺地址，
        //    都不得静默降级成缺省值。
        fun number(index: Int, name: String): Long {
            val value = fields.getOrNull(index)?.takeIf { it.isNotEmpty() } ?: return 0L
            return value.toLongOrNull() ?: throw DecodeFailure("corrupt numeric field $name: $value")
        }

        fun count(index: Int, name: String): Int {
            val value = fields.getOrNull(index)?.takeIf { it.isNotEmpty() } ?: return 0
            return value.toIntOrNull() ?: throw DecodeFailure("corrupt numeric field $name: $value")
        }

        fun flag(index: Int, name: String): Boolean = when (val value = fields.getOrNull(index)) {
            null, "" -> false
            FLAG_YES -> true
            FLAG_NO -> false
            else -> throw DecodeFailure("corrupt flag field $name: $value")
        }

        fun <T : Enum<T>> enum(index: Int, values: Array<T>, fallback: T, name: String): T {
            val value = fields.getOrNull(index)?.takeIf { it.isNotEmpty() } ?: return fallback
            return values.firstOrNull { it.name == value }
                ?: throw DecodeFailure("corrupt enum field $name: $value")
        }

        val phase = enum(0, UnpairPhase.values(), UnpairPhase.IDLE, "phase")
        val address = fields.getOrNull(1)?.takeIf { it.isNotEmpty() }
        val operationId = number(2, "operationId")
        val requestWishVersion = number(3, "requestWishVersion")
        val openedAtMillis = number(4, "openedAtMillis")
        val acceptance = enum(5, RemovalAcceptance.values(), RemovalAcceptance.NOT_SENT, "acceptance")
        val debt = flag(6, "debt")
        val debtWishVersion = number(7, "debtWishVersion")
        val debtClaimPending = flag(8, "debtClaimPending")
        val debtClaimWishVersion = number(9, "debtClaimWishVersion")
        val awaitingSinceMillis = number(10, "awaitingSinceMillis")
        val strongReads = count(11, "strongReads")
        val nextCheckAtMillis = number(12, "nextCheckAtMillis")
        val guardChecks = count(13, "guardChecks")
        val effectHeldByUser = flag(14, "effectHeldByUser")
        val windowChecks = count(15, "windowChecks")
        val windowFirstCheckAtMillis = number(16, "windowFirstCheckAtMillis")
        val deferredEffect = enum(17, PendingEffect.values(), PendingEffect.NONE, "deferred.effect")
        val deferredOperationId = number(18, "deferred.operationId")
        val deferredAddress = fields.getOrNull(19).orEmpty()
        val deferredWishVersion = number(20, "deferred.wishVersion")
        val deferredGuard = enum(
            21, EffectGuard.values(), EffectGuard.TARGET_STILL_CURRENT, "deferred.guard",
        )
        val durableOnDisk = flag(22, "durableOnDisk")

        // 活动事务或终态有待执行副作用时，没有目标地址就是关键字段损坏。
        val hasWork = phase == UnpairPhase.WINDOW_OPEN ||
            phase == UnpairPhase.AWAITING_STRONG ||
            phase == UnpairPhase.NEEDS_USER ||
            deferredEffect != PendingEffect.NONE
        if (hasWork && address == null) {
            throw DecodeFailure("active transaction missing target address")
        }

        return UnpairStateRead.RESTORED(
            UnpairState(
                phase = phase,
                address = address,
                operationId = operationId,
                requestWishVersion = requestWishVersion,
                openedAtMillis = openedAtMillis,
                acceptance = acceptance,
                debt = debt,
                debtWishVersion = debtWishVersion,
                debtClaimPending = debtClaimPending,
                debtClaimWishVersion = debtClaimWishVersion,
                awaitingSinceMillis = awaitingSinceMillis,
                strongReads = strongReads,
                nextCheckAtMillis = nextCheckAtMillis,
                guardChecks = guardChecks,
                effectHeldByUser = effectHeldByUser,
                windowChecks = windowChecks,
                windowFirstCheckAtMillis = windowFirstCheckAtMillis,
                deferred = DeferredEffect(
                    effect = deferredEffect,
                    operationId = deferredOperationId,
                    address = deferredAddress,
                    wishVersion = deferredWishVersion,
                    guard = deferredGuard,
                ),
                durableOnDisk = durableOnDisk,
            ),
            migratedFromLegacy = legacy,
        )
    }

    /** 解码失败的内部信号：把「哪里坏了」带回给 [UnpairStateRead.NEEDS_CONFIRMATION]。 */
    private class DecodeFailure(val diagnostic: String) : Exception(diagnostic)

    private fun Boolean.flag(): String = if (this) FLAG_YES else FLAG_NO

    private companion object {
        const val KEY_TRANSACTION = "unpair_transaction_state"
        const val VERSION = "u1"
        const val SEPARATOR = '|'
        const val FLAG_YES = "1"
        const val FLAG_NO = "0"
        const val FIELD_COUNT = 23
        // 索引 1（address）与 19（deferred.address）允许空；22（durableOnDisk）是带默认值的 flag，
        // 缺省按 false 解释，其余当前版本字段必填。
        val MANDATORY_FIELD_INDICES: List<Int> = (0 until FIELD_COUNT).filter { it != 1 && it != 19 && it != 22 }
    }
}
