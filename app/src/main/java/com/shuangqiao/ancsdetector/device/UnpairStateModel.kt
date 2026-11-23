package com.shuangqiao.ancsdetector.device

/**
 * 解绑事务的统一状态模型（fix10 v4：**只立模型，不接线**）。
 *
 * 演化史（每一版都是被复审打回来的，记在这里免得下一个人重犯）：
 * - v1 把证据分了强度；v2 把副作用写进了状态；
 * - v3 把「系统当前读数」与「事务是否已终结」拆开（[RemovalAcceptance]），
 *   并给读数与副作用加了操作身份；
 * - **v4（本版）** 修 v3 复审点出的四条：
 *   ① 窗口收场读到「仍配对」时，v3 直接返回原状态，事务会**永久卡在 [UnpairPhase.WINDOW_OPEN]**；
 *   ② 同设备重试会把 `acceptance` 重置为 NOT_SENT，**丢掉"上一次请求仍可能落地"这个事实**；
 *   ③ 守卫结果与完成回执不带身份，**旧回执能放行／清掉新动作**；
 *   ④ 连接认领未回执时就把 `debt` 清成 false，进程退出后**恢复责任无归属**。
 *
 * 三条贯穿始终的铁律：
 * 1. **只有强证据能结束事务**；弱证据、时间、"仍然配对"都不能（除非解绑不可能再落地）。
 * 2. **结论与副作用分开**：先落盘结论，再执行副作用，执行前必须过守卫。
 * 3. **责任必须有归属**：任何"要不要重连""要不要清记忆"的问题，都必须能回答
 *    "这件事现在归谁负责"。归不到具体持有者的状态一律不许存在。
 *
 * 跨层边界（复审 §三，本文件**不能**证明，只能规定）：
 * - 蓝牙广播本身不带应用的 `operationId`。接线时不许在收到广播的瞬间贴一个"当前操作 ID"
 *   就声称它属于本次请求；必须由读取动作携带身份（主动直读），广播只能作为"去直读一次"的触发。
 * - `getBondState()` 不保证准确，AOSP 在蓝牙服务不可用的路径上也可能返回 `BOND_NONE`。
 *   所以 [BondReading] 带 [BondReading.serviceAvailable]，服务不可用时读到"未配对"**不算证据**。
 *
 * 全部为纯 Kotlin，无 Android 依赖，无 IO、无时间源。
 *
 * **接线状态**：本文件目前没有任何调用方。未过审前不得接线、不得出包、不得做真实解绑。
 */

/** 证据强度。弱证据只能维持现状，永远不能结束未定论状态。 */
enum class EvidenceStrength {
    /** 系统对这台设备的配对状态给出的明确答复。 */
    STRONG,

    /** 间接读数：配对列表里有/没有。异步解绑进行中时它天然滞后。 */
    WEAK,

    /** 既不能确认也没有否定：读不到，或状态正在变化。 */
    NONE,
}

/**
 * 一次配对状态读数能说明什么。
 *
 * `LIST_ABSENT` 是**弱**证据：它是 fix8 P1-3 那个矛盾的来源——「系统明确拒绝解绑」
 * 加「列表里又读不到它」两项互相打架，换个入口再读一次并不会让矛盾消失。
 */
enum class BondEvidence(val strength: EvidenceStrength) {
    /** `BOND_NONE` 广播，或对具体地址直读 `bondState` 得到未配对。 */
    NONE_CONFIRMED(EvidenceStrength.STRONG),

    /**
     * `BOND_BONDED` 广播或直读得到已配对。
     *
     * 它说的是**现在的配对状态**，不是「这次解绑失败了」——见 [RemovalAcceptance]。
     */
    BONDED_CONFIRMED(EvidenceStrength.STRONG),

    /** 配对列表里没有该设备。 */
    LIST_ABSENT(EvidenceStrength.WEAK),

    /** 配对列表里有该设备。异步删配对可能还没落地。 */
    LIST_PRESENT(EvidenceStrength.WEAK),

    /** `BOND_BONDING`：状态正在变化，等下一次读数。 */
    IN_FLIGHT(EvidenceStrength.NONE),

    /** 无权限、蓝牙关闭、读取异常、列表为空。 */
    UNREADABLE(EvidenceStrength.NONE),
}

/**
 * 一次读数（复审要求的"操作归属"）。
 *
 * 五要素必须一起才构成一次可用于裁决的读数：读的是**哪台设备**、属于**哪次操作**、
 * 在**哪个意愿代次**下发起、**什么时候**采的样、**读的时候蓝牙服务是否可用**。
 *
 * [address] 故意设为非空：任何一次读数都是"关于某个地址"的读数，
 * 连"读不到"也应当指出读的是谁。
 */
data class BondReading(
    val evidence: BondEvidence,
    val address: String,
    val operationId: Long,
    val wishVersion: Long,
    val sampledAtMillis: Long,
    /** 采样时蓝牙服务是否可用。false 时"未配对"不作数（AOSP 服务不可用路径会返回 BOND_NONE）。 */
    val serviceAvailable: Boolean = true,
    /**
     * 这次读数回答的是**哪一次读取请求**（复审 v6 P1-B）。
     *
     * 地址/操作/代次三项在**同一事务内**可能完全相同，光靠它们分不清"这一轮读"
     * 与"上一轮读"。0 表示没有分配身份（只有纯函数表用，生产路径永不为 0）。
     */
    val requestId: Long = 0L,

    /**
     * 发起这次读取的执行实例标识（复审 v7 整批 P1-B）。
     *
     * 同一进程内实例重建后旧异步回调仍可能投递；新实例随机制造`instanceId`，
     * 旧实例迟到读数的`instanceId`必然不同，守卫凭它把旧读数拒成`INCONCLUSIVE`。
     * 空串只用于纯函数表与测试默认值，生产路径不为空。
     */
    val instanceId: String = "",
) {
    /**
     * 扣掉"服务不可用"之后的实际效力。
     *
     * 这一层是复审 §三 的直接要求：读不到不等于没配对，
     * 系统服务挂了返回的 `BOND_NONE` 只是默认值，不是事实。
     */
    val effectiveEvidence: BondEvidence
        get() = if (!serviceAvailable && evidence == BondEvidence.NONE_CONFIRMED) {
            BondEvidence.UNREADABLE
        } else {
            evidence
        }
}

/** 一次读数相对于当前事务的归属。 */
enum class EvidenceOwnership {
    /** 属于这次事务，可以参与裁决。 */
    OURS,

    /** 读的是另一台设备。 */
    OTHER_DEVICE,

    /** 属于另一次解绑操作（操作身份不同）。 */
    OTHER_OPERATION,

    /** 采样时刻早于本次操作开始，属于老读数。 */
    STALE_SAMPLE,

    /** 读数发起时的意愿代次早于本次请求，它回答的是上一个问题。 */
    SUPERSEDED_WISH,
}

/**
 * 一次「请系统解绑」调用到底发生了什么。
 *
 * 复审 P1-C 明确：**不许用布尔表达这件事**。接线时反射调用或系统通信抛异常，
 * 只能得出"调用后结果未知"，不能据此断言系统没收到请求——那会把一次可能的异步解绑
 * 当成"没发出去"，进而提前恢复旧连接。
 */
enum class RemovalRequestOutcome {
    /** 根本没有调用系统（权限不足、前置检查没通过）。对 acceptance 没有任何影响。 */
    NOT_CALLED,

    /** 系统当场接受了这次解绑。**不等于已解绑**，只表示可能还在跑。 */
    ACCEPTED,

    /** 系统当场明确拒绝。只有本事务从未被接受过，才能由此得出"仍然配对"可信。 */
    REJECTED,

    /** 调用了，但结果未知（异常、超时、进程在返回前死掉）。必须按"可能已受理"处理。 */
    UNKNOWN,
}

/**
 * 这次解绑请求在系统里还有没有可能自己完成。
 *
 * 这是「当前配对读数」与「事务是否已终结」之间的桥。只要还可能是 [IN_FLIGHT]，
 * 读到「已配对」就只能理解为**尚未落地**，不能理解为**解绑失败**。
 *
 * 单调性（复审 v3 P1-2）：**一旦 IN_FLIGHT，本事务内不再回退**。
 * 用户重试一次被拒绝，并不会让上一次"已接受"的请求失效——它照样可能迟到完成。
 */
enum class RemovalAcceptance {
    /** 还没调用系统解绑。此时读到已配对，可以判为"这次没有解绑成功"。 */
    NOT_SENT,

    /** 系统已接受、结果未知；或进程在窗口内死掉、无法确认。 */
    IN_FLIGHT,

    /** 系统当场拒绝了这次解绑（且本事务从未被接受过）。此时"仍然配对"是可信的结论。 */
    REJECTED;

