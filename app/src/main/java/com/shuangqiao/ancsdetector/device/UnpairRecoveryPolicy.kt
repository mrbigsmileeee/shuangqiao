package com.shuangqiao.ancsdetector.device

import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/** 解绑动作本身的结果，由反射返回值与 bondState 轮询判定。 */
enum class UnpairAttemptResult {
    REMOVED,

    /** 系统明确拒绝了 removeBond 调用。 */
    REJECTED,

    /** 系统接受了请求，但 4 秒内没有观察到 BOND_NONE：可能仍在异步处理。 */
    TIMEOUT,
}

/** 解绑后二次查系统配对列表得到的确认结论。 */
enum class BondPresence {
    STILL_BONDED,
    GONE,
    UNKNOWN,
}

/**
 * 把「系统可读性 + 配对列表读取结果」折叠成可判定的配对存在性。
 *
 * 关键区分：读不到（无权限、蓝牙关闭、读取异常、列表为空）不等于设备已解绑。
 * 只有「列表可正常读取、且里面确实没有该设备」才是 [BondPresence.GONE]。
 */
object BondPresenceReader {
    fun resolve(
        permissionGranted: Boolean,
        bluetoothEnabled: Boolean,
        bondedAddresses: List<String>?,
        targetAddress: String,
    ): BondPresence = when {
        !permissionGranted -> BondPresence.UNKNOWN
        !bluetoothEnabled -> BondPresence.UNKNOWN
        // null 表示读取时抛了异常。
        bondedAddresses == null -> BondPresence.UNKNOWN
        // 空列表多半是蓝牙刚启动/服务未就绪，不能签收成「已解绑」。
        bondedAddresses.isEmpty() -> BondPresence.UNKNOWN
        bondedAddresses.any { it.equals(targetAddress, ignoreCase = true) } -> BondPresence.STILL_BONDED
        else -> BondPresence.GONE
    }
}

/**
 * 解绑前的连接意愿快照。解绑尝试绝不能改写它，否则失败后会留下
 * 「删除失败、连接却已持久暂停」的状态，用户会在不知情下漏收验证码。
 *
 * [version] 是取快照时的连接意图版本；等待期间用户若断开或切换设备，
 * 版本会变化，迟到结果不得再依据旧快照覆盖用户的新操作。
 */
data class ConnectionWish(
    val pausedByUser: Boolean,
    val autoConnectWanted: Boolean,
    val wasConnecting: Boolean,
    val version: Long = 0L,
)

/** 四态结论，界面据此给出不误导的文案。 */
enum class UnpairOutcome {
    /** 确认已解绑：清记忆、不再尝试连接。 */
    REMOVED,

    /** 明确拒绝且确认仍配对：恢复操作前的连接意愿。 */
    STILL_BONDED_RESTORED,

    /** 确认仍配对，但操作前就是用户主动暂停：保持暂停。 */
    STILL_BONDED_PAUSED,

    /**
     * 系统已接受解绑但结果尚未稳定，或配对状态无法读取。
     * 不误报成功、不盲目重连；文案给明确后续，不使用「正在确认中」暗示后台常驻任务。
     */
    CONFIRMING,
}

/**
 * 纯策略：按「确认结果 + 操作前意愿」决定后续动作，不依赖 Android 框架。
 *
 * 关键区分：只有 [UnpairAttemptResult.REJECTED] 且确认仍配对，才能判定删除失败并恢复
 * 连接；[UnpairAttemptResult.TIMEOUT] 表示系统仍在异步处理，此刻仍在配对列表
 * 并不能证明解绑失败，必须进入待确认状态。
 *
 * 另一条关键区分：读不到配对列表（[BondPresence.UNKNOWN]）不等于设备已解绑，
 * 必须先进待确认，绝不能签收成成功。
 */
