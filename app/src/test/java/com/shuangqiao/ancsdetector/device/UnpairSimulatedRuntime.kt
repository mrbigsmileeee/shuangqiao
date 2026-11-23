package com.shuangqiao.ancsdetector.device

/**
 * 模拟编排器：把「模型 + 端口 + 落盘」按真实调用顺序串起来，用来验证跨层交错。
 *
 * 它**不是**生产代码，也不会被接线：真实的服务层要做的事（收广播、起线程、调系统 API）
 * 这里全部换成了可编程的假实现与显式回喂，因此可以在 JVM 里把"进程在什么时候死"
 * "写盘在什么时候失败""回执迟到多久"这些真机上极难复现的事按顺序摆出来。
 *
 * 它承担五条真实粘合规则：
 * 1. **没有可靠落盘就不许动系统**：`apply()` 返回结构化结果，只有落盘成功
 *    （或降级策略明确允许）时才去调 [UnpairEffectPort]。用 `refused` 间接判断
 *    是不行的——被拒 ≠ 已保存（v5 P1-A）。
 * 2. **端口回来的东西要过翻译层**：`InProgress` 不是读数、`SKIPPED_*` 不是完成、
 *    `FAILED` 不是失败结论而是"保持待处理"；身份只认结果自带的 [BondReadRequest]（v5 P1-B）。
 * 3. **"系统还在处理"必须有人推进**：交给 [UnpairStateModel.onWindowReadInProgress]，
 *    由模型安排下一次窗口读数或转入等待（v5 P1-C）。
 * 4. **执行副作用必须带"已过守卫"的凭证**，并且动手前**再核一次**目标与意愿（v5 P1-D）。
 * 5. **事务目标 ≠ 当前设备**（v6 P1-C）：`openWindow(address)` 只登记"要给这台设备解绑"，
 *    绝不因此把 currentAddress / rememberedAddress 改成它。删 B 的配对不代表用户
 *    从 A 切到了 B，混为一谈会掩盖删非当前设备时的所有交错。
 *
 * 上下文三件事的来源必须分开（v6 决策 4）：
 * - [currentAddress]：当前活动连接目标，暂停时为 null；
 * - [rememberedAddress]：权威设备记忆（真实实现读 `LastDeviceStore`）；
 * - [currentWishVersion] / [autoConnectPaused]：连接意愿（真实实现读 `ConnectionIntentStore`）。
 * `PendingBondRemovalStore` 里的"正在核对的旧解绑目标"**不能**当 rememberedAddress。
 */