    /**
     * 合并"又一次系统请求的结果"。
     *
     * IN_FLIGHT 是吸收态：再多次拒绝也抹不掉"还可能有异步解绑在跑"这件事。
     * [RemovalRequestOutcome.UNKNOWN] 同样只能往上走（复审 P1-C）；
     * [RemovalRequestOutcome.NOT_CALLED] 不改变任何东西。
     */
    fun combineWithNextRequest(outcome: RemovalRequestOutcome): RemovalAcceptance = when (outcome) {
        RemovalRequestOutcome.NOT_CALLED -> this
        RemovalRequestOutcome.ACCEPTED,
        RemovalRequestOutcome.UNKNOWN,
        -> IN_FLIGHT

        RemovalRequestOutcome.REJECTED -> if (this == IN_FLIGHT) IN_FLIGHT else REJECTED
    }

    /** 「仍然配对」能不能当作这次解绑失败的结论。 */
    val bondedIsConclusive: Boolean get() = this != IN_FLIGHT
}


/**
 * 解绑事务的阶段。
 *
 * [AWAITING_STRONG] 的含义是「事务未终结」——不是因为没读到东西，而是因为
 * 现有读数不足以证明事务已经结束（可能还在系统里跑）。
 */
enum class UnpairPhase {
    /** 没有该设备的记录。 */
    IDLE,

    /** 解绑请求已发出（或即将发出），窗口内不自动重连该地址。 */
    WINDOW_OPEN,

    /** 事务未终结：等能证明它结束的读数。 */
    AWAITING_STRONG,

    /** 有界期限用尽仍无定论：转用户确认，不再自动替用户下结论。 */
    NEEDS_USER,

    /** 事务已终结：确认仍配对（可能需要补一次欠下的重连）。 */
    BONDED,

    /** 事务已终结：确认已解绑（还要清设备记忆）。 */
    REMOVED,
}

/** 终态之后还要执行的副作用。 */
enum class PendingEffect {
    NONE,
    FORGET_DEVICE,
    RESTORE_DEBT,
}

/**
 * 副作用执行前必须重新核对的条件（复审要求的「比较后清理」）。
 *
 * 这些条件**不是**可以跳过的最佳实践：把动作排进队列不代表执行时世界还没变。
 * 注意：真正的原子性只能在执行侧实现（读状态与动手之间不能有缝），
 * 模型只能要求"先核对、再动手"并规定核对结果怎么解释。
 */
enum class EffectGuard {
    /** 重新直读该地址，确认它现在仍是未配对，且当前意愿代次没有变。 */
    TARGET_STILL_UNBONDED,

    /** 确认该地址仍是当前目标、意愿代次未变、且该设备当前并未连接。 */
    TARGET_STILL_CURRENT,
}

/**
 * 守卫核对的结果。
 *
 * 复审决策 3 明确：**不许把各种失败合并成一个布尔**，因为三种情况的处置完全不同。
 */
enum class GuardOutcome {
    /** 条件成立，可以执行。 */
    SATISFIED,

    /** 目标或意愿已被用户的新意愿取代：旧动作可以安全作废，通常不必打扰用户。 */
    TARGET_SUPERSEDED,

    /** 读不到、无权限、蓝牙关闭、服务不可用：状态仍不确定，保留待核对并给用户可理解的后续。 */
    INCONCLUSIVE,

    /** 拿到了可靠证据表明原结论已经变了（例如同一地址又配上了）：必须重新协调，不能照旧清理。 */
    CONTRADICTED,

    /**
     * 用户当前**主动暂停**了自动连接（复审 v6 P1-A）。
     *
     * 这不是"被新目标取代"：设备还是这台，欠账也还在，只是现在不许替用户连。
     * 所以既不能执行动作，也不能把待办丢掉，更不该弹窗打扰——等用户恢复再说。
     * 只对 [EffectGuard.TARGET_STILL_CURRENT]（补连）有意义；
     * 清已解绑设备的记忆不受暂停影响。
     */
    PAUSED_BY_USER,
}

/** 转移要求调用方执行的动作。模型自己不做任何 IO。 */
enum class UnpairAction {
    /** 当前状态必须落盘（含"清空记录"）。失败时按 [UnpairPersistPolicy] 降级。 */
    PERSIST,

    /** 立刻取一次强证据（直读 `bondState`），按 [BondReading] 五要素回喂。 */
    READ_STRONG_EVIDENCE,

    /** 再试着让窗口收场一次（上次读到的是"系统还在处理"）。 */
    RETRY_WINDOW_READ,

    /** 按 `nextCheckAtMillis` 安排/重排期限检查。 */
    SCHEDULE_DEADLINE,

    /** 执行副作用之前，先核对 [EffectGuard] 并带着 [EffectTicket] 回喂 onEffectGuardChecked。 */
    CHECK_EFFECT_GUARD,

    /** 清设备记忆并停止连接。只针对记录里的地址，且必须已通过守卫。 */
    FORGET_DEVICE,

    /** 补一次被窗口抑制的重连。带操作身份，连接层据此判定是否仍是同一个待办。 */
    RESTORE_DEBT,

    /** 界面转「解绑结果待确认」，给用户明确的后续动作。 */
    ASK_USER,
}

/**
 * 一次副作用执行的身份票据（复审 v3 P1-3）。
 *
 * 守卫结果与完成回执都必须带着它回来。否则一次迟到的"守卫通过"就能放行一个
 * 全新的动作，一次迟到的"已完成"就能把新动作的标记擦掉。
 */
data class EffectTicket(
    val operationId: Long,
    val effect: PendingEffect,
    val address: String,
    val wishVersion: Long,
)

/** 待执行的副作用及其全部身份信息。 */
data class DeferredEffect(
    val effect: PendingEffect = PendingEffect.NONE,
    val operationId: Long = 0L,
    val address: String = "",
    val wishVersion: Long = 0L,
    val guard: EffectGuard = EffectGuard.TARGET_STILL_CURRENT,
) {
    val isEmpty: Boolean get() = effect == PendingEffect.NONE

    fun ticket(): EffectTicket = EffectTicket(operationId, effect, address, wishVersion)
}

/**
 * 单台设备的解绑事务状态。
 *
 * 代次（wishVersion）与操作身份（operationId）**都不许用 0 当哨兵**（复审 v3 P1-4）：
 * 仓库里的进程内初始代次就可能就是 0，用 0 表示"没有"会让合法的首个事务被当成空值。
 * 所以"有没有"一律用独立的布尔字段表达。
 */
data class UnpairState(
    val phase: UnpairPhase = UnpairPhase.IDLE,
    val address: String? = null,
    /** 持久操作身份：每开一次新事务换一个，跨进程不变。同一事务的重试沿用同一个。 */
    val operationId: Long = 0L,
    /** 开窗时的连接意愿代次。 */
    val requestWishVersion: Long = 0L,
    /** 开窗时刻。早于它的读数一律视为老读数。 */
    val openedAtMillis: Long = 0L,
    /** 系统是否还可能自行完成这次解绑。单调，不会退回 NOT_SENT。 */
    val acceptance: RemovalAcceptance = RemovalAcceptance.NOT_SENT,
    /** 是否欠一次重连。 */
    val debt: Boolean = false,
    /** 欠账**原本所属**的代次，继承时原样保留。 */
    val debtWishVersion: Long = 0L,
    /** 是否存在一次"用户自己连了"的认领，正在等连接层的接管结果。 */
    val debtClaimPending: Boolean = false,
    /** 认领所属的代次。仅在 [debtClaimPending] 为真时有意义。 */
    val debtClaimWishVersion: Long = 0L,
    /** 进入「事务未终结」的**首次**时刻（wall clock）。只写一次。 */
    val awaitingSinceMillis: Long = 0L,
    /** 已发起的强证据直读次数，有界。每次用户主动请求重置。 */
    val strongReads: Int = 0,
    /** 下一次期限检查的绝对时刻；0 表示不需要再检查。 */
    val nextCheckAtMillis: Long = 0L,
    /** 待执行副作用已经自动核对守卫的次数。有界，用户主动重新核对会清零。 */
    val guardChecks: Int = 0,
    /**
     * 待执行副作用被**用户暂停**扣住了（复审 v6 P1-A）。
     *
     * 为真时不许自动核对、不许排期限、不许弹窗：待办留着，等用户恢复自动连接。
     * 它与"核对次数用尽"是两件事——一个是用户不想，一个是系统读不到。
     */
    val effectHeldByUser: Boolean = false,
    /** 窗口收场时系统"还在处理"的读数次数。有界，用尽后转等待而不是继续赖在窗口里。 */
    val windowChecks: Int = 0,
    /**
     * 窗口**第一次**读到"系统还在处理"的时刻（复审 v6 决策 2：次数与时长双约束）。
     *
     * 只写一次。0 表示还没读到过处理中。它是资源与体验上限，**不是**解绑进度的证据。
     */
    val windowFirstCheckAtMillis: Long = 0L,
    /** 终态之后还没跑完的副作用。非空即表示「结论已定但动作没落地」。 */
    val deferred: DeferredEffect = DeferredEffect(),
    /**
     * 这条状态是否已**可靠落盘**（文件写入成功），而非仅停留在内存 Map 里。
     *
     * Android `SharedPreferencesImpl.commit()` 在文件写入失败时仍会更新内存 Map、
     * 却返回 false——于是一次"写失败"的事务可能"内存读得回、磁盘上没有"。
     * [UnpairPendingEffects.execute] 据此把"内存读得回相同票据"与"已可靠落盘"分开：
     * 只有 [durableOnDisk] 为真，待执行副作用才允许放行。
     * 由 [UnpairStateStore] 在写入成功时打上、读回时随状态一起带出。
     */
    val durableOnDisk: Boolean = false,
) {
    /** 仍然占着这台设备：拦自动连接、拦住"结论已定"的假设。 */
    val isActive: Boolean
        get() = phase == UnpairPhase.WINDOW_OPEN ||
            phase == UnpairPhase.AWAITING_STRONG ||
            phase == UnpairPhase.NEEDS_USER

    /** 终态已落盘但副作用未完成。 */
    val hasPendingEffect: Boolean get() = !deferred.isEmpty

    /** 「解绑请求可能已经发到系统」。由 [acceptance] 派生。 */
    val requestMayHaveBeenSent: Boolean get() = acceptance != RemovalAcceptance.NOT_SENT

    /**
     * 现在能不能接一次"重新核对"（复审决策 2：界面按钮可用性应由模型 + 运行环境派生）。
     *
     * 它只回答"事务层面允不允许"，蓝牙权限/开关/页面状态由 UI 自己再叠加。
     *
     * 两条硬规则：
     * - **窗口内一律不允许**（复审 P1-B）：解绑请求可能还在跑，此时改阶段会让迟到的
     *   窗口收场看不到自己的归属，窗口结论就没人合并了。窗口拥有结论权。
     * - **终态但有未完成副作用时允许**（复审 P1-D）：守卫判"读不到"时模型自己会请用户
     *   处理，那就必须让用户真的能催一次；否则提示与可用动作自相矛盾。
     */
    fun canRequestRecheck(nowMillis: Long): Boolean = when {
        phase == UnpairPhase.WINDOW_OPEN -> false
        hasPendingEffect -> true
        !isActive -> false
        strongReads >= 1 && nextCheckAtMillis > nowMillis -> false
        else -> true
    }

    /** 是否拦下自动连接。用户主动连接永远不拦。 */
    fun blocksAutoConnect(): Boolean = isActive
}

