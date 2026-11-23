package com.shuangqiao.ancsdetector.device

/**
 * 解绑事务对系统侧的全部依赖（复审 fix10 v4 §一.1 / v5 §二）。
 *
 * 这个文件**只是边界**：纯 Kotlin，没有任何 Android 类型，也不做 IO。
 * 真实现（BluetoothDevice.removeBond / 反射 / 设备存储）放在接线时补，本轮不接。
 *
 * 四条返回值语义是复审直接给定的，**不许在实现里合并成布尔**：
 *
 * | 端口 | 至少区分 |
 * |---|---|
 * | [requestRemoval] | 未调用 / 已接受 / 明确拒绝 / 调用后结果未知 |
 * | [readBond] | 已配对 / 未配对 / 处理中 / 不可读 |
 * | [forgetDevice] | 已清理 / 本来不存在 / 目标或意愿已变而跳过 / 失败 |
 * | [restoreConnection] | 已接管 / 已有有效连接 / 因新意愿跳过 / 失败 |
 *
 * 实现侧三条硬约束：
 * 1. **[requestRemoval] 与 [readBond] 的身份由端口负责**：读数结果必须带发起时的
 *    [BondReadRequest] 原样返回（复审 v5 P1-B）。调用方拿不到"事后贴标签"的口子——
 *    [toReading] 不再接受地址/代次参数，只从结果自己的请求里取。
 * 2. **[readBond] 的 `serviceAvailable` 必须是真实、保守取得的事实**：AOSP 在服务不可用时
 *    会返回 `BOND_NONE`，那不是"没配对"。
 * 3. **[forgetDevice] / [restoreConnection] 执行时必须自己再核对一次**目标与最新意愿
 *    （复审 v5 P1-D）。守卫只是在排队时核过一遍，排队到动手之间世界还会变。
 */
/**
 * 端口在调用系统解绑时抛出的异常，携带**这次请求到底走到哪一步**的语义
 * （复审 v9 集成批·边界 2）。
 *
 * 四类结果必须分得清，不能把异常一律当成"没执行"：
 * - [RemovalRequestOutcome.NOT_CALLED]：异常发生在**真正调用系统之前**，系统确实一次都没被调用；
 * - [RemovalRequestOutcome.REJECTED]：系统明确拒绝，且本事务从未被接受；
 * - [RemovalRequestOutcome.ACCEPTED]：系统已接受，结果未知；
 * - [RemovalRequestOutcome.UNKNOWN]：**调用已经发出，异常发生在可能提交之后**，
 *   无法证明系统没收到请求——此时绝不能显示"本次没有执行解绑"，也不能丢掉已落盘的恢复依据。
 *
 * 端口实现只有在**确实没调用系统**时才允许报 [RemovalRequestOutcome.NOT_CALLED]；
 * 凡调用已发出但结果不明，一律报 [RemovalRequestOutcome.UNKNOWN]。
 */
class RemovalSubmissionException(
    val outcome: RemovalRequestOutcome,
    message: String,
) : RuntimeException(message)

interface UnpairEffectPort {
    /** 请求系统解绑。**不阻塞等结果**：已接受不等于已解绑。 */
    fun requestRemoval(address: String, operationId: Long): RemovalRequestOutcome

    /** 读该地址当前配对状态。身份由传入的 [BondReadRequest] 固定，结果原样带回。 */
    fun readBond(request: BondReadRequest): BondReadResult

    /**
     * 清设备记忆（系统配对记录 + 应用内设备条目）。
     *
     * 实现必须先比较目标与最新意愿：不一致时返回 `SKIPPED_*`，**不许**当作清完了。
     * "本来就不存在"只有在确认过目标与意愿之后才能返回 `ABSENT`。
     */
    fun forgetDevice(address: String, operationId: Long, wishVersion: Long): ForgetOutcome

    /**
     * 补一次被解绑窗口抑制的重连。
     *
     * 实现必须自己判定"是否还是同一个待办"。`ALREADY_CONNECTED` 只能指
     * **同一目标、当前意愿下有效的通知会话**，不能凭链路打开或界面写着"已连接"就返回。
     */
    fun restoreConnection(address: String, operationId: Long, wishVersion: Long): RestoreOutcome
}