object UnpairRecoveryPolicy {
    fun resolve(
        attempt: UnpairAttemptResult,
        presence: BondPresence,
        wish: ConnectionWish,
    ): UnpairOutcome = when {
        // 轮询已到 BOND_NONE：确认已解绑。
        attempt == UnpairAttemptResult.REMOVED -> UnpairOutcome.REMOVED
        // 读不到配对状态（蓝牙关闭、无权限、读取失败或空列表）：不能猜，也不能签收。
        presence == BondPresence.UNKNOWN -> UnpairOutcome.CONFIRMING
        // 明确读到配对列表里已没有该设备。
        presence == BondPresence.GONE -> when (attempt) {
            // 系统拒绝了删除请求，却查不到设备：证据互相矛盾，按未确认处理。
            UnpairAttemptResult.REJECTED -> UnpairOutcome.CONFIRMING
            else -> UnpairOutcome.REMOVED
        }
        // 已接受但未完成：不能把「此刻仍在列表」当作失败。
        attempt == UnpairAttemptResult.TIMEOUT -> UnpairOutcome.CONFIRMING
        // 用户原本主动暂停，绝不替用户做主连接。
        wish.pausedByUser -> UnpairOutcome.STILL_BONDED_PAUSED
        else -> UnpairOutcome.STILL_BONDED_RESTORED
    }

    /**
     * [UnpairOutcome.CONFIRMING] 到底是哪一种不确定。**只在结论为 CONFIRMING 时有意义。**
     *
     * 两种方向相反，必须分开落库，否则后续「哪种读数才能收口」就判错（fix9 P1-2）：
     * - 系统拒绝 + 列表读不到 → [PendingBondCertainty.CONTRADICTED]：这份「读不到」本身就是矛盾证据；
     * - 系统接受但超时未完成 → [PendingBondCertainty.AWAITING]：此刻「还在列表里」不能证明失败；
     * - 其余（无权限/蓝牙关/读异常导致读不到） → [PendingBondCertainty.SETTLED]：
     *   我们只是**没有可靠读数**，下一次任何可靠读数都可以直接收口。
     */
    fun certaintyOf(attempt: UnpairAttemptResult, presence: BondPresence): PendingBondCertainty = when {
        // 读不到（无权限/蓝牙关/读取异常）：只是「没有可靠读数」，任何一次可靠读数都能收口。
        presence == BondPresence.UNKNOWN -> PendingBondCertainty.SETTLED
        attempt == UnpairAttemptResult.REJECTED && presence == BondPresence.GONE ->
            PendingBondCertainty.CONTRADICTED

        attempt == UnpairAttemptResult.TIMEOUT -> PendingBondCertainty.AWAITING
        else -> PendingBondCertainty.SETTLED
    }
}

/** 抽象的 bondState。BONDING 单独保留，不折叠成 BONDED，避免掩盖状态正在变化。 */
enum class BondStateSample {
    NONE,
    BONDED,
    BONDING,
    UNKNOWN,
}

/** 解绑执行端口：真机走系统蓝牙，单测走模拟实现。 */
interface BondRemovalPort {
    fun requestRemoval(): Boolean
    fun currentBondState(): BondStateSample
    fun confirmPresence(): BondPresence
}

/**
 * 解绑编排器。解绑前不写任何连接意愿，只在结论出来后交给调用方执行动作。
 *
 * 对 [UnpairOutcome.CONFIRMING] 额外做一段**有界**持续观察：系统可能稍后才完成
 * 异步解绑；观察期内确认 GONE/BOND_NONE 即升级为 [UnpairOutcome.REMOVED]。
 * 观察窗口结束仍不确定就返回 CONFIRMING，由界面给出明确的用户后续，不无限等待。
 */