/** 一次转移的结果。 */
data class UnpairTransition(
    val state: UnpairState,
    val actions: List<UnpairAction> = emptyList(),
    /** 本次转移是否**必须**落盘成功才能继续。 */
    val requiresDurableState: Boolean = false,
    /** 模型拒绝了这次调用（开窗被拒、读数归属不符、回执不属于当前动作）。 */
    val refused: Boolean = false,
    val reason: String = "",
)

/**
 * 写盘失败后还能做什么。
 *
 * 「停止无效链路」与「不清持久记忆」必须分开：记录存不住时，继续维持一条半死的 GATT
 * 只会让界面显示"已连接"却什么都不通；但清掉设备记忆等于把唯一的恢复线索也删了。
 */
data class PersistOutcome(
    val allowedToProceed: Boolean,
    val canReportSuccess: Boolean,
    val canForgetDevice: Boolean,
    val canStopConnection: Boolean,
)

object UnpairPersistPolicy {
    fun onSuccess(): PersistOutcome = PersistOutcome(
        allowedToProceed = true,
        canReportSuccess = true,
        canForgetDevice = true,
        canStopConnection = true,
    )

    fun onFailure(phase: UnpairPhase): PersistOutcome = when (phase) {
        UnpairPhase.WINDOW_OPEN,
        UnpairPhase.IDLE,
        -> PersistOutcome(false, false, false, false)

        UnpairPhase.AWAITING_STRONG,
        UnpairPhase.NEEDS_USER,
        -> PersistOutcome(true, false, false, true)

        UnpairPhase.BONDED -> PersistOutcome(true, false, false, false)

        UnpairPhase.REMOVED -> PersistOutcome(true, false, false, true)
    }
}

/**
 * 状态转移规则。纯函数：同样的输入永远得到同样的输出，没有时间源、没有 IO。
 */
object UnpairStateModel {
    /**
     * 「事务未终结」的最长等待。
     *
     * **这只是调度策略**：后台调度会延迟，它不是系统保证，更不是解绑完成的证据。
     * 界面不得承诺"60 秒内必有结论"。
     */
    const val DEADLINE_MILLIS = 60_000L

    /** 一次直读没拿到结论后的重试间隔。 */
    const val STRONG_READ_RETRY_MILLIS = 10_000L

    /** 强证据直读次数上限。超过就转用户确认。 */
    const val MAX_STRONG_READS = 2

    /** 未完成副作用的**自动**守卫核对次数上限（复审 P1-D：蓝牙或权限长期不可用时不许无限循环）。 */
    const val MAX_EFFECT_RECHECKS = 3

    /**
     * 窗口收场读到"系统还在处理"时的重试次数上限（复审 v5 P1-C）。
     *
     * 不设上界就会一直赖在窗口里、没人推进；设了上界也只是**转成等待**，
     * 绝不因为它超时就宣称"解绑成功"。
     */
    const val MAX_WINDOW_CHECKS = 3

    /**
     * 窗口"处理中"的**总等待**上限（复审 v6 决策 2）。
     *
     * 与 [MAX_WINDOW_CHECKS] 同时生效，任一条到上限就停止自动轮询。
     * 两者都只是资源策略：后台调度会延迟，**不许**当成"系统解绑完成"，也不许向用户
     * 承诺"到点必有结论"。真机测过之后再调这两个值。
     */
    const val MAX_WINDOW_WAIT_MILLIS = 45_000L

    /**
     * 用户请求解绑。
     *
     * 两条约束：
     * - 上一轮副作用没跑完时**拒绝开窗**，不许静默覆盖（v2 复审 P1-3）；
     * - 同事务重试沿用操作身份与 `openedAtMillis`，并且**保留 IN_FLIGHT**
     *   （v3 复审 P1-2：第二次被拒不代表第一次没在跑）。
     */
    fun onRequestRemoval(
        existing: UnpairState?,
        address: String,
        newOperationId: Long,
        wishVersion: Long,
        nowMillis: Long,
    ): UnpairTransition {
        if (existing != null && existing.hasPendingEffect) {
            return UnpairTransition(
                state = existing,
                actions = listOf(UnpairAction.CHECK_EFFECT_GUARD),
                refused = true,
                reason = "previous episode still owes ${existing.deferred.effect.name} " +
                    "for ${existing.deferred.address}; finish it before opening a new window",
            )
        }
        val sameTransaction = existing != null &&
            existing.isActive &&
            existing.address?.equals(address, ignoreCase = true) == true
        val state = UnpairState(
            phase = UnpairPhase.WINDOW_OPEN,
            address = address,
            operationId = if (sameTransaction) existing!!.operationId else newOperationId,
            requestWishVersion = wishVersion,
            openedAtMillis = if (sameTransaction) existing!!.openedAtMillis else nowMillis,
            // 只有"本事务从未被接受过"才回到 NOT_SENT；曾经被接受就一直保持 IN_FLIGHT。
            acceptance = if (sameTransaction && existing!!.acceptance == RemovalAcceptance.IN_FLIGHT) {
                RemovalAcceptance.IN_FLIGHT
            } else {
                RemovalAcceptance.NOT_SENT
            },
            debt = sameTransaction && existing!!.debt,
            debtWishVersion = if (sameTransaction) existing!!.debtWishVersion else wishVersion,
            debtClaimPending = sameTransaction && existing!!.debtClaimPending,
            debtClaimWishVersion = if (sameTransaction) existing!!.debtClaimWishVersion else 0L,
            awaitingSinceMillis = if (sameTransaction) existing!!.awaitingSinceMillis else 0L,
            strongReads = 0,
            nextCheckAtMillis = 0L,
            deferred = DeferredEffect(),
        )
        return UnpairTransition(
            state = state,
            actions = listOf(UnpairAction.PERSIST),
            requiresDurableState = true,
            reason = "window opened at $nowMillis (operation ${state.operationId})",
        )
    }