class UnpairSimulatedRuntime(
    private val port: FakeUnpairEffectPort = FakeUnpairEffectPort(),
    private val store: SimulatedStore = SimulatedStore(),
) {
    /** 用户当前连接意愿代次。 */
    var currentWishVersion: Long = 1L

    /** 当前活动连接目标。**暂停时为 null**，不等于"换了设备"。 */
    var currentAddress: String? = null

    /** App 记住的那台设备。换目标不会自动改它，只有新开窗口或显式 remember 才会变。 */
    var rememberedAddress: String? = null

    /** 用户是否主动暂停了自动连接（真实来源 `ConnectionIntentStore.isPausedByUser()`）。 */
    var autoConnectPaused: Boolean = false

    var persistFails: Boolean = false

    var state: UnpairState = UnpairState()
        private set

    /** 观察点：重放、降级、跳过、失败都会记在这里，断言时直接看它。 */
    val events: MutableList<String> = mutableListOf()

    /** 最近一次转移要求执行、但还没执行的动作。 */
    var pending: List<UnpairAction> = emptyList()
        private set

    var scheduledAt: Long? = null
        private set

    /** 最近一次转移是否被模型拒绝（窗口内催核对、旧票据回执等）。 */
    var lastRefused: Boolean = false
        private set

    /** 最近一次写盘失败的结构化结果（v6 决策 1：Service/UI 据此提示用户）。 */
    var lastRunOutcome: UnpairRunOutcome = UnpairRunOutcome.PROCEEDED
        private set

    /** 最近一次写盘失败后得到的降级结论；成功写盘会清空。 */
    var lastPersistOutcome: PersistOutcome? = null
        private set

    /** 最近一次真正发到系统的解绑请求结果。 */
    var lastRequestOutcome: RemovalRequestOutcome = RemovalRequestOutcome.NOT_CALLED
        private set

    /** 通过守卫、允许执行的票据。换动作、换票据都必须重新过守卫。 */
    private val passedTickets: MutableSet<EffectTicket> = mutableSetOf()

    // ------------------------------------------------------------ 读数请求身份（v6 P1-B / v7 整批 P1-B）

    /** 单调递增的读取请求序号；生产实现由编排层从 1 开始分配。仅在当前实例内有效。 */
    private var nextRequestId: Long = 0L

    /** 已经发出过的最大请求序号。比它小的读数一定迟到。 */
    var lastIssuedRequestId: Long = 0L
        private set

    /** 本会话**确实发出过**的请求序号集合（复审 v8 批次 P1-2）：读数回执必须对应其中一条在途请求，
     * 否则（含序号大于已发出但从未登记）一律丢弃，不能仅看"序号不比当前小"。 */
    private val issuedRequestIds: MutableSet<Long> = mutableSetOf()

    // 复审 v9（Phase D 问题 B）：用完整请求生命周期取代"只记已发出序号"。
    /** 仍在途（已发出、尚未收到最终读数）的请求序号。只有它才能被处理；跨设备/并发请求
     *  不因另一请求序号更大而被互相丢弃。 */
    private val inFlightRequestIds: MutableSet<Long> = mutableSetOf()

    /** 已收到最终读数（结算）的请求序号。重复回执直接丢弃，不重复消费。 */
    private val settledRequestIds: MutableSet<Long> = mutableSetOf()

    /** 同一在途请求的 InProgress 只消耗一次窗口检查预算；重复回执不再推进窗口检查次数。 */
    private val windowInProgressCounted: MutableSet<Long> = mutableSetOf()

    /** 在途请求的完整身份（复审 v9 集成项 1）：不能只按序号认；完成/取消后立即移除。 */
    private val inFlightRequests: MutableMap<Long, BondReadRequest> = mutableMapOf()

    /**
     * 本次执行实例的唯一标识（复审 v7 整批 P1-B）。
     *
     * 不落盘：每次实例/会话重建时随机生成，旧实例的迟到读数`instanceId`与之不同，
     * 守卫据此把旧读数拒成`INCONCLUSIVE`。这是"读数序号在新实例里会重用"的唯一解法。
     */
    private var sessionId: String = newSessionId()

    /** 当前窗口那一次读取的请求身份。窗口内的"处理中"必须与它同一个序号才算数。 */
    var windowRequest: BondReadRequest? = null
        private set

    private fun newSessionId(): String =
        java.util.UUID.randomUUID().toString()

    fun context(): UnpairTargetContext =
        UnpairTargetContext(currentAddress, rememberedAddress, currentWishVersion, autoConnectPaused)

    private fun issue(address: String, operationId: Long, wishVersion: Long, nowMillis: Long): BondReadRequest {
        nextRequestId += 1
        lastIssuedRequestId = nextRequestId
        issuedRequestIds += nextRequestId
        inFlightRequestIds += nextRequestId
        settledRequestIds -= nextRequestId
        val request = BondReadRequest(address, operationId, wishVersion, nowMillis, nextRequestId, sessionId)
        inFlightRequests[nextRequestId] = request
        return request
    }

    /** 当前事务的读数身份。每次调用都是**一次新的读取**，序号递增。 */
    fun currentRequest(nowMillis: Long): BondReadRequest =
        issue(state.address ?: "", state.operationId, state.requestWishVersion, nowMillis)

    fun reading(
        evidence: BondEvidence,
        nowMillis: Long,
        request: BondReadRequest = currentRequest(nowMillis),
        serviceAvailable: Boolean = true,
    ): BondReadResult = BondReadResult.Reading(request, evidence, nowMillis, serviceAvailable)

    fun unreadable(
        cause: String,
        nowMillis: Long,
        request: BondReadRequest = currentRequest(nowMillis),
    ): BondReadResult = BondReadResult.Unreadable(request, cause, nowMillis)

    fun inProgress(
        nowMillis: Long,
        request: BondReadRequest = currentRequest(nowMillis),
    ): BondReadResult = BondReadResult.InProgress(request)

    // ------------------------------------------------------------ 设备与意愿（v6 P1-C）

    /** 用户切到这台设备：活动目标与设备记忆一起变，意愿代次一并更新。 */
    fun enterDevice(address: String, wishVersion: Long = currentWishVersion) {
        currentAddress = address
        rememberedAddress = address
        currentWishVersion = wishVersion
        autoConnectPaused = false
    }

    /** 用户主动暂停自动连接：活动目标清空，但设备记忆**保留**。 */
    fun pauseAutoConnect() {
        currentAddress = null
        autoConnectPaused = true
    }

    /** 用户恢复自动连接（并对这台设备发起连接）。 */
    fun resumeAutoConnect(address: String, wishVersion: Long) {
        currentAddress = address
        rememberedAddress = address
        currentWishVersion = wishVersion
        autoConnectPaused = false
    }

    // ---------------------------------------------------------------- 入口

    /**
     * 用户请求解绑：先立状态并落盘，**落盘成功之后**才真正调系统。
     *
     * 复审 v6 P1-C：这里**只**登记事务目标，不碰当前设备/设备记忆。
     * 返回值是结构化结果，UI 可以直接据此提示（v6 决策 1）。
     */
    fun openWindow(
        address: String,
        operationId: Long,
        wishVersion: Long,
        nowMillis: Long,
    ): UnpairRunOutcome {
        val outcome = apply(
            UnpairStateModel.onRequestRemoval(
                state.takeIf { it.phase != UnpairPhase.IDLE },
                address,
                operationId,
                wishVersion,
                nowMillis,
            ),
        )
        if (outcome !is UnpairRunOutcome.PROCEEDED) {
            events += "request_skipped:state_not_durable"
            return outcome
        }
        // 身份用状态里的操作身份，不用传进来的：同一事务重试必须沿用同一个。
        lastRequestOutcome = port.requestRemoval(address, state.operationId)
        events += "request:${lastRequestOutcome.name}"
        return outcome
    }

    /**
     * 窗口收场：先按端口读数，再交给模型。
     *
     * "处理中"不进 [UnpairStateModel.onWindowClosed]（它不是读数），而是交给
     * [UnpairStateModel.onWindowReadInProgress]，由模型安排下一次读数或转入等待。
     *
     * 复审 v6 P1-B：只有**这次窗口自己发起的**那次读取才能推进窗口。
     */
    fun closeWindow(nowMillis: Long) {
        val address = state.address ?: run {
            events += "close_without_target"
            return
        }
        val request = issue(address, state.operationId, state.requestWishVersion, nowMillis)
        windowRequest = request
        val result = port.readBond(request)
        if (result.request != request) {
            // 端口没有原样带回请求身份：不能把这次调用当成"窗口的读数"。
            events += "window_read_mismatched_request"
            return
        }
        events += "window_read:${result::class.simpleName}"
        if (result is BondReadResult.InProgress) {
            apply(UnpairStateModel.onWindowReadInProgress(state, nowMillis))
            windowInProgressCounted += request.requestId
            return
        }
        val reading = result.toReading() ?: return
        apply(
            UnpairStateModel.onWindowClosed(
                state,
                reading,
                lastRequestOutcome,
                currentWishVersion,
                currentAddress,
                nowMillis,
            ),
        )
        inFlightRequestIds -= request.requestId
        inFlightRequests -= request.requestId
        settledRequestIds += request.requestId
    }

    /**
     * 一条迟到的读数。
     *
     * 复审 v6 P1-B：
     * - 序号比已发出的最大值还小 → 一定迟到，直接丢；
     * - `InProgress` 只有属于**当前窗口那一次**读取时才允许推进窗口次数，
     *   否则一次旧操作的"处理中"就能白白消耗掉新窗口的重试预算。
     */
    fun feedReading(result: BondReadResult, nowMillis: Long) {
        val request = result.request
        // 复审 v8 批次 P1-C：
        // - 空 instanceId 或请求序号为 0 → 身份不可验证，未知来源不得升级为可信读数（unverified_reading）；
        // - 非空但属于旧实例（instanceId 与当前会话不符）→ 迟到读数，丢弃（保留 v6 P1-B 语义 stale_reading）；
        // 系统被动广播应走单独事件/复核路径（见 onSystemBondEvent），不伪造当前读取身份。
        // 复审 v9（Phase D 问题 B）：不再用"序号 < 已发出最大值"判迟到——跨设备/并发在途请求
        // 的序号本就互有大小，不能因此互相丢弃；迟到只看实例标识与在途生命周期。
        if (request.instanceId.isEmpty() || request.requestId == 0L) {
            events += "unverified_reading:${request.requestId}"
            return
        }
        if (request.instanceId != sessionId) {
            events += "stale_reading:${request.requestId}"
            return
        }
        // 复审 v8 批次 P1-2：序号必须确实由本会话发出过（含序号大于已发出但从未登记的伪造/错乱）。
        if (request.requestId !in issuedRequestIds) {
            events += "unsolicited_reading:${request.requestId}"
            return
        }
        // 复审 v9（Phase D 问题 B）：用完整请求生命周期取代"只记已发出序号"。
        // - 已结算（收到最终读数）的请求再次回执 → 重复丢弃，不重复消费（duplicate_settled_reading）；
        // - 已发出但不在途（例如 InProgress 之后被结算、或未知回执）→ 不再推进（reading_not_in_flight）；
        // - 仍在途的请求才允许处理；跨设备/并发请求不因另一请求序号更大而被互相丢弃。
        if (request.requestId in settledRequestIds) {
            events += "duplicate_settled_reading:${request.requestId}"
            return
        }
        if (request.requestId !in inFlightRequestIds) {
            events += "reading_not_in_flight:${request.requestId}"
            return
        }
        // 复审 v9 集成项 1：序号在途还不够，必须核对完整请求身份（地址/操作/意愿/实例）；
        // 序号存在但返回的元数据被替换 → 丢弃，绝不按序号误认。
        val issuedRequest = inFlightRequests[request.requestId]
        if (issuedRequest == null || issuedRequest != request) {
            events += "mismatched_request_identity:${request.requestId}"
            return
        }
        val reading = result.toReading()
        if (reading == null) {
            // InProgress：同一在途请求的 InProgress 只消耗一次窗口检查预算；重复回执不再推进窗口检查次数。
            if (state.phase == UnpairPhase.WINDOW_OPEN) {
                if (windowRequest != request) {
                    events += "in_progress_not_our_window:${request.requestId}"
                    return
                }
                if (request.requestId in windowInProgressCounted) {
                    events += "in_progress_already_counted:${request.requestId}"
                    return
                }
                windowInProgressCounted += request.requestId
                apply(UnpairStateModel.onWindowReadInProgress(state, nowMillis))
            } else {
                events += "in_progress_outside_window:${request.requestId}"
            }
            return
        }
        // 最终读数：处理并标记该请求已结算。
        apply(UnpairStateModel.onEvidence(state, reading, currentWishVersion, currentAddress, nowMillis))
        inFlightRequestIds -= request.requestId
        inFlightRequests -= request.requestId
        settledRequestIds += request.requestId
    }

    /** 期限到点。 */
    fun tick(nowMillis: Long) {
        apply(UnpairStateModel.onDeadline(state, nowMillis))
    }

    fun userRetry(nowMillis: Long) {
        apply(UnpairStateModel.onUserRetry(state, currentAddress, nowMillis))
    }

    fun userConnect(wishVersion: Long, nowMillis: Long) {
        val address = currentAddress ?: rememberedAddress ?: return
        currentWishVersion = wishVersion
        apply(UnpairStateModel.onUserConnect(state, address, wishVersion, nowMillis))
    }

    fun connectResult(wishVersion: Long, tookOver: Boolean, nowMillis: Long) {
        apply(UnpairStateModel.onConnectAttemptResult(state, wishVersion, tookOver, nowMillis))
    }

    /**
     * 系统被动广播（如蓝牙栈通知某设备 Bond 状态变化）。
     *
     * 复审 v8 批次 P1-C：广播不能伪造"当前读取身份"，必须发起一次新的、带真实会话身份的请求，
     * 由其回执走正常的读取过滤与守卫流程处理后才能被当作可信读数。
     * 暂停期间不主动读（与 P1-A 一致），只记录事件、等用户回来主动核对。
     */
    fun onSystemBondEvent(address: String, nowMillis: Long) {
        events += "system_bond_event:$address"
        // 复审 v8 批次 P1-1：系统报告某台设备的配对变化 ≠ 用户选择连接了它。被动事件只能作为该设备
        // 状态的线索，**绝不改写**用户当前目标 / 设备记忆 / 连接意愿（currentAddress /
        // rememberedAddress / autoConnectPaused 原样保留）。只在未暂停时，用本会话真实身份对该设备
        // 发起一次新鲜读取；读取是否"属于我们"由模型按当前目标裁决，不伪造当前读取身份。
        if (state.effectHeldByUser || autoConnectPaused) {
            return
        }
        // 用本会话真实身份发起一次新读取，由 feedReading 的正常归属过滤把关。
        val request = issue(address, state.operationId, state.requestWishVersion, nowMillis)
        val result = port.readBond(request)
        if (result.request != request) {
            events += "system_read_mismatched_request"
            return
        }
        feedReading(result, nowMillis)
    }

    /**
     * 连接层在解绑窗口内抑制了一次重连，记下这笔欠账。
     *
     * 真实实现里这是 `ConnectionRepository` 的既有行为；模型不认识"抑制"这个动作，
     * 只认"欠着一次重连"这个事实，所以由编排层把它记录下来。
     */
    fun suppressReconnect(wishVersion: Long) {
        val updated = state.copy(debt = true, debtWishVersion = wishVersion)
        store.save(updated)
        state = updated
        events += "debt_recorded@$wishVersion"
    }

    /** 进程死亡 + 重启：内存状态全丢，只能靠存储。新实例获得全新的会话标识。 */
    fun restart(nowMillis: Long) {
        val loaded = store.load()
        events += if (loaded == null) "restart_without_record" else "restart_at_${loaded.phase}"
        state = loaded ?: UnpairState()
        passedTickets.clear()
        windowRequest = null
        // 复审 v7 整批 P1-B：重建 = 全新执行实例。本地序号从 1 重新开始，
        // 用全新的 sessionId 与旧实例的迟到读数（含同样可能重用的序号）区分开。
        nextRequestId = 0L
        lastIssuedRequestId = 0L
        issuedRequestIds.clear()
        inFlightRequestIds.clear()
        inFlightRequests.clear()
        settledRequestIds.clear()
        windowInProgressCounted.clear()
        sessionId = newSessionId()
        apply(UnpairStateModel.onRestore(state, currentWishVersion, currentAddress, nowMillis))
    }

    // ---------------------------------------------------------------- 副作用

    /** 按守卫结果决定执行还是丢弃。返回真正判定的结果，方便断言。 */
    fun resolveGuard(nowMillis: Long): GuardOutcome? {
        if (!state.hasPendingEffect) {
            events += "guard_without_effect"
            return null
        }
        val ticket = state.deferred.ticket()
        val outcome = evaluateNow(ticket, nowMillis)
        if (outcome == GuardOutcome.SATISFIED) passedTickets += ticket else passedTickets -= ticket
        apply(UnpairStateModel.onEffectGuardChecked(state, ticket, outcome, nowMillis))
        return outcome
    }

    /**
     * 执行清设备记忆。
     *
     * 三道闸门（v5 P1-D）：
     * 1. 必须是当前待执行的动作；
     * 2. **必须已经用同一个票据过了守卫**——跳过守卫直接执行一律拒绝；
     * 3. 动手前用**当前目标、最新意愿、最新一次读取**再核一次，条件变了就按"被取代"丢弃。
     */
    fun executeForget(nowMillis: Long): ForgetOutcome? {
        if (state.deferred.effect != PendingEffect.FORGET_DEVICE) {
            events += "forget_without_effect"
            return null
        }
        if (lastPersistOutcome?.canForgetDevice == false) {
            // 写盘失败降级为"不许清记忆"：结论都没存住，删了就再也恢复不了。
            events += "forget_blocked_by_persist"
            return null
        }
        val ticket = state.deferred.ticket()
        if (ticket !in passedTickets) {
            events += "forget_without_guard"
            return null
        }
        // 执行前再核一次：排队到动手之间目标/意愿可能已经变了（v6 决策 3）。
        val recheck = evaluateNow(ticket, nowMillis)
        if (recheck != GuardOutcome.SATISFIED) {
            events += "forget_recheck:${recheck.name}"
            passedTickets -= ticket
            apply(UnpairStateModel.onEffectGuardChecked(state, ticket, recheck, nowMillis))
            return null
        }
        val outcome = port.forgetDevice(ticket.address, ticket.operationId, ticket.wishVersion)
        events += "forget:${outcome.name}"
        passedTickets -= ticket
        when (outcome) {
            ForgetOutcome.FORGOTTEN,
            ForgetOutcome.ABSENT,
            -> apply(UnpairStateModel.onEffectApplied(state, ticket))

            ForgetOutcome.SKIPPED_TARGET_CHANGED,
            ForgetOutcome.SKIPPED_WISH_CHANGED,
            -> apply(UnpairStateModel.onEffectGuardChecked(state, ticket, GuardOutcome.TARGET_SUPERSEDED, nowMillis))

            ForgetOutcome.FAILED -> events += "forget_failed_kept"
        }
        return outcome
    }

    /** 执行补重连。同样三道闸门；只有 TAKEN_OVER / ALREADY_CONNECTED 才算把欠账花掉。 */
    fun executeRestore(nowMillis: Long): RestoreOutcome? {
        if (state.deferred.effect != PendingEffect.RESTORE_DEBT) {
            events += "restore_without_effect"
            return null
        }
        if (state.debtClaimPending) {
            // 复审 v8 批次 P1-B：欠账已被用户主动连接认领、交由连接层接管，
            // 模型不再另起 GATT，避免与连接层正在进行的连接并发建立第二条。
            events += "restore_claimed"
            return null
        }
        val ticket = state.deferred.ticket()
        if (ticket !in passedTickets) {
            events += "restore_without_guard"
            return null
        }
        val recheck = evaluateNow(ticket, nowMillis)
        if (recheck != GuardOutcome.SATISFIED) {
            events += "restore_recheck:${recheck.name}"
            passedTickets -= ticket
            apply(UnpairStateModel.onEffectGuardChecked(state, ticket, recheck, nowMillis))
            return null
        }
        val outcome = port.restoreConnection(ticket.address, ticket.operationId, ticket.wishVersion)
        events += "restore:${outcome.name}"
        passedTickets -= ticket
        when (outcome) {
            RestoreOutcome.TAKEN_OVER,
            RestoreOutcome.ALREADY_CONNECTED,
            -> apply(UnpairStateModel.onEffectApplied(state, ticket))

            RestoreOutcome.SKIPPED_NEWER_WISH ->
                apply(UnpairStateModel.onEffectGuardChecked(state, ticket, GuardOutcome.TARGET_SUPERSEDED, nowMillis))

            RestoreOutcome.FAILED -> events += "restore_failed_kept"
        }
        return outcome
    }

    // ---------------------------------------------------------------- 内部

    /**
     * 现在读一次，并按当前目标/意愿判守卫。
     *
     * 请求身份在**发起之前**创建，读数必须带着同一个序号回来；
     * 否则宁可判"不可判定"，也不拿一个来路不明的读数放行动作（v6 P1-B）。
     */
    private fun evaluateNow(ticket: EffectTicket, nowMillis: Long): GuardOutcome {
        val request = issue(ticket.address, ticket.operationId, ticket.wishVersion, nowMillis)
        val result = port.readBond(request)
        val reading = if (result.request == request) result.toReading() else null
        return UnpairGuardEvaluator.evaluate(state.deferred.guard, ticket, reading, context(), request)
    }

    /**
     * 返回结构化结果。把"保存与继续"分成三种（复审 v7 整批 P1-C）：
     * [UnpairRunOutcome.PROCEEDED] 已可靠保存；[UnpairRunOutcome.NOT_DURABLE] 保存失败但
     * 降级允许内存继续（系统请求可能已发出）；[UnpairRunOutcome.NOT_SAVED] 保存失败且
     * 不允许继续（确认系统请求尚未发出）。
     */
    private fun apply(transition: UnpairTransition): UnpairRunOutcome {
        lastRefused = transition.refused
        if (transition.refused) {
            events += "refused"
            pending = emptyList()
            val refused = UnpairRunOutcome.REFUSED(transition.reason)
            lastRunOutcome = refused
            return refused
        }
        val mustPersist = transition.requiresDurableState ||
            transition.actions.contains(UnpairAction.PERSIST)
        // persisted = true 表示状态已可靠落盘；false 表示写盘失败但降级允许内存继续。
        var persisted = true
        if (mustPersist) {
            if (persistFails) {
                events += "persist_failed@${transition.state.phase.name}"
                val outcome = UnpairPersistPolicy.onFailure(transition.state.phase)
                lastPersistOutcome = outcome
                if (outcome.allowedToProceed) {
                    // 写盘失败但降级策略允许在内存继续：状态照常推进，但**不**报"已可靠保存"，
                    // 也**不**报"本次没有执行解绑"——系统解绑请求可能早就发出了（本步之前已落盘过）。
                    events += "proceeded_in_memory@${transition.state.phase.name}"
                    persisted = false
                } else {
                    // 状态与存储都不许被改：没存住就当没发生过。
                    events += "aborted@${transition.state.phase.name}"
                    pending = emptyList()
                    val notSaved = UnpairRunOutcome.NOT_SAVED(
                        transition.state.phase,
                        "persist_failed@${transition.state.phase.name}",
                    )
                    lastRunOutcome = notSaved
                    return notSaved
                }
            } else {
                store.save(transition.state)
                lastPersistOutcome = null
            }
        }
        state = transition.state
        pending = transition.actions.filter { it != UnpairAction.PERSIST }
        transition.actions.forEach { action ->
            when (action) {
                UnpairAction.SCHEDULE_DEADLINE -> scheduledAt = state.nextCheckAtMillis.takeIf { it > 0L }
                UnpairAction.ASK_USER -> events += "ask_user"
                UnpairAction.READ_STRONG_EVIDENCE -> events += "read_requested"
                UnpairAction.RETRY_WINDOW_READ -> events += "window_read_requested"
                UnpairAction.CHECK_EFFECT_GUARD -> events += "guard_requested:${state.deferred.effect.name}"
                else -> Unit
            }
        }
        val result: UnpairRunOutcome = if (persisted) {
            UnpairRunOutcome.PROCEEDED
        } else {
            UnpairRunOutcome.NOT_DURABLE(
                transition.state.phase,
                "persist_failed@${transition.state.phase.name}",
            )
        }
        lastRunOutcome = result
        return result
    }
}

/** 内存存储。写失败时不改动上一次成功快照——这正是"记录停在旧状态"的来源。 */
class SimulatedStore {
    private var snapshot: UnpairState? = null
    var writes: Int = 0
        private set

    fun save(state: UnpairState) {
        snapshot = state
        writes += 1
    }

    fun load(): UnpairState? = snapshot
}