/**
 * 一次读数请求的身份。
 *
 * 它在**发起读取之前**就固定下来，读数结果原样带回。这样"旧操作读到的东西"
 * 不可能被包装成"新操作的读数"——类型上就没有这个口子（复审 v5 P1-B）。
 *
 * [requestId]（复审 v6 P1-B）：同一事务内地址/操作/代次三项会完全相同，光靠它们
 * 分不清"这一轮读"和"上一轮读"。所以每次读取都必须带上一个单调递增的请求序号，
 * 守卫只接受"序号与它要的那一次相同"的读数。0 表示没有分配（只用于纯函数表，
 * 生产路径由编排层从 1 开始分配，永不为 0）。
 */
data class BondReadRequest(
    val address: String,
    val operationId: Long,
    val wishVersion: Long,
    val requestedAtMillis: Long,
    val requestId: Long = 0L,
    /**
     * 发起这次读取的执行实例唯一标识（复审 v7 整批 P1-B）。
     *
     * 同一进程内服务/编排实例重建后，旧异步回调仍可能投递；新实例**不能**沿用老序号
     * 就把它当成新一轮读数。序号`requestId`只在实例内单调递增，实例间可能重用，
     * 所以必须再带一个实例标识——旧实例迟到读数的`instanceId`会与新实例不同，
     * 守卫/编排层据此把它拒成`INCONCLUSIVE`，绝不混进新实例的结论。
     * 不落盘：每次实例/会话重建时随机制造（见模拟编排的`sessionId`）。
     */
    val instanceId: String = "",
)

/**
 * 一次配对状态读取的结果。
 *
 * 与 [BondEvidence] 的区别：[BondEvidence] 是**证据强度**层面的分类，
 * 这里是**系统调用形态**层面的分类——"处理中"根本不是证据，不能拿去裁决。
 */
sealed class BondReadResult {
    /** 发起这次读取时的身份。三种结果都带着它回来。 */
    abstract val request: BondReadRequest

    /** 拿到了一次可用读数。[serviceAvailable] 为假时"未配对"不作数。 */
    data class Reading(
        override val request: BondReadRequest,
        val evidence: BondEvidence,
        val sampledAtMillis: Long = request.requestedAtMillis,
        val serviceAvailable: Boolean = true,
    ) : BondReadResult()

    /** 系统说这次配对的进展还没定（解绑/配对进行中）。不构成任何结论，只能等。 */
    data class InProgress(override val request: BondReadRequest) : BondReadResult()

    /** 读不到：无权限、蓝牙关闭、服务不可用、调用异常。 */
    data class Unreadable(
        override val request: BondReadRequest,
        val cause: String,
        val sampledAtMillis: Long = request.requestedAtMillis,
    ) : BondReadResult()
}

/** 清设备记忆的结果。 */
enum class ForgetOutcome {
    /** 真的删掉了。 */
    FORGOTTEN,

    /** 核对过目标与意愿之后确认本来就不存在（重复执行安全）。与 [FORGOTTEN] 一样按完成处理。 */
    ABSENT,

    /** 记录里的地址已不是当前目标。跳过，并且**不许**当作完成。 */
    SKIPPED_TARGET_CHANGED,

    /** 用户意愿已经更新。跳过，并且**不许**当作完成。 */
    SKIPPED_WISH_CHANGED,

    /** 调用失败。保持待处理，责任不消失。 */
    FAILED,
}

/** 补重连的结果。 */
enum class RestoreOutcome {
    /** 接管成功，欠账被消费。 */
    TAKEN_OVER,

    /** 同一目标、当前意愿下已有有效通知会话（重复执行安全）。与 [TAKEN_OVER] 一样按成功处理。 */
    ALREADY_CONNECTED,

    /** 用户已经换了目标或意愿。跳过，欠账按"被取代"处理。 */
    SKIPPED_NEWER_WISH,

    /** 调用失败。保持待处理，责任不消失。 */
    FAILED,
}

/**
 * 把端口结果翻译成模型能裁决的读数。
 *
 * **不再接受地址/代次参数**：身份只能来自结果自己的 [BondReadResult.request]。
 * [BondReadResult.InProgress] 返回 `null`——它不是读数，不许塞进
 * [UnpairStateModel.onEvidence]，否则"还在处理"会被当成"读到点什么"。
 */
fun BondReadResult.toReading(): BondReading? = when (this) {
    is BondReadResult.Reading -> BondReading(
        evidence = evidence,
        address = request.address,
        operationId = request.operationId,
        wishVersion = request.wishVersion,
        sampledAtMillis = sampledAtMillis,
        serviceAvailable = serviceAvailable,
        requestId = request.requestId,
        instanceId = request.instanceId,
    )

    is BondReadResult.Unreadable -> BondReading(
        evidence = BondEvidence.UNREADABLE,
        address = request.address,
        operationId = request.operationId,
        wishVersion = request.wishVersion,
        sampledAtMillis = sampledAtMillis,
        requestId = request.requestId,
        instanceId = request.instanceId,
    )

    is BondReadResult.InProgress -> null
}