    /**
     * 过期未完成事务遇到用户新请求时的诚实收口（真机卡死修复）。
     *
     * 背景：模型会为「事务未终结」产出 [UnpairAction.SCHEDULE_DEADLINE] /
     * [UnpairAction.READ_STRONG_EVIDENCE]，但生产层没有消费者兑现这些动作，
     * 于是 [UnpairPhase.AWAITING_STRONG] 会永久停留，`isActive` 一直为真，
     * `begin()` 便无条件拒绝后续**所有**解绑（连解绑另一台设备也不行）。
     *
     * 这里给出一条有界的出路，且**不放松任何诚实边界**：
     * - 只处理 active、**无待执行副作用**且**期限已过**的事务；有欠账/清记忆的一律不碰；
     * - 必须用端口对旧目标的一次**真实强读数**，读不出/服务不可用一律拒绝，绝不猜；
     * - 读到「已解绑」→ 收口 [UnpairPhase.REMOVED]（解绑确实落地了）；
     * - 读到「仍配对」→ 收口 [UnpairPhase.BONDED]，并**保留** [acceptance] 原值，
     *   不抹掉「系统可能曾接受过请求」这一事实；结论只说「期限过后仍配对」，
     *   绝不声称成功、也不声称「从未执行」。
     */
    fun onStaleTransactionSuperseded(
        state: UnpairState,
        reading: BondReading,
        nowMillis: Long,
        /** 本次收口读取所属的执行实例（P1-3）。空串只用于旧测试/纯函数表。 */
        expectedInstanceId: String = "",
        /** 本次收口读取分配的 requestId（P1-3）。0 表示调用方未分配，不做身份校验。 */
        expectedRequestId: Long = 0L,
        /**
         * 本次读取请求发起时刻（P1-4）。采样必须不早于它，而不只是不早于开窗时刻。
         * Long.MIN_VALUE 表示旧调用方未传、只做开窗时刻校验；生产入口必须传真实值。
         */
        expectedRequestedAtMillis: Long = Long.MIN_VALUE,
    ): UnpairTransition {
        if (!state.isActive || state.hasPendingEffect) {
            return UnpairTransition(state, refused = true, reason = "not a reconcilable stale transaction")
        }
        if (state.nextCheckAtMillis <= 0L || nowMillis < state.nextCheckAtMillis) {
            return UnpairTransition(state, refused = true, reason = "stale transaction deadline has not elapsed")
        }
        val target = state.address
            ?: return UnpairTransition(state, refused = true, reason = "stale transaction has no target")
        // ===== P1-3：完整核对本次读取的身份与时序，拒绝旧实例/旧回执/过期采样 =====
        if (!target.equals(reading.address, ignoreCase = true) ||
            reading.operationId != state.operationId ||
            reading.wishVersion != state.requestWishVersion
        ) {
            return UnpairTransition(state, refused = true, reason = "reading does not belong to the stale transaction")
        }
        if (expectedInstanceId.isNotEmpty() && reading.instanceId != expectedInstanceId) {
            return UnpairTransition(state, refused = true, reason = "reading is from a different instance")
        }
        if (expectedRequestId != 0L && reading.requestId != expectedRequestId) {
            return UnpairTransition(state, refused = true, reason = "reading is not this reconcile request")
        }
        // 采样必须不早于开窗时刻：更早的采样回答的是开窗前的问题，不能作本次结论。
        if (reading.sampledAtMillis < state.openedAtMillis) {
            return UnpairTransition(state, refused = true, reason = "reading sampled before the transaction opened")
        }
        // P1-4：采样还必须不早于**本次读取请求发起时刻**。否则一条"开窗后、本次请求前"
        // 的旧读数，即便带了匹配的身份，也会被用于本次收口。
        if (expectedRequestedAtMillis != Long.MIN_VALUE &&
            reading.sampledAtMillis < expectedRequestedAtMillis
        ) {
            return UnpairTransition(state, refused = true, reason = "reading sampled before this reconcile request")
        }
        if (!reading.serviceAvailable) {
            return UnpairTransition(state, refused = true, reason = "bluetooth service unavailable for stale reconciliation")
        }

        // ===== P1-1：IN_FLIGHT 的旧请求不能只凭期限到 + 仍配对就结案 =====
        // 期限/nextCheck 只是"何时重查"的调度信息，不是"系统解绑已结束"的凭证。
        // 只要旧请求仍可能 asynchronously 生效，就必须保留 active 责任并请用户显式处置，
        // 不能把 IN_FLIGHT 收成非活动终态、让新设备事务覆盖旧地址的责任。
        if (reading.effectiveEvidence == BondEvidence.BONDED_CONFIRMED &&
            state.acceptance == RemovalAcceptance.IN_FLIGHT
        ) {
            val escalated = state.copy(
                phase = UnpairPhase.NEEDS_USER,
                nextCheckAtMillis = 0L,
                // IN_FLIGHT 单调事实、debt、欠账全部原样保留，绝不覆盖。
            )
            return UnpairTransition(
                state = escalated,
                actions = listOf(UnpairAction.PERSIST, UnpairAction.ASK_USER),
                requiresDurableState = true,
                reason = "stale IN_FLIGHT request still bonded after deadline: " +
                    "responsibility retained, awaiting explicit user resolution",
            )
        }

        return when (reading.effectiveEvidence) {
            // ===== P1-2：已解绑的强读数收口到 REMOVED，但保留清记忆欠账（不抹责任）=====
            // 系统配对表与 App 的 LastDeviceStore 是两份数据，系统列表刷新不会自动清 App 记忆。
            // 挂带守卫的 FORGET_DEVICE，让执行侧在执行前重新核对目标/意愿，避免误清新设备。
            BondEvidence.NONE_CONFIRMED -> UnpairTransition(
                state = state.copy(
                    phase = UnpairPhase.REMOVED,
                    nextCheckAtMillis = 0L,
                    debtClaimPending = false,
                    debtClaimWishVersion = 0L,
                    guardChecks = 0,
                    windowChecks = 0,
                    deferred = DeferredEffect(
                        effect = PendingEffect.FORGET_DEVICE,
                        operationId = state.operationId,
                        address = target,
                        // P1-5：FORGET_DEVICE 用开窗代次（与标准 settle 一致），
                        // 不借用 debtWishVersion（0 是合法代次，不能被当哨兵替换）。
                        wishVersion = state.requestWishVersion,
                        guard = EffectGuard.TARGET_STILL_UNBONDED,
                    ),
                ),
                actions = listOf(UnpairAction.PERSIST, UnpairAction.CHECK_EFFECT_GUARD),
                requiresDurableState = true,
                reason = "stale transaction reconciled: target unpaired; FORGET_DEVICE obligation retained",
            )

            // ===== P1-2：仅当旧请求已能定论（NOT_SENT/REJECTED）且仍配对，才安全收成 BONDED =====
            // 若期间 Accumulate 了欠账（debt 或认领），不能抹掉，改成带守卫的 RESTORE_DEBT 待办。
            BondEvidence.BONDED_CONFIRMED -> {
                // P1-D：debtClaimPending 表示用户连接层**正在接管**（等接管结果回调），
                // 此时绝不能清 claim 去重挂 RESTORE_DEBT——那会与正在进行的 GATT 连接冲突、
                // 造成重复连接。保持 claim 原样，等真正的接管结果回来再按模型处理。
                // 只有纯 debt（无在途 claim）才挂带守卫的 RESTORE_DEBT。
                if (state.debtClaimPending) {
                    return UnpairTransition(
                        state = state.copy(
                            phase = UnpairPhase.BONDED,
                            nextCheckAtMillis = 0L,
                            guardChecks = 0,
                            windowChecks = 0,
                            // debtClaimPending / debtClaimWishVersion 原样保留，绝不清除。
                        ),
                        actions = listOf(UnpairAction.PERSIST),
                        requiresDurableState = true,
                        reason = "stale reconciled as bonded; in-flight user connection claim kept intact",
                    )
                }
                // P1-5：纯 debt 欠账用真实 debtWishVersion，0 是合法代次原样保留，不设哨兵。
                val owesReconnect = state.debt
                UnpairTransition(
                    state = state.copy(
                        phase = UnpairPhase.BONDED,
                        nextCheckAtMillis = 0L,
                        guardChecks = 0,
                        windowChecks = 0,
                        debtClaimPending = false,
                        debtClaimWishVersion = 0L,
                        deferred = if (owesReconnect) {
                            DeferredEffect(
                                effect = PendingEffect.RESTORE_DEBT,
                                operationId = state.operationId,
                                address = target,
                                wishVersion = state.debtWishVersion,
                                guard = EffectGuard.TARGET_STILL_CURRENT,
                            )
                        } else {
                            DeferredEffect()
                        },
                    ),
                    actions = if (owesReconnect) {
                        listOf(UnpairAction.PERSIST, UnpairAction.CHECK_EFFECT_GUARD)
                    } else {
                        listOf(UnpairAction.PERSIST)
                    },
                    requiresDurableState = true,
                    reason = "stale conclusive request reconciled as bonded; " +
                        if (owesReconnect) "owed reconnect retained" else "no outstanding obligation",
                )
            }

            else -> UnpairTransition(
                state,
                refused = true,
                reason = "no conclusive reading for the stale transaction: ${reading.effectiveEvidence.name}",
            )
        }
    }