class UnpairCoordinator(
    private val port: BondRemovalPort,
    private val wish: ConnectionWish,
    private val timeoutMillis: Long = 4_000L,
    private val pollMillis: Long = 120L,
    private val settleWindowMillis: Long = 3_000L,
    private val settlePollMillis: Long = 200L,
) {
    /**
     * 最后一次判定所依据的「不确定成因」，[execute] 返回后才有意义。
     *
     * 结论已确定时恒为 [PendingBondCertainty.SETTLED]。调用方用它把两种方向相反的
     * 不确定分开落库，而不是只拿到一个 [UnpairOutcome.CONFIRMING]（fix9 P1-2）。
     */
    var lastCertainty: PendingBondCertainty = PendingBondCertainty.SETTLED
        private set

    suspend fun execute(): UnpairOutcome {
        val accepted = runCatching { port.requestRemoval() }.getOrDefault(false)
        val attempt = when {
            !accepted -> UnpairAttemptResult.REJECTED
            waitForRemoval() -> UnpairAttemptResult.REMOVED
            else -> UnpairAttemptResult.TIMEOUT
        }
        val presence = runCatching { port.confirmPresence() }.getOrDefault(BondPresence.UNKNOWN)
        val outcome = UnpairRecoveryPolicy.resolve(attempt, presence, wish)
        val resolved = if (outcome == UnpairOutcome.CONFIRMING) settle(attempt) else outcome
        lastCertainty = if (resolved == UnpairOutcome.CONFIRMING) {
            UnpairRecoveryPolicy.certaintyOf(attempt, presence)
        } else {
            PendingBondCertainty.SETTLED
        }
        return resolved
    }

    private suspend fun waitForRemoval(): Boolean = withTimeoutOrNull(timeoutMillis) {
        while (port.currentBondState() != BondStateSample.NONE) {
            delay(pollMillis)
        }
        true
    } ?: false

    /**
     * 有界观察：每次轮询都复用 [UnpairRecoveryPolicy.resolve] 同一套证据规则重新判定，
     * 而不是只凭「列表缺失」直接签收成功。
     *
     * 关键点：系统明确拒绝（[UnpairAttemptResult.REJECTED]）却读到列表缺失（GONE）是自相矛盾的，
     * [UnpairRecoveryPolicy.resolve] 会判为 [UnpairOutcome.CONFIRMING]，这里必须维持该不确定性，
     * 不能把矛盾结论在下一轮转成 [UnpairOutcome.REMOVED]（P1-2）。
     * 只有「可靠的 BOND_NONE 状态」或「accepted 后列表确实消失」才能落定为 [UnpairOutcome.REMOVED]。
     */
    private suspend fun settle(attempt: UnpairAttemptResult): UnpairOutcome {
        val settled = withTimeoutOrNull<UnpairOutcome>(settleWindowMillis) {
            while (true) {
                val state = runCatching { port.currentBondState() }
                    .getOrDefault(BondStateSample.UNKNOWN)
                val presence = runCatching { port.confirmPresence() }
                    .getOrDefault(BondPresence.UNKNOWN)
                // 可靠的 BOND_NONE 是独立于「列表读取」的证据，可直接落定已解绑。
                if (state == BondStateSample.NONE) return@withTimeoutOrNull UnpairOutcome.REMOVED
                // 复用同一套策略：REJECTED+GONE 仍判 CONFIRMING；TIMEOUT+GONE 判 REMOVED；
                // REJECTED/ TIMEOUT + STILL_BONDED 判 STILL_BONDED_*。
                val derived = UnpairRecoveryPolicy.resolve(attempt, presence, wish)
                if (derived != UnpairOutcome.CONFIRMING) return@withTimeoutOrNull derived
                delay(settlePollMillis)
            }
            @Suppress("UNREACHABLE_CODE")
            UnpairOutcome.CONFIRMING
        }
        return settled ?: UnpairOutcome.CONFIRMING
    }
}

/** 实际执行的动作，供编排层行为测试断言「有没有碰当前连接」。 */
enum class UnpairAppliedAction {
    APPLIED_REMOVED_CURRENT,
    LEFT_CURRENT_CONNECTION_UNTOUCHED,
    APPLIED_RESTORE,
    LEFT_PAUSED,
    AWAITING_CONFIRMATION,
    SKIPPED_STALE_WISH,
}

/**
 * 连接状态访问端口。所有判定都在**动作执行时**重新读取，不使用解绑前的旧快照，
 * 否则删除其他设备或等待期间用户切换设备，都会误伤当前连接。
 */