/** 一次读数是不是**就是**这张票据要的那台设备、那次操作、那个意愿。 */
fun BondReading.belongsTo(ticket: EffectTicket): Boolean =
    address.equals(ticket.address, ignoreCase = true) &&
        operationId == ticket.operationId &&
        wishVersion == ticket.wishVersion

/**
 * 一次读数是不是**就是这一次读取**的结果（复审 v6 P1-B）。
 *
 * [belongsTo] 只比设备/操作/意愿，同一事务内两轮读取三项完全相同，分不开。
 * 这里再比 [BondReadRequest.requestId]：旧读数迟到时序号更小，绝不会被当成新一轮。
 */
fun BondReading.belongsTo(request: BondReadRequest): Boolean =
    address.equals(request.address, ignoreCase = true) &&
        operationId == request.operationId &&
        wishVersion == request.wishVersion &&
        requestId == request.requestId &&
        instanceId == request.instanceId
    // requestedAt 与 sampledAt 的比较由调用方按语义做（采样不早于请求发起），
    // 这里只比"身份五要素"；时间不是身份，单列校验。

/**
 * 判断"用户现在到底想要哪台设备"所需的三件事（复审 v5 §二·同批补齐 / v6 决策 4）。
 *
 * 三者（+ 暂停）来源必须分开，**不许用同一个地址冒充**：
 * - [activeAddress]：当前有活动连接目标（**暂停时可以是空**）；
 * - [rememberedAddress]：App 记住的那台设备 ← `LastDeviceStore` 等权威设备记忆；
 * - [wishVersion] / [autoConnectPaused]：用户连接意愿 ← `ConnectionIntentStore`
 *   （`isAutoConnectWanted()` / `isPausedByUser()`）。
 *
 * `PendingBondRemovalStore` 里的是**正在核对的旧解绑目标**，它只描述"账还没算完"，
 * 绝不能拿来当 [rememberedAddress]：那会把"正在核对 B"误当成"App 现在记着 B"。
 *
 * 把"暂停"当成"用户换了设备"会误删/误丢责任；反过来把"换了设备"当成暂停会误连。
 */
data class UnpairTargetContext(
    val activeAddress: String?,
    val rememberedAddress: String?,
    val wishVersion: Long,
    /** 用户是否主动暂停了自动连接。暂停时**不许**替用户补连，但待办与欠账都要留着。 */
    val autoConnectPaused: Boolean = false,
    /**
     * 记住的设备地址是否**可靠落盘**（233521）。普通 apply 保存无回执，内存有 B 不代表
     * 磁盘已用 B 取代 A。守卫撤销"清 A 的责任"前必须要求它为 true，否则进程重建后 A 会复活。
     * 默认 true 保持所有既有构造点兼容；生产 contextProvider 必须传 store 的真实状态。
     */
    val rememberedAddressDurable: Boolean = true,
)

/**
 * 把"读一次 + 比目标比意愿"翻译成 [GuardOutcome]。
 *
 * 纯函数：属于"模型怎么看世界"，不属于"世界长什么样"。
 *
 * 六条判定顺序（顺序本身就是语义）：
 * 1. App 已经不记得这台设备 → [GuardOutcome.TARGET_SUPERSEDED]；
 * 2. 用户已经切到**另一台**设备 → [GuardOutcome.TARGET_SUPERSEDED]；
 *    （`activeAddress` 为空表示暂停，**不**算切换）
 * 3. 补连且用户主动暂停 → [GuardOutcome.PAUSED_BY_USER]（留待办、不执行、不打扰）；
 *    清已解绑设备的记忆**不受暂停影响**（暂停时更需要清干净）。
 * 4. 读数不存在 → [GuardOutcome.INCONCLUSIVE]；
 * 5. 读数不是**这一次读取**的结果（设备/操作/意愿不符，或请求序号不符）
 *    → [GuardOutcome.INCONCLUSIVE]；
 * 6. 按守卫种类看证据。
 *
 * [expected] 必须由调用方在**发起读取之前**创建，并用同一次读取的结果回喂。
 * 传一个事后新造的请求对象等于放弃第 5 条——那正是 v6 P1-B 要堵的口子。
 *
 * RESTORE_DEBT 的"已经连上了"不在这里判：那是执行侧的重复执行安全问题，
 * 由 [RestoreOutcome.ALREADY_CONNECTED] 承接，不需要在执行前多查一次。
 */