    /**
     * 窗口收口。
     *
     * 与指数读到同一套归属校验（v2 复审 P1-4）。归属不符直接拒绝，窗口保持打开。
     *
     * **[request] 与既有 acceptance 取并**（v3 复审 P1-2 / v4 复审 P1-C）：
     * 曾经被接受过的事务，这一次被拒绝也不改变"还可能有异步解绑在跑"；
     * 而"调用后结果未知"必须按已受理处理——不得当成明确拒绝。
     */
    fun onWindowClosed(
        state: UnpairState,
        reading: BondReading,
        request: RemovalRequestOutcome,
        currentWishVersion: Long,
        currentAddress: String?,
        nowMillis: Long,
    ): UnpairTransition {
        if (state.phase != UnpairPhase.WINDOW_OPEN) {
            return UnpairTransition(state, reason = "window already closed")
        }
        val ownership = ownershipOf(state, reading)
        if (ownership != EvidenceOwnership.OURS) {
            return UnpairTransition(
                state = state,
                refused = true,
                reason = "window closed with evidence that is not ours: ${ownership.name}",
            )
        }
        val closed = state.copy(acceptance = state.acceptance.combineWithNextRequest(request))
        val evidence = reading.effectiveEvidence
        return if (evidence.strength == EvidenceStrength.STRONG) {
            settle(closed, evidence, nowMillis, currentWishVersion, currentAddress, "window closed: ${evidence.name}")
        } else {
            enterAwaiting(closed, nowMillis, "window closed: ${evidence.name} is ${evidence.strength.name}")
        }
    }

    /**
     * 窗口收场时系统说"这次配对还在处理"（[BondReadResult.InProgress]）。
     *
     * 复审 v5 P1-C：这一条以前没人接——窗口既关不掉、也没有任何后续调度，
     * 事务就永久赖在 [UnpairPhase.WINDOW_OPEN] 里。现在给一个有界的自我推进：
     *
     * - 还没用尽次数 → 安排下一次窗口读数（[UnpairAction.RETRY_WINDOW_READ]）；
     * - 用尽 → 转 [UnpairPhase.AWAITING_STRONG]，并因为"系统明说在处理中"把
     *   acceptance 升到 [RemovalAcceptance.IN_FLIGHT]（这是**保守**方向：不会误报成功）。
     *
     * 无论哪条路径都**不下结论**：处理中永远不是"已解绑"，也不是"解绑失败"。
     */
    fun onWindowReadInProgress(
        state: UnpairState,
        nowMillis: Long,
    ): UnpairTransition {
        if (state.phase != UnpairPhase.WINDOW_OPEN) {
            return UnpairTransition(state, reason = "no window to retry at $nowMillis")
        }
        val firstAt = if (state.windowFirstCheckAtMillis > 0L) {
            state.windowFirstCheckAtMillis
        } else {
            nowMillis
        }
        val checks = state.windowChecks + 1
        // 复审 v6 决策 2：次数与经过时间**同时**约束，任一到上限就停止自动轮询。
        val waited = nowMillis - firstAt
        val outOfChecks = checks >= MAX_WINDOW_CHECKS
        val outOfTime = waited >= MAX_WINDOW_WAIT_MILLIS
        if (outOfChecks || outOfTime) {
            return enterAwaiting(
                state.copy(
                    acceptance = RemovalAcceptance.IN_FLIGHT,
                    windowChecks = checks,
                    windowFirstCheckAtMillis = firstAt,
                ),
                nowMillis,
                "the system kept reporting a removal in progress " +
                    "($checks checks / ${waited}ms): awaiting a definitive reading",
            )
        }
        return UnpairTransition(
            state = state.copy(
                acceptance = RemovalAcceptance.IN_FLIGHT,
                windowChecks = checks,
                windowFirstCheckAtMillis = firstAt,
                nextCheckAtMillis = nowMillis + STRONG_READ_RETRY_MILLIS,
            ),
            actions = listOf(UnpairAction.PERSIST, UnpairAction.SCHEDULE_DEADLINE),
            requiresDurableState = true,
            reason = "the system is still processing the removal " +
                "($checks/$MAX_WINDOW_CHECKS, ${waited}/${MAX_WINDOW_WAIT_MILLIS}ms): retrying the window read",
        )
    }

    /**
     * 喂一次配对状态读数。
     *
     * 五条硬规则：
     * ① **窗口内任何证据都不收口**（欠账只能在窗口收口时合并）；
     * ② **只有 STRONG 能离开「事务未终结」**；
     * ③ **读数必须属于这台设备、这次操作、这个时间之后**；
     * ④ **读数不能比本次请求还老**；
     * ⑤ **「仍然配对」在解绑还可能落地时不是结论**。
     */
    fun onEvidence(
        state: UnpairState,
        reading: BondReading,
        currentWishVersion: Long,
        currentAddress: String?,
        nowMillis: Long,
        /** 本次读取请求（复审 193650 P1-B）：传入时强制校验读数确实属于它。 */
        expectedRequest: BondReadRequest? = null,
    ): UnpairTransition {
        if (state.phase == UnpairPhase.WINDOW_OPEN) {
            return UnpairTransition(state, reason = "window owns the conclusion at $nowMillis")
        }
        if (!state.isActive) {
            return UnpairTransition(state, reason = "no active record")
        }
        if (expectedRequest != null &&
            (!reading.belongsTo(expectedRequest) || reading.sampledAtMillis < expectedRequest.requestedAtMillis)
        ) {
            return UnpairTransition(state, refused = true, reason = "evidence is not this read request")
        }
        val ownership = ownershipOf(state, reading)
        if (ownership != EvidenceOwnership.OURS) {
            return UnpairTransition(state, refused = true, reason = "evidence is not ours: ${ownership.name}")
        }
        val evidence = reading.effectiveEvidence
        if (evidence.strength != EvidenceStrength.STRONG) {
            return UnpairTransition(state, reason = "weak evidence cannot settle: ${evidence.name}")
        }
        return settle(state, evidence, nowMillis, currentWishVersion, currentAddress, "strong evidence: ${evidence.name}")
    }

    /**
     * 期限到点。
     *
     * 两种用途：
     * ① 事务未终结 → 要一次强证据直读；
     * ② 有未完成副作用且守卫当时是"读不到" → 重新核对一次守卫（不是重新执行结论）。
     *
     * 第 ② 类**自动**核对是有界的（复审 P1-D）：用尽后不再自己安排期限，
     * 只留待用户主动重新核对（[UnpairState.canRequestRecheck] 此时仍为真）。
     */
    fun onDeadline(
        state: UnpairState,
        nowMillis: Long,
    ): UnpairTransition {
        if (state.hasPendingEffect) {
            if (state.effectHeldByUser) {
                // 复审 v6 P1-A：用户主动暂停期间，既不轮询也不打扰，只等着他回来。
                return UnpairTransition(state, reason = "the pending effect is held by the user at $nowMillis")
            }
            if (state.guardChecks >= MAX_EFFECT_RECHECKS) {
                return UnpairTransition(
                    state = state,
                    reason = "automatic guard rechecks are exhausted at $nowMillis: waiting for the user",
                )
            }
            if (state.nextCheckAtMillis > 0L && nowMillis < state.nextCheckAtMillis) {
                return UnpairTransition(state, listOf(UnpairAction.SCHEDULE_DEADLINE), reason = "effect recheck not due")
            }
            return UnpairTransition(
                state = state,
                actions = listOf(UnpairAction.CHECK_EFFECT_GUARD),
                reason = "rechecking the pending ${state.deferred.effect.name}",
            )
        }
        if (state.phase == UnpairPhase.WINDOW_OPEN) {
            // 复审 v5 P1-C：窗口收场读到"还在处理"时必须有下一次检查，
            // 否则窗口是关不掉也没人推进的死状态。
            if (state.windowChecks > 0 && state.nextCheckAtMillis > 0L && nowMillis >= state.nextCheckAtMillis) {
                return UnpairTransition(
                    state = state,
                    actions = listOf(UnpairAction.RETRY_WINDOW_READ),
                    reason = "retrying the window read: the system was still processing at the last attempt",
                )
            }
            return UnpairTransition(state, listOf(UnpairAction.SCHEDULE_DEADLINE), reason = "window read not due")
        }
        if (state.phase != UnpairPhase.AWAITING_STRONG) {
            return UnpairTransition(state, reason = "no deadline for ${state.phase.name}")
        }
        if (state.nextCheckAtMillis > 0L && nowMillis < state.nextCheckAtMillis) {
            return UnpairTransition(state, listOf(UnpairAction.SCHEDULE_DEADLINE), reason = "not due yet")
        }
        if (state.strongReads < MAX_STRONG_READS) {
            return UnpairTransition(
                state = state.copy(
                    strongReads = state.strongReads + 1,
                    nextCheckAtMillis = nowMillis + STRONG_READ_RETRY_MILLIS,
                ),
                actions = listOf(
                    UnpairAction.PERSIST,
                    UnpairAction.READ_STRONG_EVIDENCE,
                    UnpairAction.SCHEDULE_DEADLINE,
                ),
                requiresDurableState = true,
                reason = "deadline reached: requesting strong evidence",
            )
        }
        return UnpairTransition(
            state = state.copy(phase = UnpairPhase.NEEDS_USER, nextCheckAtMillis = 0L),
            actions = listOf(UnpairAction.PERSIST, UnpairAction.ASK_USER),
            requiresDurableState = true,
            reason = "deadline reached without a conclusion",
        )
    }