interface UnpairConnectionAccess {
    fun isWishCurrent(wish: ConnectionWish): Boolean
    fun isTargetCurrentDevice(address: String): Boolean
    fun forgetRemovedDevice()
    fun clearRememberedDevice()
    fun restoreWish(address: String, wish: ConnectionWish)
}

/**
 * 把四态结论映射到实际动作。纯 Kotlin，可用模拟端口完整覆盖编排层行为。
 */
object UnpairOutcomeApplier {
    fun apply(
        outcome: UnpairOutcome,
        address: String,
        wish: ConnectionWish,
        access: UnpairConnectionAccess,
    ): UnpairAppliedAction = when (outcome) {
        UnpairOutcome.REMOVED -> if (access.isTargetCurrentDevice(address)) {
            access.forgetRemovedDevice()
            access.clearRememberedDevice()
            UnpairAppliedAction.APPLIED_REMOVED_CURRENT
        } else {
            // 删的是别的设备：绝不能关掉当前 iPhone 的 GATT 或清它的意图。
            UnpairAppliedAction.LEFT_CURRENT_CONNECTION_UNTOUCHED
        }

        UnpairOutcome.STILL_BONDED_RESTORED -> when {
            !access.isWishCurrent(wish) -> UnpairAppliedAction.SKIPPED_STALE_WISH
            !access.isTargetCurrentDevice(address) -> UnpairAppliedAction.LEFT_CURRENT_CONNECTION_UNTOUCHED
            else -> {
                access.restoreWish(address, wish)
                UnpairAppliedAction.APPLIED_RESTORE
            }
        }

        UnpairOutcome.STILL_BONDED_PAUSED -> UnpairAppliedAction.LEFT_PAUSED
        UnpairOutcome.CONFIRMING -> UnpairAppliedAction.AWAITING_CONFIRMATION
    }
}

/**
 * 待核对记录「为什么还不确定」。
 *
 * 两种不确定都必须避开「只凭某一刻的配对列表就收口」，但方向相反：
 * - [AWAITING]：系统已接受解绑，异步删配对可能还在进行 —— 此刻**仍在列表里**不代表没删；
 * - [CONTRADICTED]：系统明确拒绝，列表里却又**读不到** —— 此刻不在列表里也不代表已删。
 */
enum class PendingBondCertainty {
    /** 窗口结束时结论就已确定（干净的窗口、同设备重试）。不需要额外证据。 */
    SETTLED,

    /** 系统接受了请求但结果未稳定（超时）：等 BOND_NONE 或有界期限。 */
    AWAITING,

    /** 系统明确拒绝、但列表里读不到：矛盾证据，只认 BOND_NONE 或有界期限。 */
    CONTRADICTED,
}

/**
 * 待核对的解绑记录。
 *
 * 结论不确定时不能把「欠了一次重连」的线索丢掉（断线事件不会重放），
 * 但也不能拿旧线索乱动，所以连同目标地址与意愿代次一起留存，
 * 等系统给出可靠配对状态证据后再处理。
 */
data class PendingBondRemoval(
    val address: String,
    /** 这个解绑窗口开启时的意愿代次。 */
    val wishVersion: Long,
    val deferredReconnect: Boolean,
    /** 不确定的成因；决定「哪种证据才能收口」。 */
    val certainty: PendingBondCertainty = PendingBondCertainty.SETTLED,
    /**
     * 欠账**原本所属**的意愿代次，继承欠账时必须原样保留。
     *
     * 不能改用当前代次重新包装：用户在同一设备上重新发起连接会产生新代次，
     * 一旦被重包装，旧欠账就会被当成新意愿的欠账，给用户刚建立的连接额外安排一次重试（fix9 P1-3）。
     */
    val debtWishVersion: Long = wishVersion,
    /**
     * 进入「结论不确定」的时刻（wall clock）。落盘以便跨进程仍能按期限收口。
     * 0 表示尚未打时间戳，下一次核对时补上。
     */
    val uncertainSinceMillis: Long = 0L,
)