object UnpairGuardEvaluator {
    fun evaluate(
        guard: EffectGuard,
        ticket: EffectTicket,
        reading: BondReading?,
        context: UnpairTargetContext,
        expected: BondReadRequest,
    ): GuardOutcome {
        // ① App **一台设备都不记得了** → 这笔旧账没有归属。
        //    注意"记得的是另一台"不等于"这台不能清"：用户可以从已配对列表里删一个
        //    非当前设备，那台本来就不在设备记忆里。
        if (context.rememberedAddress == null) {
            return GuardOutcome.TARGET_SUPERSEDED
        }
        // ② 用户已经产生了**新的连接意愿**（代次前进）：旧账作废。
        //    - 切到「另一台」设备 → 旧账绝对作废；
        //    - **重新选了同一台**这台、且这是一次「清设备记忆」动作 → 也作废：
        //      用户让这台设备重新成了活跃目标，旧的清记忆动作若执行会把新意愿依赖的
        //      设备记忆也抹掉（复审 v7 整批 P1-A）。
        //    暂停 A 不算新意愿（代次不变），所以"仅暂停、A 确认解绑"仍能清旧记忆——
        //    那台设备已经是历史，清干净才对。
        val active = context.activeAddress
        if (context.wishVersion > ticket.wishVersion) {
            if (active != null && !active.equals(ticket.address, ignoreCase = true)) {
                return GuardOutcome.TARGET_SUPERSEDED
            }
            if (guard == EffectGuard.TARGET_STILL_UNBONDED &&
                active != null && active.equals(ticket.address, ignoreCase = true)
            ) {
                return GuardOutcome.TARGET_SUPERSEDED
            }
        }
        // ③ 补连只看一件事：用户现在的目标是不是**这台**。
        //    清已解绑设备的记忆不受这条限制——那台设备已经是历史了，清干净才对。
        if (guard == EffectGuard.TARGET_STILL_CURRENT) {
            if (active != null && !active.equals(ticket.address, ignoreCase = true)) {
                // 活动目标是别人，即使意愿代次没变，也绝不能替它补连。
                return GuardOutcome.TARGET_SUPERSEDED
            }
            if (context.autoConnectPaused) {
                // 复审 v6 P1-A：设备没换、账没清，只是用户现在不想自动连。
                return GuardOutcome.PAUSED_BY_USER
            }
        }
        if (reading == null) {
            return GuardOutcome.INCONCLUSIVE
        }
        if (!reading.belongsTo(ticket) || !reading.belongsTo(expected) ||
            reading.sampledAtMillis < expected.requestedAtMillis
        ) {
            // 迟到的旧读数/旧窗口读数：它回答的是另一次问题，不能拿来放行这一次动作。
            return GuardOutcome.INCONCLUSIVE
        }
        val evidence = reading.effectiveEvidence
        return when (guard) {
            EffectGuard.TARGET_STILL_UNBONDED -> when (evidence) {
                BondEvidence.NONE_CONFIRMED -> GuardOutcome.SATISFIED
                BondEvidence.BONDED_CONFIRMED -> GuardOutcome.CONTRADICTED
                else -> GuardOutcome.INCONCLUSIVE
            }

            EffectGuard.TARGET_STILL_CURRENT -> when (evidence) {
                // 仍配对着这台设备：补连是安全且应该做的。
                BondEvidence.BONDED_CONFIRMED -> GuardOutcome.SATISFIED
                // 配对已经没了：此时"补连"等于凭空造一次配对，绝不能做。
                BondEvidence.NONE_CONFIRMED -> GuardOutcome.CONTRADICTED
                else -> GuardOutcome.INCONCLUSIVE
            }
        }
    }
}