    /**
     * 进程重建后读回记录。
     *
     * 顺序很关键：
     * ① 有未完成副作用 → 只补副作用，先要守卫；
     * ② 有悬空认领（用户点了连接、结果没回来就死了）→ **恢复责任**：
     *    事务已终结且仍欠账 → 重新挂一次带守卫的补连；否则只清悬空标记、欠账留着，
     *    并且**必须把原阶段重新带上轨道**（复审 P1-A：清完认领就返回，会让
     *    AWAITING_STRONG 丢掉期限、让 WINDOW_OPEN 永久停在窗口里）；
     * ③ 窗口内死掉 → 一律 IN_FLIGHT；
     * ④ 期限用落盘的绝对值重新锚定，重启不重置 `strongReads`。
     */
    fun onRestore(
        persisted: UnpairState,
        currentWishVersion: Long,
        currentAddress: String?,
        nowMillis: Long,
    ): UnpairTransition {
        if (persisted.hasPendingEffect) {
            if (persisted.effectHeldByUser) {
                // 复审 v8 批次 P1-A：暂停期重建不主动读。用户主动暂停期间既不轮询也不打扰，
                // 重建后同样不发任何读取请求——等用户回来主动重新核对（onUserConnect / onUserRetry）
                // 才会重新发起带真实身份的读取。只把状态原样接回，不排期、不读、不弹窗。
                return UnpairTransition(
                    state = persisted,
                    reason = "a held effect is restored without an active read at $nowMillis; waiting for the user",
                )
            }
            return UnpairTransition(
                state = persisted,
                actions = listOf(UnpairAction.CHECK_EFFECT_GUARD),
                reason = "replaying ${persisted.deferred.effect.name} for ${persisted.deferred.address}",
            )
        }

        if (persisted.debtClaimPending) {
            val cleared = persisted.copy(debtClaimPending = false, debtClaimWishVersion = 0L)
            if (cleared.phase == UnpairPhase.BONDED && cleared.debt) {
                return UnpairTransition(
                    state = cleared.copy(
                        deferred = DeferredEffect(
                            effect = PendingEffect.RESTORE_DEBT,
                            operationId = cleared.operationId,
                            address = cleared.address ?: "",
                            wishVersion = cleared.debtWishVersion,
                            guard = EffectGuard.TARGET_STILL_CURRENT,
                        ),
                    ),
                    actions = listOf(UnpairAction.PERSIST, UnpairAction.CHECK_EFFECT_GUARD),
                    requiresDurableState = true,
                    reason = "restored with an unanswered connection claim: the reconnect is owed again",
                )
            }
            // 复审 P1-A：清认领之后走与普通重建同一条恢复路径，
            // 该恢复窗口的恢复窗口、该重排期限的重排期限，不能停在没人推进的状态。
            return reviveAfterRestore(
                cleared,
                nowMillis,
                "restored with an unanswered connection claim",
                stateChanged = true,
            )
        }

        return reviveAfterRestore(persisted, nowMillis, "restored", stateChanged = false)
    }

    /**
     * 把落盘阶段重新接上可推进的轨道。
     *
     * [stateChanged] 为真时（清过认领等）额外要求落盘，否则读回的原样不必再写一次。
     */
    private fun reviveAfterRestore(
        state: UnpairState,
        nowMillis: Long,
        reasonPrefix: String,
        stateChanged: Boolean,
    ): UnpairTransition {
        val since = if (state.awaitingSinceMillis > 0L) state.awaitingSinceMillis else nowMillis
        val revived = when (state.phase) {
            UnpairPhase.WINDOW_OPEN -> UnpairTransition(
                state = state.copy(
                    phase = UnpairPhase.AWAITING_STRONG,
                    acceptance = RemovalAcceptance.IN_FLIGHT,
                    awaitingSinceMillis = since,
                    nextCheckAtMillis = since + DEADLINE_MILLIS,
                ),
                actions = listOf(UnpairAction.PERSIST, UnpairAction.SCHEDULE_DEADLINE),
                requiresDurableState = true,
                reason = "$reasonPrefix: mid window, the request may already be in the system",
            )

            UnpairPhase.AWAITING_STRONG -> UnpairTransition(
                state = state.copy(
                    awaitingSinceMillis = since,
                    nextCheckAtMillis = if (state.nextCheckAtMillis > 0L) {
                        state.nextCheckAtMillis
                    } else {
                        since + DEADLINE_MILLIS
                    },
                ),
                actions = listOf(UnpairAction.SCHEDULE_DEADLINE),
                reason = "$reasonPrefix: still open, deadline re-armed",
            )

            UnpairPhase.NEEDS_USER -> UnpairTransition(
                state = state,
                actions = listOf(UnpairAction.ASK_USER),
                reason = "$reasonPrefix: waiting for the user",
            )

            UnpairPhase.IDLE,
            UnpairPhase.BONDED,
            UnpairPhase.REMOVED,
            -> UnpairTransition(state, reason = "$reasonPrefix: ${state.phase.name} as is")
        }
        if (!stateChanged) return revived
        return revived.copy(
            actions = listOf(UnpairAction.PERSIST) + revived.actions.filter { it != UnpairAction.PERSIST },
            requiresDurableState = true,
        )
    }

    /**
     * 用户在「待确认」界面点「重新核对」。
     *
     * 三条规则：
     * - **窗口内明确拒绝**（复审 P1-B）：解绑请求可能还在跑，改阶段会让迟到的窗口收场
     *   看不到自己的归属。窗口拥有结论权，用户此时能做的是等它收场或主动连接。
     * - **有待执行副作用时改走守卫核对**（复审 P1-D）：终态下守卫判"读不到"，
     *   模型自己请用户处理，就必须让这一次点击真的有用；且回喂必须带同一个 [EffectTicket]。
     *   用户主动催一次会把自动核对计数清零，并重新给一个期限。
     * - 其余情况起点不动（重试不续 60 秒）；已有直读在路上时直接返回，不重复读系统。
     */
    fun onUserRetry(
        state: UnpairState,
        currentAddress: String?,
        nowMillis: Long,
    ): UnpairTransition {
        if (state.phase == UnpairPhase.WINDOW_OPEN) {
            return UnpairTransition(
                state = state,
                refused = true,
                reason = "the removal window owns the conclusion: a recheck cannot change it",
            )
        }
        if (!state.isActive && !state.hasPendingEffect) {
            return UnpairTransition(state, reason = "no active record")
        }
        val target = state.address
        if (target != null && currentAddress != null && !target.equals(currentAddress, ignoreCase = true)) {
            return UnpairTransition(state, refused = true, reason = "record belongs to another device: $currentAddress")
        }
        if (state.hasPendingEffect) {
            return UnpairTransition(
                state = state.copy(
                    guardChecks = 0,
                    nextCheckAtMillis = nowMillis + DEADLINE_MILLIS,
                    // 用户主动点"重新核对"就是明确的恢复意图：暂停标记随之解除。
                    effectHeldByUser = false,
                ),
                actions = listOf(
                    UnpairAction.PERSIST,
                    UnpairAction.CHECK_EFFECT_GUARD,
                    UnpairAction.SCHEDULE_DEADLINE,
                ),
                requiresDurableState = true,
                reason = "user asked to re-check the pending ${state.deferred.effect.name}",
            )
        }
        if (!state.canRequestRecheck(nowMillis)) {
            return UnpairTransition(state, reason = "a direct read is already scheduled")
        }
        val since = if (state.awaitingSinceMillis > 0L) state.awaitingSinceMillis else nowMillis
        return UnpairTransition(
            state = state.copy(
                phase = UnpairPhase.AWAITING_STRONG,
                awaitingSinceMillis = since,
                strongReads = maxOf(state.strongReads, 1),
                nextCheckAtMillis = nowMillis + STRONG_READ_RETRY_MILLIS,
            ),
            actions = listOf(
                UnpairAction.PERSIST,
                UnpairAction.READ_STRONG_EVIDENCE,
                UnpairAction.SCHEDULE_DEADLINE,
            ),
            requiresDurableState = true,
            reason = "user asked to re-check",
        )
    }