/** 待核对记录被后续证据处理后的结果，供服务层决定是否清理设备记忆。 */
enum class PendingBondResolution {
    /** 没有待核对记录，或证据不属于那台设备。 */
    NONE,

    /** 确认已解绑：调用方清理设备记忆、停止前台服务。 */
    REMOVED,

    /**
     * 确认某台设备已解绑，但删的是「其他设备」，当前服务目标不受影响。
     * 服务层据此不得停掉当前 iPhone 的连接/前台服务（P1-1）。
     */
    REMOVED_OTHER,

    /** 确认仍配对且意愿未变：已按欠账补过恰好一次重连。 */
    RESTORED,

    /** 确认仍配对，但窗口内没有发生断线，会话不需要重建。 */
    STILL_BONDED_NO_RECONNECT_NEEDED,

    /** 等待期间用户已改变意愿（暂停或换设备）：只清记录，绝不覆盖新意愿。 */
    SKIPPED_STALE_WISH,

    /** 蓝牙不可用或用户已暂停自动连接。 */
    SKIPPED_NO_INTENT,

    /** 已有排队中的重试，不重复发起。 */
    SKIPPED_PENDING_RETRY,

    /**
     * 解绑窗口仍在进行：结论要等 `endBondRemoval` 统一收口。
     * 早到的「仍配对」证据不能提前消费待核对记录，否则窗口内欠下的重连无处合并（fix6）。
     */
    WINDOW_ACTIVE,

    /**
     * 证据涉及的设备已不是当前连接目标：这份欠账在此场景不适用。
     *
     * 存在多条待核对记录时，逐条核对会走到这里。必须只清该设备自己的记录，
     * 且绝不能按「当前设备」补重连——否则 B 的欠账会把 A 刚建立的连接重建一次（fix7）。
     */
    SKIPPED_OTHER_DEVICE,

    /**
     * 矛盾证据：之前系统拒绝了这次解绑，现在只是「配对列表里读不到它」。
     *
     * 后者当初就与「被拒绝」相互矛盾，不能换个入口再判一次成功。
     * 记录保留，等真正的 BOND_NONE 广播或有界期限（fix8 P1-3 / fix9 P1-2）。
     */
    PENDING_CONFLICT,

    /**
     * 系统已接受解绑、结果还没稳定，而此刻设备仍在配对列表里。
     *
     * 「还在列表」不能证明删配对已经结束（异步解绑可能稍后才落地），
     * 所以不消费记录、不恢复连接，等 BOND_NONE 或有界期限（fix9 P1-2）。
     */
    PENDING_IN_FLIGHT,
}

/**
 * 解绑操作的并发门闩：同一时间只允许一个解绑在跑。
 *
 * 共享的窗口（bondRemovalTarget）与连接意愿都是单值，两个解绑并发时会互相覆盖目标、
 * 其中一个先结束就提前解除另一个的窗口。宁可拒绝后一次并明确告知，也不静默排队。
 */
class UnpairOperationGate {
    private val inFlight = java.util.concurrent.atomic.AtomicBoolean(false)

    /** 只有真正拿到执行权的一次返回 true；并发请求立即返回 false，不做排队。 */
    fun tryEnter(): Boolean = inFlight.compareAndSet(false, true)

    fun leave() {
        inFlight.set(false)
    }
}

/**
 * 迟到结果的消费判定。解绑结果经事件流排队，界面拿到时用户可能已经换了设备或改过意愿。
 *
 * 「停止前台服务」「跳回设备列表」这类动作只有在结果仍然适用于当前连接时才允许执行；
 * 判断依据是动作本身 + 请求时的连接意愿代次，不能用排队时的旧结论直接动手。
 */
object UnpairDeliveryPolicy {
    fun isStillApplicable(
        appliedAction: UnpairAppliedAction?,
        requestEpoch: Long,
        currentEpoch: Long,
    ): Boolean = appliedAction == UnpairAppliedAction.APPLIED_REMOVED_CURRENT && requestEpoch == currentEpoch
}