/**
 * 一次编排推进的结果（复审 v6 决策 1 / v7 整批 P1-C）。
 *
 * 三种"保存与继续"状态必须分得清（复审 v7 整批 P1-C：混在一起会酿成"已可靠保存"
 * 与"保存失败但不许说未执行"的错乱）：
 * - [PROCEEDED]：状态已可靠落盘，后续动作可以放心继续；
 * - [NOT_DURABLE]：写盘失败，但降级策略允许在内存继续推进——**系统解绑请求可能
 *   已经发出**，所以**不能**报"本次没有执行解绑"，也**不能**报"已可靠保存"；
 * - [NOT_SAVED]：写盘失败且策略不允许继续，**确认系统解绑请求尚未发出**，才能说
 *   "本次没有执行解绑"。
 *
 * 类型本身是**语言无关**的（复审 v7 整批·语言）：[NOT_SAVED_MESSAGE] / [NOT_DURABLE_MESSAGE]
 * 只是开发期中文占位，UI 必须按类型映射到 `strings.xml`，**不许**把这两个常量直接当最终文案。
 * 资源已就位（`values/values-en/values-es/values-fr` 的 `strings.xml` 均含 `unpair_device_aborted_no_recovery`
 * 对应 `NOT_SAVED`、`unpair_device_not_durable` 对应 `NOT_DURABLE`），接线时按类型选用即可。
 * 诊断串只进日志，不含设备信息。
 */
sealed class UnpairRunOutcome {
    /** 状态已可靠保存，后续动作可以继续。 */
    object PROCEEDED : UnpairRunOutcome()

    /** System removal was not called; the current bond remains unverified. */
    object NOT_SUBMITTED : UnpairRunOutcome()

    /**
     * 无法安全保存：本次**没有**执行解绑。
     *
     * 只有在**确认系统解绑请求尚未发出**时才能用这条——调用之后的保存失败不许复用它。
     */
    data class NOT_SAVED(
        val phase: UnpairPhase,
        val diagnostic: String,
    ) : UnpairRunOutcome() {
        val userMessage: String get() = NOT_SAVED_MESSAGE
    }

    /**
     * 写盘失败，但降级策略允许在内存继续推进（复审 v7 整批 P1-C）。
     *
     * 此时系统解绑请求**可能已发出**，所以用户看到的必须是"操作已在执行、结果未能保存"
     * 这类话，**绝不能是**"本次没有执行解绑"。UI 按类型映射到 [NOT_DURABLE_MESSAGE]。
     */
    data class NOT_DURABLE(
        val phase: UnpairPhase,
        val diagnostic: String,
    ) : UnpairRunOutcome() {
        val userMessage: String get() = NOT_DURABLE_MESSAGE
    }

    /** 模型拒绝（窗口内催核对、旧票据回执、开窗被上一个副作用挡住）。 */
    data class REFUSED(val reason: String) : UnpairRunOutcome()

    /**
     * 系统明确拒绝了本次解绑请求（复审 184851）。
     *
     * 与 [PROCEEDED] 的决定性区别：系统**明确拒绝**时，配对完好、请求确实未提交，
     * 可以按"未执行、可重试"诚实告知；绝不能显示成"已提交删除请求"。
     */
    data class SYSTEM_REJECTED(val reason: String = "system rejected the removal request") : UnpairRunOutcome()

    /**
     * 恢复依据**已可靠落盘**，但系统解绑请求的结果未知、可能已经提交
     * （复审 v9 集成批·边界 2：`port.requestRemoval()` 抛异常或返回 `UNKNOWN`）。
     *
     * 与 [NOT_SAVED] 的区别是决定性的：[NOT_SAVED] 能说"本次没有执行解绑"，
     * 这一条**绝不能**那样说；恢复依据必须原样保留，等后续配对状态证据来收口。
     */
    data class SUBMISSION_UNKNOWN(
        val phase: UnpairPhase,
        val diagnostic: String,
    ) : UnpairRunOutcome()

    /**
     * 恢复依据读不出来（未知版本、关键字段损坏、读取异常）。
     *
     * 与 [NOT_SAVED] 的决定性区别：这一条**绝不能**说"本次没有执行解绑"——
     * 磁盘上可能存着上一轮未完成的、请求可能已提交的事务，只是本次读不懂。
     * 磁盘记录一律原样保留，交给可靠证据或用户确认，不许静默清空。
     */
    data class UNREADABLE_STATE(val diagnostic: String) : UnpairRunOutcome()

    companion object {
        /** 开发期中文占位：UI 必须按 `NOT_SAVED` 类型映射到 `strings.xml`，不许直接当文案。 */
        const val NOT_SAVED_MESSAGE = "暂时无法安全保存操作，本次没有执行解绑，请稍后重试。"

        /**
         * 开发期中文占位：[NOT_DURABLE] 专用提示——系统解绑可能已在运行，不能谎称"未执行"。
         * UI 按 `NOT_DURABLE` 类型映射到 `strings.xml`，不许直接当文案。
         */
        const val NOT_DURABLE_MESSAGE = "操作已在执行，但状态未能保存，请稍后确认结果。"
    }
}