    /**
     * 用户主动连接。
     *
     * 永远允许，且**永不**被当成解绑完成的证据。
     *
     * 点击只登记"认领"，不结账（复审决策 1）：点一下按钮不等于连接已经恢复。
     * 欠账要等 [onConnectAttemptResult] 回执才算被消费。
     */
    fun onUserConnect(
        state: UnpairState,
        address: String,
        wishVersion: Long,
        nowMillis: Long,
    ): UnpairTransition {
        if (state.hasPendingEffect) {
            // 复审 v8 批次 P1-B：待执行的是 RESTORE_DEBT 时，按"用户此刻连的是哪台"分三种情况：
            // ① 连的是同一台 → 直接**认领**欠账、交连接层接管，不再另排守卫/补连（否则与连接层
            //    正在发起的 GATT 并发建立第二条连接）；
            // ② 连的是另一台 → A 的补连欠账**保留**（责任不丢），但绝不替 A 发起 GATT（不误连）；
            // ③ 其它待执行动作（FORGET_DEVICE 等）→ 按原语义重排一次核对。
            val pending = state.deferred
            if (pending.effect == PendingEffect.RESTORE_DEBT) {
                if (pending.address.equals(address, ignoreCase = true) &&
                    state.debt &&
                    wishVersion >= state.debtWishVersion
                ) {
                    return UnpairTransition(
                        state = state.copy(
                            deferred = DeferredEffect(),
                            effectHeldByUser = false,
                            debtClaimPending = true,
                            debtClaimWishVersion = wishVersion,
                        ),
                        actions = listOf(UnpairAction.PERSIST),
                        requiresDurableState = true,
                        reason = "user actively connecting to ${pending.address} claims the owed ${pending.effect.name}; connection layer takes over",
                    )
                }
                if (!pending.address.equals(address, ignoreCase = true)) {
                    // ② 用户切换到另一台设备：A 的补连欠账保留（等用户回 A 再认领），
                    // 但绝不替 A 发起 GATT。状态原样保留（仍按暂停对待，onDeadline 不自动重排），
                    // 不排守卫、不执行。
                    return UnpairTransition(
                        state = state,
                        reason = "user switched to $address: the owed reconnect for ${pending.address} is kept, not connected now",
                    )
                }
            }
            // 复审 v6 P1-A：暂停期间被扣住的其它补连，在用户重新主动连接时立刻重排一次核对。
            // 用户主动连接是"恢复自动连接"的最强信号，不需要再等期限。
            return UnpairTransition(
                state = state.copy(
                    guardChecks = 0,
                    nextCheckAtMillis = nowMillis,
                    effectHeldByUser = false,
                ),
                actions = listOf(UnpairAction.CHECK_EFFECT_GUARD),
                reason = "user resumed at $nowMillis: re-checking the held ${pending.effect.name}",
            )
        }
        if (!state.isActive) {
            return UnpairTransition(state, reason = "no active record: user connect unaffected")
        }
        val target = state.address
        val sameTarget = target != null && target.equals(address, ignoreCase = true)
        if (!sameTarget) {
            return UnpairTransition(state, reason = "user switched to $address: record and debt kept")
        }
        if (!state.debt || wishVersion < state.debtWishVersion) {
            return UnpairTransition(state, reason = "user connect on same device at $nowMillis")
        }
        return UnpairTransition(
            state = state.copy(debtClaimPending = true, debtClaimWishVersion = wishVersion),
            actions = listOf(UnpairAction.PERSIST),
            requiresDurableState = true,
            reason = "user connect claims the debt at wish $wishVersion; not consumed until taken over",
        )
    }

    /**
     * 连接层回报「用户那次连接到底有没有被接管」。
     *
     * 接管成功才结账；失败则清认领、**欠账留在原地**，事务已终结时重新挂起带守卫的补连。
     * 判断"能不能重新挂账"用的是 `debt` 而不是代次是否为 0——代次 0 是合法值。
     */
    fun onConnectAttemptResult(
        state: UnpairState,
        wishVersion: Long,
        tookOver: Boolean,
        nowMillis: Long,
    ): UnpairTransition {
        if (!state.debtClaimPending || state.debtClaimWishVersion != wishVersion) {
            return UnpairTransition(state, refused = true, reason = "no matching debt claim")
        }
        if (tookOver) {
            return UnpairTransition(
                state = state.copy(debt = false, debtClaimPending = false, debtClaimWishVersion = 0L),
                actions = listOf(UnpairAction.PERSIST),
                requiresDurableState = true,
                reason = "debt consumed: the connection layer took over wish $wishVersion",
            )
        }
        val cleared = state.copy(debtClaimPending = false, debtClaimWishVersion = 0L)
        if (cleared.phase != UnpairPhase.BONDED || !cleared.debt) {
            return UnpairTransition(
                state = cleared,
                actions = listOf(UnpairAction.PERSIST),
                requiresDurableState = true,
                reason = "user connect failed at $nowMillis; debt kept until the transaction concludes",
            )
        }
        return UnpairTransition(
            state = cleared.copy(
                deferred = DeferredEffect(
                    effect = PendingEffect.RESTORE_DEBT,
                    operationId = cleared.operationId,
                    address = cleared.address ?: "",
                    wishVersion = cleared.debtWishVersion,
                    guard = EffectGuard.TARGET_STILL_CURRENT,
                ),
            ),
            actions = listOf(UnpairAction.PERSIST, UnpairAction.CHECK_EFFECT_GUARD),
            requiresDurableState = true,
            reason = "user connect failed; the owed reconnect is armed again",
        )
    }

    /**
     * 副作用执行前的守卫核对结果。
     *
     * [ticket] 必须与当前待执行副作用完全一致，否则视为迟到回执直接拒绝
     * （v3 复审 P1-3：旧守卫的 `true` 不许放行新动作）。
     *
     * 四种结果的处置分开（复审决策 3）：
     * - [GuardOutcome.SATISFIED] → 执行；
     * - [GuardOutcome.TARGET_SUPERSEDED] → 静默作废，不打扰用户；
     * - [GuardOutcome.INCONCLUSIVE] → 保留待核对，安排下一次核对并提示用户；
     * - [GuardOutcome.CONTRADICTED] → 结论被推翻，丢弃动作并把决定权交回用户。
     */
    fun onEffectGuardChecked(
        state: UnpairState,
        ticket: EffectTicket,
        outcome: GuardOutcome,
        nowMillis: Long,
    ): UnpairTransition {
        if (state.deferred.isEmpty) {
            return UnpairTransition(state, refused = true, reason = "no pending effect")
        }
        if (ticket != state.deferred.ticket()) {
            return UnpairTransition(
                state = state,
                refused = true,
                reason = "stale guard result for ${ticket.effect.name}/${ticket.operationId}",
            )
        }
        val pending = state.deferred
        return when (outcome) {
            GuardOutcome.SATISFIED -> UnpairTransition(
                state = state.copy(effectHeldByUser = false),
                actions = listOf(pending.effect.toAction()),
                reason = "guard passed for ${pending.effect.name} on ${pending.address}",
            )

            GuardOutcome.TARGET_SUPERSEDED -> UnpairTransition(
                state = state.copy(
                    deferred = DeferredEffect(),
                    guardChecks = 0,
                    effectHeldByUser = false,
                    debt = if (pending.effect == PendingEffect.RESTORE_DEBT) false else state.debt,
                ),
                actions = listOf(UnpairAction.PERSIST),
                requiresDurableState = true,
                reason = "action dropped at $nowMillis: ${pending.address} was superseded by newer intent",
            )

            GuardOutcome.PAUSED_BY_USER -> UnpairTransition(
                // 复审 v6 P1-A + v8 批次 P1-A：暂停不是"作废"。待办**留着**、欠账**留着**，
                // 只是现在不执行、不自动轮询、不弹窗——用户恢复自动连接后（onUserConnect）会重新排一次核对。
                // 必须把"已暂停"落盘：否则进程重建后读不到 effectHeldByUser 标记，会误以为待办还在排队而重新
                // 发起读取/补连，与"暂停期间不主动读"直接矛盾。落盘后 onRestore 见到 held 直接原样接回、不读。
                state = state.copy(effectHeldByUser = true, nextCheckAtMillis = 0L),
                actions = listOf(UnpairAction.PERSIST),
                requiresDurableState = true,
                reason = "action held at $nowMillis: the user paused auto connect for ${pending.address}",
            )

            GuardOutcome.INCONCLUSIVE -> {
                // 自动核对有界（复审 P1-D）：蓝牙/权限长期不可用时不能无限自我排期，
                // 用尽后只留待用户主动重新核对（canRequestRecheck 仍为真）。
                val checks = state.guardChecks + 1
                if (checks >= MAX_EFFECT_RECHECKS) {
                    UnpairTransition(
                        state = state.copy(
                            guardChecks = checks,
                            nextCheckAtMillis = 0L,
                            effectHeldByUser = false,
                        ),
                        actions = listOf(UnpairAction.PERSIST, UnpairAction.ASK_USER),
                        requiresDurableState = true,
                        reason = "guard still inconclusive after $checks automatic checks at $nowMillis: " +
                            "keeping ${pending.effect.name}, waiting for the user",
                    )
                } else {
                    UnpairTransition(
                        state = state.copy(
                            guardChecks = checks,
                            nextCheckAtMillis = nowMillis + DEADLINE_MILLIS,
                            effectHeldByUser = false,
                        ),
                        actions = listOf(UnpairAction.PERSIST, UnpairAction.ASK_USER, UnpairAction.SCHEDULE_DEADLINE),
                        requiresDurableState = true,
                        reason = "guard inconclusive at $nowMillis: keeping ${pending.effect.name}, asking the user",
                    )
                }
            }

            GuardOutcome.CONTRADICTED -> when (pending.effect) {
                PendingEffect.FORGET_DEVICE -> UnpairTransition(
                    state = state.copy(
                        phase = UnpairPhase.NEEDS_USER,
                        deferred = DeferredEffect(),
                        guardChecks = 0,
                        effectHeldByUser = false,
                    ),
                    actions = listOf(UnpairAction.PERSIST, UnpairAction.ASK_USER),
                    requiresDurableState = true,
                    reason = "cleanup dropped at $nowMillis: ${pending.address} is no longer unbonded",
                )

                PendingEffect.RESTORE_DEBT -> UnpairTransition(
                    state = state.copy(
                        debt = false,
                        deferred = DeferredEffect(),
                        guardChecks = 0,
                        effectHeldByUser = false,
                    ),
                    actions = listOf(UnpairAction.PERSIST),
                    requiresDurableState = true,
                    reason = "reconnect dropped at $nowMillis: ${pending.address} is no longer the target",
                )

                PendingEffect.NONE -> UnpairTransition(state, reason = "no pending effect")
            }
        }
    }

    /**
     * 副作用执行完毕（由调用方在动作成功后回喂）。
     *
     * [ticket] 不符即拒绝：一次迟到的"已完成"不许把新动作的标记擦掉（v3 复审 P1-3）。
     */
    fun onEffectApplied(
        state: UnpairState,
        ticket: EffectTicket,
    ): UnpairTransition {
        if (state.deferred.isEmpty) {
            return UnpairTransition(state, refused = true, reason = "no pending effect")
        }
        if (ticket != state.deferred.ticket()) {
            return UnpairTransition(
                state = state,
                refused = true,
                reason = "stale completion for ${ticket.effect.name}/${ticket.operationId}",
            )
        }
        val applied = state.deferred.effect
        return UnpairTransition(
            state = state.copy(
                deferred = DeferredEffect(),
                guardChecks = 0,
                debt = if (applied == PendingEffect.RESTORE_DEBT) false else state.debt,
            ),
            actions = listOf(UnpairAction.PERSIST),
            requiresDurableState = true,
            reason = "effect applied: ${applied.name}",
        )
    }

    // ---------------------------------------------------------------- 内部

    /** 读数归属。五要素任一不符就不参与裁决。 */
    private fun ownershipOf(state: UnpairState, reading: BondReading): EvidenceOwnership {
        val target = state.address
        if (target == null || !target.equals(reading.address, ignoreCase = true)) {
            return EvidenceOwnership.OTHER_DEVICE
        }
        if (reading.operationId != state.operationId) {
            return EvidenceOwnership.OTHER_OPERATION
        }
        if (reading.sampledAtMillis < state.openedAtMillis) {
            return EvidenceOwnership.STALE_SAMPLE
        }
        if (reading.wishVersion < state.requestWishVersion) {
            return EvidenceOwnership.SUPERSEDED_WISH
        }
        return EvidenceOwnership.OURS
    }

    /**
     * 进入「事务未终结」。
     *
     * 起点取已有值，不取 `nowMillis`：重试、二次窗口、进程重建都不能把期限往后推。
     */
    private fun enterAwaiting(
        state: UnpairState,
        nowMillis: Long,
        reason: String,
    ): UnpairTransition {
        val since = if (state.awaitingSinceMillis > 0L) state.awaitingSinceMillis else nowMillis
        return UnpairTransition(
            state = state.copy(
                phase = UnpairPhase.AWAITING_STRONG,
                awaitingSinceMillis = since,
                nextCheckAtMillis = since + DEADLINE_MILLIS,
            ),
            actions = listOf(UnpairAction.PERSIST, UnpairAction.SCHEDULE_DEADLINE),
            requiresDurableState = true,
            reason = reason,
        )
    }

    /**
     * 用一次读数给事务下结论。
     *
     * - `NONE_CONFIRMED` 永远能收口成已解绑——配对确实没了，这比"请求有没有落地"更有决定性；
     * - `BONDED_CONFIRMED` **只有在解绑不可能再自行完成时**才算"解绑没成功"。
     *   只要 [RemovalAcceptance.IN_FLIGHT]，它只说明"还没落地"。
     *   此时如果事务还停在 [UnpairPhase.WINDOW_OPEN]，必须转到 [UnpairPhase.AWAITING_STRONG]
     *   并安排核对——否则窗口永远不会关，事务永久卡死（v3 复审 P1-1）。
     */
    private fun settle(
        state: UnpairState,
        evidence: BondEvidence,
        nowMillis: Long,
        currentWishVersion: Long,
        currentAddress: String?,
        reason: String,
    ): UnpairTransition {
        val target = state.address
        return when (evidence) {
            BondEvidence.NONE_CONFIRMED -> UnpairTransition(
                state = state.copy(
                    phase = UnpairPhase.REMOVED,
                    nextCheckAtMillis = 0L,
                    debt = false,
                    debtClaimPending = false,
                    debtClaimWishVersion = 0L,
                    guardChecks = 0,
                    windowChecks = 0,
                    deferred = if (target == null) {
                        DeferredEffect()
                    } else {
                        DeferredEffect(
                            effect = PendingEffect.FORGET_DEVICE,
                            operationId = state.operationId,
                            address = target,
                            wishVersion = state.requestWishVersion,
                            guard = EffectGuard.TARGET_STILL_UNBONDED,
                        )
                    },
                ),
                actions = buildList {
                    add(UnpairAction.PERSIST)
                    if (target != null) add(UnpairAction.CHECK_EFFECT_GUARD)
                },
                requiresDurableState = true,
                reason = reason,
            )

            BondEvidence.BONDED_CONFIRMED -> {
                if (!state.acceptance.bondedIsConclusive) {
                    // 系统已接受解绑、只是还没落地：这条读数不能当结论。
                    // 窗口必须在这里关掉并转入等待，否则永远没人再推进它。
                    return if (state.phase == UnpairPhase.WINDOW_OPEN) {
                        enterAwaiting(
                            state,
                            nowMillis,
                            "$reason, but the removal is still in flight: awaiting a definitive reading",
                        )
                    } else {
                        UnpairTransition(state, reason = "$reason, but the removal is still in flight: no conclusion")
                    }
                }
                val sameTarget = target != null && target.equals(currentAddress, ignoreCase = true)
                // 复审 v5：currentAddress 为空**不等于**"用户换了设备"——主动暂停时它就是空的，
                // App 仍然记着这台设备。此时欠账照旧保留，不许因为暂停就悄悄丢掉。
                val stillOurs = target == null || currentAddress == null || sameTarget
                // 欠账三问：还是这台设备吗？有没有被更新的意愿越过？有没有尚未回执的认领？
                val claimPending = state.debtClaimPending
                val superseded = state.debtWishVersion < currentWishVersion
                // 认领未回执时**保留欠账**（责任必须有人持有），但不额外补一次（用户正在连）。
                val keepDebt = state.debt && stillOurs && (!superseded || claimPending)
                val armRestore = keepDebt && !claimPending
                UnpairTransition(
                    state = state.copy(
                        phase = UnpairPhase.BONDED,
                        nextCheckAtMillis = 0L,
                        debt = keepDebt,
                        guardChecks = 0,
                        windowChecks = 0,
                        deferred = if (armRestore) {
                            DeferredEffect(
                                effect = PendingEffect.RESTORE_DEBT,
                                operationId = state.operationId,
                                address = target ?: "",
                                wishVersion = state.debtWishVersion,
                                guard = EffectGuard.TARGET_STILL_CURRENT,
                            )
                        } else {
                            DeferredEffect()
                        },
                    ),
                    actions = buildList {
                        add(UnpairAction.PERSIST)
                        if (armRestore) add(UnpairAction.CHECK_EFFECT_GUARD)
                    },
                    requiresDurableState = true,
                    reason = if (armRestore) {
                        reason
                    } else {
                        "$reason (no immediate reconnect: claim pending, superseded or another device)"
                    },
                )
            }

            else -> UnpairTransition(state, reason = "not a settling evidence: ${evidence.name}")
        }
    }

    private fun PendingEffect.toAction(): UnpairAction = when (this) {
        PendingEffect.FORGET_DEVICE -> UnpairAction.FORGET_DEVICE
        PendingEffect.RESTORE_DEBT -> UnpairAction.RESTORE_DEBT
        PendingEffect.NONE -> UnpairAction.PERSIST
    }
}
