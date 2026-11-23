package com.shuangqiao.ancsdetector.device

/**
 * 统一解绑事务的编排器（复审 v9 隔离集成批复核·三处边界）。
 *
 * 与上一批的 [RecoveryRecordGate] 不同，这里保存的是**统一模型的完整窗口状态和
 * 操作身份**（[UnpairState]：phase / address / operationId / requestWishVersion /
 * openedAtMillis / acceptance / 欠账 / 期限 / 待执行副作用），不是旧式
 * `PendingBondRemoval`（只有地址 + 欠账 + 成因 + 时刻，且默认确定性 SETTLED）。
 *
 * 编排顺序（顺序本身就是契约，不许调换）：
 * 0. **先读回已恢复事务**：ABSENT 才开新窗口；RESTORED 交给 [UnpairStateModel.onRequestRemoval]
 *    裁决；NEEDS_CONFIRMATION 一律停下，绝不静默清空恢复依据（第 3 处）。
 * 1. 已有未完成事务（isActive）或待执行副作用（hasPendingEffect）时，
 *    **不得覆盖旧恢复依据**：返回拒绝，端口零调用、磁盘不动（第 1 处）。
 * 2. **先把恢复依据可靠落盘**；写失败/异常 → [UnpairRunOutcome.NOT_SAVED]，端口零调用；
 * 3. 调 [UnpairEffectPort.requestRemoval]；异常不得向外传播，按
 *    [RemovalSubmissionException.outcome] 归入四态之一；
 * 4. 把请求结果并入统一模型的 [RemovalAcceptance]（单调，IN_FLIGHT 是吸收态），再落盘；
 *    这一步写失败 → [UnpairRunOutcome.NOT_DURABLE]，且**绝不丢第一次的恢复依据**；
 * 5. 按四态返回结构化结果：确实未调用 / 明确拒绝 / 已接受 / 可能已提交。
 *
 * [restore] / [feed] 返回 [UnpairStepResult]，把「状态是否可靠保存」显式交给调用方：
 * 写失败或异常时 [UnpairStepPersistence.NOT_DURABLE]，且 [UnpairStepResult.executableActions]
 * 为空 —— 依赖持久化成功的清理／补连动作一律不许执行（第 2 处），但内存态与磁盘上的
 * 旧恢复依据都保留，安全恢复责任不丢。
 *
 * **纯 Kotlin、未接线**：只依赖 [UnpairStateStore] / [UnpairEffectPort] 两个接口，
 * 不含 Android 类型，也不引用 `BondRemover`。隔离 JVM 测试经 [IsolatedUnpairHarness]
 * 强制注入假端口。生产真实解绑路径 `MainViewModel.unpairDevice → BondRemover.removeBond`
 * 保持原样。
 */
class UnpairTransactionCoordinator(
    private val store: UnpairStateStore,
    private val port: UnpairEffectPort,
) {
    /** 内存中的事务状态；进程被杀后由 [restore] 从 Store 重新读回。 */
    var state: UnpairState = UnpairState()
        private set

    /** 最近一次系统请求的结果（四态，许是异常带出来的）。 */
    var lastRequestOutcome: RemovalRequestOutcome = RemovalRequestOutcome.NOT_CALLED
        private set

    /**
     * 可靠落盘：先以"未确认可靠"标记写入，确认**两次**写入都成功，才把本次事务标记为已可靠落盘。
     *
     * 两次写入的返回值**都必须检查**（用户复审第 1 处裁定）：
     * - 第一次写入（[UnpairState.durableOnDisk] = false）失败 → 直接失败，端口零调用；
     * - 第二次写入（[UnpairState.durableOnDisk] = true）失败 → **同样视为失败**，
     *   立即回滚成"未确认可靠"再返回 false。这一步是旧的"两次写入 + 标志位"方案漏掉的：
     *   若忽略第二次写入的返回值，第二次写入失败却已更新内存（Android
     *   `SharedPreferencesImpl.commit()` 在文件写入失败时仍会更新内存 Map、却返回 false）
     *   会把 [UnpairState.durableOnDisk] = true 泄漏进内存，后续 `store.read()` 读回 true，
     *   令 [UnpairPendingEffects.execute] 误把"内存读得回"当成"已可靠落盘"而放行副作用。
     *
     * 回滚保证：无论第二次写入是否悄悄改了内存，本函数返回 false 时，内存与磁盘都应是
     * "未确认可靠"（回滚本身若也失败是更极端的连续写失败，留待真实环境单独记录，且至少
     * 本函数仍返回 false，端口不会被调用）。
     */
    private fun writeDurably(state: UnpairState): Boolean {
        if (!store.write(state.copy(durableOnDisk = false))) return false
        if (!store.write(state.copy(durableOnDisk = true))) {
            // 第二次写入失败：可能已把 durableOnDisk=true 泄漏进内存，立即回滚成未确认可靠。
            try {
                store.write(state.copy(durableOnDisk = false))
            } catch (ignored: Exception) {
                // 回滚也失败：极端连续写失败，至少保证本函数返回 false，端口不被调用。
            }
            return false
        }
        return true
    }

    /**
     * 整段「读旧事务 → 裁决 → 写新事务 → 调端口」在 [UnpairStateStore.serialized]
     * 的共享互斥边界内执行。两个编排器共享同一后端时，后到者必定读到前者已落盘的
     * 事务，被「未完成事务不许覆盖」挡住，端口最多被调用一次。
     */
    fun begin(
        address: String,
        operationId: Long,
        wishVersion: Long,
        nowMillis: Long,
    ): UnpairRunOutcome = store.serialized {
        beginLocked(address, operationId, wishVersion, nowMillis)
    }

    private fun beginLocked(
        address: String,
        operationId: Long,
        wishVersion: Long,
        nowMillis: Long,
    ): UnpairRunOutcome {
        // ⓪ 读回已恢复事务。读取异常同样视为「读不出来」，绝不静默当成空事务。
        val read = try {
            store.read()
        } catch (e: Exception) {
            UnpairStateRead.NEEDS_CONFIRMATION("transaction read failed: ${e.javaClass.simpleName}")
        }
        val existing = when (read) {
            is UnpairStateRead.ABSENT -> null
            is UnpairStateRead.RESTORED -> read.state
            is UnpairStateRead.NEEDS_CONFIRMATION -> {
                lastRequestOutcome = RemovalRequestOutcome.NOT_CALLED
                return UnpairRunOutcome.UNREADABLE_STATE(read.diagnostic)
            }
        }

        // P1-C（跨重建持久规则）：读回"终态"（非活动、无待办）却未确认可靠落盘时，
        // 这条终态可能是写失败时泄漏的内存值、从未真正落盘。无论哪个协调器实例、
        // 无论是否进程重建，都不能把它当"旧事务已结案"来放行新事务——一律阻断。
        // 这不依赖进程内警报，仅依据状态自身的 durableOnDisk 事实，因此跨重建仍成立。
        if (existing != null &&
            (existing.phase == UnpairPhase.REMOVED || existing.phase == UnpairPhase.BONDED) &&
            !existing.hasPendingEffect && !existing.durableOnDisk
        ) {
            lastRequestOutcome = RemovalRequestOutcome.NOT_CALLED
            return UnpairRunOutcome.UNREADABLE_STATE(
                "a terminal state was read without a durable-on-disk confirmation",
            )
        }

        // ① 卡死事务收口（必须在裁决之前）：生产层无人兑现模型产出的期限/强证据动作，
        // AWAITING_STRONG 会永久停留并让下面的 isActive 闸门拒绝后续所有解绑（含另一台设备）。
        // 只对「过期且无副作用」的旧事务做一次真实读数收口；读不出或仍有欠账时返回原状态，
        // 由下面的闸门照旧 REFUSED，绝不猜、绝不覆盖未落盘的恢复依据。
        val effectiveExisting = reconcileIfStale(existing, nowMillis)

        // P1-3：若同后端的任一实例曾发生收口落盘失败且内存可能被污染，读到非活动终态时
        // 不得把它当可靠结论放行——泄漏的 BONDED/REMOVED 可能从未真正落盘。
        // 用共享警报（按 storageIdentity）而非本实例标志，覆盖同后端的新协调器实例。
        if (UnpairReconcileAlarms.isMarked(store.storageIdentity) && effectiveExisting != null &&
            !effectiveExisting.isActive && !effectiveExisting.hasPendingEffect
        ) {
            state = effectiveExisting
            lastRequestOutcome = RemovalRequestOutcome.NOT_CALLED
            return UnpairRunOutcome.UNREADABLE_STATE(
                "reconcile write was not durable; a terminal state cannot be trusted",
            )
        }

        // ② 把（收口后的）状态交给模型裁决：模型会因「旧副作用未完成」而拒绝。
        val transition = UnpairStateModel.onRequestRemoval(
            effectiveExisting, address, operationId, wishVersion, nowMillis,
        )
        if (transition.refused) {
            state = effectiveExisting ?: UnpairState()
            lastRequestOutcome = RemovalRequestOutcome.NOT_CALLED
            return UnpairRunOutcome.REFUSED(transition.reason)
        }
        // 未完成事务（窗口还开着 / 仍欠副作用）不许被新请求覆盖，同设备与另一设备一视同仁。
        if (effectiveExisting != null && (effectiveExisting.isActive || effectiveExisting.hasPendingEffect)) {
            state = effectiveExisting
            lastRequestOutcome = RemovalRequestOutcome.NOT_CALLED
            return UnpairRunOutcome.REFUSED(
                "unfinished transaction in ${effectiveExisting.phase.name} for ${effectiveExisting.address}; " +
                    "settle it before opening a new window",
            )
        }

        val opened = transition.state

        // ② 恢复依据先可靠落盘；失败绝不调系统。
        val persisted = try {
            writeDurably(opened)
        } catch (ignored: Exception) {
            false
        }
        if (!persisted) {
            lastRequestOutcome = RemovalRequestOutcome.NOT_CALLED
            return UnpairRunOutcome.NOT_SAVED(
                UnpairPhase.IDLE,
                "unified transaction state not persisted",
            )
        }
        state = opened.copy(durableOnDisk = true)

        // ③ 调端口。异常不是"没调用"，而是必须保留语义的第四态来源。
        lastRequestOutcome = try {
            port.requestRemoval(address, operationId)
        } catch (e: RemovalSubmissionException) {
            e.outcome
        } catch (ignored: Exception) {
            // 未分类异常一律保守：无法证明系统没收到请求 → 可能已提交。
            RemovalRequestOutcome.UNKNOWN
        }

        // ④ 结果并入统一模型（acceptance 单调），再落盘；失败不丢第一次的依据。
        val advanced = state.copy(
            acceptance = state.acceptance.combineWithNextRequest(lastRequestOutcome),
        )
        state = advanced
        val advancedSaved = try {
            writeDurably(advanced)
        } catch (ignored: Exception) {
            false
        }
        if (!advancedSaved) {
            return UnpairRunOutcome.NOT_DURABLE(
                advanced.phase,
                "acceptance update not durable; recovery record retained",
            )
        }

        // ⑤ 四态分别给出结果，不许合并成布尔。
        return when (lastRequestOutcome) {
            RemovalRequestOutcome.NOT_CALLED -> UnpairRunOutcome.NOT_SUBMITTED

            // REJECTED 是系统明确拒绝：配对完好、请求未提交，不能与已接受混为 PROCEEDED。
            RemovalRequestOutcome.REJECTED -> UnpairRunOutcome.SYSTEM_REJECTED()
            RemovalRequestOutcome.ACCEPTED -> UnpairRunOutcome.PROCEEDED

            RemovalRequestOutcome.UNKNOWN -> UnpairRunOutcome.SUBMISSION_UNKNOWN(
                advanced.phase,
                "submission result unknown; recovery record retained",
            )
        }
    }

    /**
     * 把一条「过期且无副作用」的卡死事务按真实配对状态收口，返回收口后的状态。
     *
     * 只在 serialized 边界内被调用（[begin] 持有同一把锁）。三条红线：
     * - 仍欠副作用（清记忆/补连）或仍在期限内的活动事务，一律原样返回，绝不提前收口；
     * - 只用端口对旧目标的一次真实强读数裁决，读不出/服务不可用一律原样返回，绝不猜；
     * - 收口结论必须**可靠落盘**才生效；写失败则原样返回，让调用方照旧 REFUSED。
     *
     * 收口不执行任何系统副作用（不清配对、不清记忆）：它只把一条僵死的记录诚实结案，
     * 目的仅是释放单值事务槽，让用户的下一条解绑请求能被受理。
     */
    /**
     * 本编排实例的唯一身份（P1-3）：实例重建后必然不同，旧实例的迟到读数据此被拒。
     * 进程内单调递增的请求序号（P1-3）：同一实例内每轮收口分配新号，旧回执序号更小。
     */
    private val reconcileInstanceId: String = java.util.UUID.randomUUID().toString()
    private var reconcileRequestSeq: Long = 0L

    private fun reconcileIfStale(existing: UnpairState?, nowMillis: Long): UnpairState? {
        if (existing == null || !existing.isActive || existing.hasPendingEffect) return existing
        if (existing.nextCheckAtMillis <= 0L || nowMillis < existing.nextCheckAtMillis) return existing
        val target = existing.address ?: return existing

        // P1-3：新分配本次读取身份，不再硬编码 requestId=1 / instanceId=stale-reconcile。
        val requestId = ++reconcileRequestSeq
        val request = BondReadRequest(
            address = target,
            operationId = existing.operationId,
            wishVersion = existing.requestWishVersion,
            requestedAtMillis = nowMillis,
            requestId = requestId,
            instanceId = reconcileInstanceId,
        )
        val reading = try {
            port.readBond(request).toReading()
        } catch (ignored: Exception) {
            null
        } ?: return existing

        val reconciled = UnpairStateModel.onStaleTransactionSuperseded(
            existing, reading, nowMillis,
            expectedInstanceId = reconcileInstanceId,
            expectedRequestId = requestId,
            // P1-4：生产入口必须校验采样不早于本次请求发起时刻。
            expectedRequestedAtMillis = request.requestedAtMillis,
        )
        if (reconciled.refused) return existing

        val saved = try {
            writeDurably(reconciled.state)
        } catch (ignored: Exception) {
            false
        }
        if (!saved) {
            // P1-3：写失败可能已把终态（BONDED/REMOVED, durableOnDisk=true）泄漏进 store 内存。
            // 立即尝试用旧状态覆盖写回；并在同后端共享警报上登记"收口结论不可信"，
            // 让**任何**同后端协调器实例（不只是本实例）在读到终态时都阻断。
            val restored = runCatching { store.write(existing.copy(durableOnDisk = false)) }.getOrDefault(false)
            if (restored) {
                // 回滚成功：旧 active 状态已恢复，终态未遗留，可清除旧警报。
                UnpairReconcileAlarms.clear(store.storageIdentity)
            } else {
                // 回滚也失败：无法证明内存未被污染，登记共享警报，后续读到终态一律阻断。
                UnpairReconcileAlarms.mark(store.storageIdentity)
            }
            return existing
        }
        state = reconciled.state.copy(durableOnDisk = true)
        lastRequestOutcome = RemovalRequestOutcome.NOT_CALLED
        return state
    }

    /**
     * 进程 / Service 重建：**新实例**从真实 Store 读回完整事务，用统一模型
     * [UnpairStateModel.onRestore] 接回可推进轨道。
     *
     * 窗口内重建会把 phase 从 WINDOW_OPEN 提到 AWAITING_STRONG 且 acceptance 置
     * IN_FLIGHT —— 即"请求可能仍在系统里跑"，不能凭一次仍配对的瞬时读数结案。
     */
    fun restore(
        nowMillis: Long,
        currentWishVersion: Long,
        currentAddress: String?,
    ): UnpairStepResult = store.serialized {
        restoreLocked(nowMillis, currentWishVersion, currentAddress)
    }

    private fun restoreLocked(
        nowMillis: Long,
        currentWishVersion: Long,
        currentAddress: String?,
    ): UnpairStepResult {
        val read = try {
            store.read()
        } catch (e: Exception) {
            UnpairStateRead.NEEDS_CONFIRMATION("transaction read failed: ${e.javaClass.simpleName}")
        }
        if (read is UnpairStateRead.NEEDS_CONFIRMATION) {
            // 磁盘上的恢复依据原样保留；只报「读不出来」，不静默当成空事务、不 clear。
            return UnpairStepResult(
                state = UnpairState(),
                rawReason = read.diagnostic,
                rawRefused = false,
                persistence = UnpairStepPersistence.NEEDS_CONFIRMATION,
                executableActions = emptyList(),
                diagnostic = read.diagnostic,
            )
        }
        val loaded = (read as? UnpairStateRead.RESTORED)?.state ?: UnpairState()
        val restored = UnpairStateModel.onRestore(
            loaded, currentWishVersion, currentAddress, nowMillis,
        )
        state = restored.state
        return persist(restored.state, restored)
    }

    /**
     * 对当前 active 事务（AWAITING_STRONG / NEEDS_USER）做一次真实强读数重核（复审 184851 P1-1）。
     *
     * 这是生产链缺失的"查看/重新核对"入口：它先按当前事务身份预分配读取请求，
     * 由调用方传入的 [read] 实际读系统配对状态，再交给 [feed] 统一裁决。
     * - 旧设备实际已解绑（NONE_CONFIRMED）→ 收口 REMOVED 并挂 FORGET_DEVICE，责任可继续兑现；
     * - 仍配对且在飞（IN_FLIGHT）→ 保留 NEEDS_USER，不谎称完成，等用户再核对；
     * - 读数不可读/服务不可用 → 原样保留，绝不靠过期时间结案。
     *
     * @param read 由调用方执行的真实读数，必须原样带回传入的 [BondReadRequest]。
     */
    fun recheckStale(
        nowMillis: Long,
        currentWishVersion: Long,
        currentAddress: String?,
        requestFactory: BondReadRequestFactory,
        read: (BondReadRequest) -> BondReadResult,
    ): UnpairStepResult = store.serialized {
        val current = when (val r = store.read()) {
            is UnpairStateRead.RESTORED -> r.state
            else -> {
                return@serialized UnpairStepResult(
                    state = UnpairState(),
                    rawReason = "no reliable transaction to recheck",
                    rawRefused = true,
                    persistence = UnpairStepPersistence.NEEDS_CONFIRMATION,
                    executableActions = emptyList(),
                )
            }
        }
        if (!current.isActive || current.address == null) {
            return@serialized UnpairStepResult(
                state = current,
                rawReason = "no active transaction to recheck",
                rawRefused = false,
                persistence = UnpairStepPersistence.NOT_REQUIRED,
                executableActions = emptyList(),
            )
        }
        // 先固定本次读取身份，再读——身份由工厂预分配，读数原样带回，杜绝事后贴标签。
        val ticket = EffectTicket(
            current.operationId, PendingEffect.NONE, current.address, current.requestWishVersion,
        )
        val request = requestFactory.create(ticket, nowMillis)
        val reading = try {
            read(request).toReading()
        } catch (ignored: Exception) {
            null
        }
        if (reading == null) {
            return@serialized UnpairStepResult(
                state = current, rawReason = "recheck reading unavailable", rawRefused = false,
                persistence = UnpairStepPersistence.NOT_REQUIRED, executableActions = emptyList(),
            )
        }
        // P1-B：本次重核读数的完整身份校验——端口可能返回旧回执/旧实例/伪贴样本。
        // belongsTo(request) 校验 address/operationId/wishVersion/requestId/instanceId 全匹配；
        // 采样还必须不早于本次请求发起时刻。任一不符即拒绝，责任原样保留。
        if (!reading.belongsTo(request) || reading.sampledAtMillis < request.requestedAtMillis) {
            return@serialized UnpairStepResult(
                state = current,
                rawReason = "recheck reading is not this request (stale receipt or wrong instance/sample)",
                rawRefused = false,
                persistence = UnpairStepPersistence.NOT_REQUIRED,
                executableActions = emptyList(),
            )
        }
        // 喂给统一模型的 onEvidence：它只接受 STRONG，且核对归属与采样时序。
        val transition = UnpairStateModel.onEvidence(
            current, reading, currentWishVersion, currentAddress, nowMillis,
            expectedRequest = request,
        )
        state = transition.state
        persist(transition.state, transition)
    }

    /** 喂一条读数，交给统一模型裁决；返回结构化结果，写失败时屏蔽依赖持久化的副作用。 */
    fun feed(
        reading: BondReading,
        nowMillis: Long,
        currentWishVersion: Long,
        currentAddress: String?,
    ): UnpairStepResult = store.serialized {
        feedLocked(reading, nowMillis, currentWishVersion, currentAddress)
    }

    private fun feedLocked(
        reading: BondReading,
        nowMillis: Long,
        currentWishVersion: Long,
        currentAddress: String?,
    ): UnpairStepResult {
        val transition = UnpairStateModel.onEvidence(
            state, reading, currentWishVersion, currentAddress, nowMillis,
        )
        state = transition.state
        val result = persist(transition.state, transition)
        // 让内存态的"已可靠落盘"标记与刚刚实际写入的结果保持一致。
        state = state.copy(durableOnDisk = result.persistence == UnpairStepPersistence.SAVED)
        return result
    }

    private fun persist(next: UnpairState, transition: UnpairTransition): UnpairStepResult {
        val mustPersist = transition.requiresDurableState ||
            transition.actions.contains(UnpairAction.PERSIST)
        if (!mustPersist) {
            return UnpairStepResult(
                state = next,
                rawReason = transition.reason,
                rawRefused = transition.refused,
                persistence = UnpairStepPersistence.NOT_REQUIRED,
                executableActions = transition.actions,
            )
        }
        val saved = try {
            writeDurably(next)
        } catch (ignored: Exception) {
            false
        }
        return if (saved) {
            UnpairStepResult(
                state = next,
                rawReason = transition.reason,
                rawRefused = transition.refused,
                persistence = UnpairStepPersistence.SAVED,
                executableActions = transition.actions,
            )
        } else {
            // 状态没可靠保存：不许执行清理/补连，也不许误报已保存。
            // 内存态与磁盘旧依据都保留，恢复责任不丢。
            UnpairStepResult(
                state = next,
                rawReason = transition.reason,
                rawRefused = transition.refused,
                persistence = UnpairStepPersistence.NOT_DURABLE,
                executableActions = emptyList(),
                diagnostic = "state transition was not persisted",
            )
        }
    }

    /**
     * 窗口收场：用一次系统读数把 [UnpairPhase.WINDOW_OPEN] 推进到结论
     * （[UnpairPhase.AWAITING_STRONG] / [UnpairPhase.REMOVED] / [UnpairPhase.BONDED]）。
     *
     * 只应在窗口内调用：窗口拥有结论权，窗口外调用会被模型拒绝（返回 no-op 转移）。
     * [request] 的身份必须由调用方在发起读取前用同一个 [BondReadRequestFactory] 固定，
     * 且其 `operationId` / `wishVersion` 必须与当前事务一致，否则归属校验会拒成 OTHER_OPERATION。
     */
    fun closeWindow(
        reading: BondReading,
        request: BondReadRequest,
        nowMillis: Long,
        currentWishVersion: Long,
        currentAddress: String?,
    ): UnpairStepResult = store.serialized {
        val existing = when (val read = store.read()) {
            is UnpairStateRead.RESTORED -> read.state
            is UnpairStateRead.ABSENT -> return@serialized UnpairStepResult(
                state = UnpairState(),
                rawReason = "",
                rawRefused = false,
                persistence = UnpairStepPersistence.NEEDS_CONFIRMATION,
                executableActions = emptyList(),
                diagnostic = "no transaction to close",
            )
            is UnpairStateRead.NEEDS_CONFIRMATION -> return@serialized UnpairStepResult(
                state = UnpairState(),
                rawReason = read.diagnostic,
                rawRefused = false,
                persistence = UnpairStepPersistence.NEEDS_CONFIRMATION,
                executableActions = emptyList(),
                diagnostic = read.diagnostic,
            )
        }
        val transition = UnpairStateModel.onWindowClosed(
            existing, reading, lastRequestOutcome, currentWishVersion, currentAddress, nowMillis,
        )
        state = transition.state
        persist(transition.state, transition)
    }

    /** 窗口内系统回复「还在处理」：转入等待或安排下一次窗口读数（不闭幕、不结案）。 */
    fun windowInProgress(nowMillis: Long): UnpairStepResult = store.serialized {
        val existing = when (val read = store.read()) {
            is UnpairStateRead.RESTORED -> read.state
            else -> UnpairState()
        }
        val transition = UnpairStateModel.onWindowReadInProgress(existing, nowMillis)
        state = transition.state
        persist(transition.state, transition)
    }

    /**
     * 窗口内读一次系统配对状态并据此收场（只读一次，身份由 [requestFactory] 固定）。
     *
     * 读取结果若为 [BondReadResult.InProgress] 走 [windowInProgress]；否则经
     * [BondReadResult.toReading] 转成 [BondReading] 交给 [closeWindow]。
     * 身份读取请求固定用当前事务的 `operationId` / `requestWishVersion` / `address`。
     */
    fun pollWindow(
        requestFactory: BondReadRequestFactory,
        nowMillis: Long,
        currentWishVersion: Long,
        currentAddress: String?,
    ): UnpairStepResult {
        val ticket = EffectTicket(
            state.operationId, PendingEffect.NONE, state.address ?: "", state.requestWishVersion,
        )
        val request = requestFactory.create(ticket, nowMillis)
        return when (val result = port.readBond(request)) {
            is BondReadResult.InProgress -> windowInProgress(nowMillis)
            else -> {
                val reading = result.toReading()
                if (reading == null) {
                    UnpairStepResult(
                        state = state,
                        rawReason = "",
                        rawRefused = false,
                        persistence = UnpairStepPersistence.NOT_REQUIRED,
                        executableActions = emptyList(),
                        diagnostic = "window read did not resolve to a reading",
                    )
                } else {
                    closeWindow(reading, request, nowMillis, currentWishVersion, currentAddress)
                }
            }
        }
    }

    /** 副作用执行成功后回喂模型，清掉待执行副作用（与 [UnpairSimulatedRuntime] 的 `onEffectApplied` 对齐）。 */
    fun confirmEffect(ticket: EffectTicket, nowMillis: Long): UnpairStepResult = store.serialized {
        val existing = when (val read = store.read()) {
            is UnpairStateRead.RESTORED -> read.state
            else -> UnpairState()
        }
        val transition = UnpairStateModel.onEffectApplied(existing, ticket)
        state = transition.state
        persist(transition.state, transition)
    }

    /**
     * 统一生产驱动（复审 193650 P1-A）：在锁内处理当前**最新落盘**状态的待执行副作用。
     *
     * 解决"旧事务结案挂了 FORGET_DEVICE 待办、但 begin/recheck/pollWindow 都不消费它，
     * 导致所有新 begin 因 hasPendingEffect 被永久拒绝"的生产死锁。
     *
     * - 每次都从 store 读回最新状态，不依赖调用方的旧快照；
     * - [contextProvider] 在**执行时现取**目标/意愿/暂停，杜绝用过时上下文放行；
     * - 只有 UnpairPendingEffects.execute 明确 DONE 才 confirmEffect 清待办；
     *   GUARD_BLOCKED / PORT_FAILED / 新意愿跳过一律保留责任，不误清、不误连、不误删；
     * - 端口零调用于无待办/未可靠落盘的路径。
     *
     * @return 已完成一次副作用推进的步骤；[executed] 表示本次是否真的执行了端口动作。
     */
    data class DrainResult(
        val step: UnpairStepResult,
        val executed: Boolean,
        val status: UnpairEffectStatus,
        /** 清待办的持久化失败：必须阻断后续事务，绝不能报告已推进。 */
        val blockedByPersistence: Boolean = false,
        /** 用户暂停或 effectHeldByUser：本次刻意不发读、不执行、不排期。 */
        val heldByUser: Boolean = false,
        /** 旧待办经守卫确认被新意愿取代且已可靠移除。 */
        val resolvedByGuard: Boolean = false,
    )

    fun drainPendings(
        contextProvider: () -> UnpairTargetContext,
        requestFactory: BondReadRequestFactory,
        nowMillis: Long,
    ): DrainResult = store.serialized {
        val current = when (val r = store.read()) {
            is UnpairStateRead.RESTORED -> r.state
            // ABSENT 是首次没有旧事务，不是读取故障。
            is UnpairStateRead.ABSENT -> return@serialized DrainResult(
                UnpairStepResult(UnpairState(), "no transaction, no pending effect", false,
                    UnpairStepPersistence.NOT_REQUIRED, emptyList()),
                false, UnpairEffectStatus.NOTHING_TO_DO,
            )
            // 只有实际读不出来时才阻断。
            is UnpairStateRead.NEEDS_CONFIRMATION -> return@serialized DrainResult(
                UnpairStepResult(UnpairState(), "cannot read durable state: ${r.diagnostic}", true,
                    UnpairStepPersistence.NEEDS_CONFIRMATION, emptyList()),
                false, UnpairEffectStatus.NOT_DURABLE, blockedByPersistence = true,
            )
        }
        // A failed write may have left a false durable marker visible in the shared backend.
        if (UnpairReconcileAlarms.isMarked(store.storageIdentity)) {
            return@serialized DrainResult(
                UnpairStepResult(current, "storage state is not confirmed", true,
                    UnpairStepPersistence.NEEDS_CONFIRMATION, emptyList()),
                false, UnpairEffectStatus.NOT_DURABLE, blockedByPersistence = true,
            )
        }
        if (!current.hasPendingEffect) {
            return@serialized DrainResult(
                UnpairStepResult(current, "no pending effect", false,
                    UnpairStepPersistence.NOT_REQUIRED, emptyList()),
                false, UnpairEffectStatus.NOTHING_TO_DO,
            )
        }
        // 暂停只扣住补连：不读、不执行、不排期；确认已解绑后的清旧记忆仍须按目标/意愿守卫。
        val ctx = contextProvider()
        if (current.deferred.effect == PendingEffect.RESTORE_DEBT &&
            (current.effectHeldByUser || ctx.autoConnectPaused)
        ) {
            return@serialized DrainResult(
                UnpairStepResult(current, "effect held by user / paused; no read scheduled", false,
                    UnpairStepPersistence.NOT_REQUIRED, emptyList()),
                false, UnpairEffectStatus.NOTHING_TO_DO, heldByUser = true,
            )
        }
        // 构造一个带 CHECK_EFFECT_GUARD 的 step，交给统一执行器；context 在执行时现取。
        val step = UnpairStepResult(
            state = current, rawReason = "draining pending effect", rawRefused = false,
            persistence = if (current.durableOnDisk) UnpairStepPersistence.SAVED
                else UnpairStepPersistence.NOT_DURABLE,
            executableActions = listOf(UnpairAction.CHECK_EFFECT_GUARD),
        )
        val exec = UnpairPendingEffects.execute(step, port, ctx, store, nowMillis, requestFactory, contextProvider)
        // A non-current device never owned the app's remembered-device slot. If the
        // port skipped it and the latest context still remembers another target, the
        // obsolete cleanup may be retired without claiming that the port succeeded.
        val latest = runCatching { contextProvider() }.getOrNull()
        val supersededBeforePort = exec.status == UnpairEffectStatus.GUARD_BLOCKED &&
            exec.guardOutcome == GuardOutcome.TARGET_SUPERSEDED && latest == ctx
        // 002335: a PORT_SKIPPED "target changed" is only a safe reason to retire the old
        // FORGET_DEVICE obligation if the NEW remembered target is durably saved. If the new
        // address is merely in memory (save commit=false, disk may still hold the old device),
        // retiring here would resurrect the old device after a process rebuild. Require the
        // durable receipt before treating "target changed" as proof of supersession.
        val safelySkippedForget = exec.status == UnpairEffectStatus.PORT_SKIPPED &&
            current.deferred.effect == PendingEffect.FORGET_DEVICE &&
            latest?.rememberedAddress != null &&
            latest.rememberedAddressDurable &&
            !latest.rememberedAddress.equals(current.deferred.address, ignoreCase = true)
        if (supersededBeforePort || safelySkippedForget) {
            // Only the model may retire an old obligation; a changed context keeps it pending.
            val transition = UnpairStateModel.onEffectGuardChecked(
                current, current.deferred.ticket(), GuardOutcome.TARGET_SUPERSEDED, nowMillis,
            )
            val saved = persist(transition.state, transition)
            if (saved.persistence != UnpairStepPersistence.SAVED) {
                UnpairReconcileAlarms.mark(store.storageIdentity)
                return@serialized DrainResult(saved, false, exec.status, blockedByPersistence = true)
            }
            state = transition.state.copy(durableOnDisk = true)
            return@serialized DrainResult(saved, false, exec.status, resolvedByGuard = true)
        }
        if (exec.status == UnpairEffectStatus.DONE) {
            // 同一锁内确认清待办，避免与并发 begin 竞争。
            val transition = UnpairStateModel.onEffectApplied(current, current.deferred.ticket())
            state = transition.state
            val saved = persist(transition.state, transition)
            if (saved.persistence != UnpairStepPersistence.SAVED &&
                saved.persistence != UnpairStepPersistence.NOT_REQUIRED
            ) {
                // 清待办写失败：端口动作可能已执行，但责任没能可靠清除。
                // 必须报告持久化阻断，调用方不得继续推进新事务（如新设备解绑）。
                UnpairReconcileAlarms.mark(store.storageIdentity)
                return@serialized DrainResult(saved, true, exec.status, blockedByPersistence = true)
            }
        } else {
            state = current
        }
        DrainResult(step, exec.status == UnpairEffectStatus.DONE, exec.status)
    }

    /** 把守卫核对结论回喂模型（GUARD_BLOCKED / PORT_SKIPPED 等），让事务按模型语义推进或作废待办。 */
    fun recordGuard(ticket: EffectTicket, outcome: GuardOutcome, nowMillis: Long): UnpairStepResult =
        store.serialized {
            val existing = when (val read = store.read()) {
                is UnpairStateRead.RESTORED -> read.state
                else -> UnpairState()
            }
            val transition = UnpairStateModel.onEffectGuardChecked(existing, ticket, outcome, nowMillis)
            state = transition.state
            persist(transition.state, transition)
        }
}

/** 一次编排步骤的持久化结果（Codex 本轮第 2 处）。 */
enum class UnpairStepPersistence {
    /** 本次转移确实写盘成功，依赖持久化的副作用才允许执行。 */
    SAVED,

    /** 本次转移不需要落盘（例如模型拒绝、无状态变化）。 */
    NOT_REQUIRED,

    /** 写盘返回 false 或抛异常：不得误报已保存，不得执行依赖持久化的副作用。 */
    NOT_DURABLE,

    /** 状态读不出来（未知版本/损坏/读异常）：必须停下等确认，磁盘依据保留。 */
    NEEDS_CONFIRMATION,
}

/**
 * [UnpairTransactionCoordinator.restore] / [feed] 的结构化结果。
 *
 * **接口收紧（Codex 本轮第 3 处）**：本类**不再**公开原始 [UnpairTransition] 或原始
 * 动作列表 —— 上一版调用方仍能经 `transition.actions` / `actions` 拿到未经持久化筛选的
 * 动作，写失败时注释挡不住误用。现在唯一的动作出口是 [executableActions]，
 * 写失败 / 读不出来时恒为空；需要执行副作用一律走
 * [UnpairPendingEffects.execute]，不要自己读动作。
 *
 * 其余只读观察点只暴露状态与诊断，不含任何可执行动作。
 */
class UnpairStepResult internal constructor(
    val state: UnpairState,
    private val rawReason: String,
    private val rawRefused: Boolean,
    val persistence: UnpairStepPersistence,
    /** 唯一动作出口：依赖持久化成功的动作；写失败/读不出来时恒为空。 */
    val executableActions: List<UnpairAction>,
    val diagnostic: String? = null,
) {
    val isDurable: Boolean get() = persistence == UnpairStepPersistence.SAVED ||
        persistence == UnpairStepPersistence.NOT_REQUIRED

    // 只读观察点：状态与诊断，绝不含动作列表。
    val phase: UnpairPhase get() = state.phase
    val acceptance: RemovalAcceptance get() = state.acceptance
    val deferred: DeferredEffect get() = state.deferred
    val operationId: Long get() = state.operationId
    val openedAtMillis: Long get() = state.openedAtMillis
    val requestMayHaveBeenSent: Boolean get() = state.requestMayHaveBeenSent
    val refused: Boolean get() = rawRefused
    val reason: String get() = rawReason
}

/**
 * 在发起读取**之前**固定这次读数的身份（Codex 本轮第 1 处）。
 *
 * 守卫要求「读数必须就是它要的那一次」，因此 [BondReadRequest] 必须先造好、再拿去读，
 * 不能等结果回来再补身份 —— 那是 v5 P1-B 已经堵掉的口子。
 * 生产实现必须分配单调递增的 `requestId` 与非空的 `instanceId`。
 */
fun interface BondReadRequestFactory {
    fun create(ticket: EffectTicket, nowMillis: Long): BondReadRequest

    companion object {
        /**
         * **测试专用**：不分配序号与实例标识，两侧都取默认值即可对上。
         *
         * **接线约束（已收紧、尚未从接口强制）**：[UnpairPendingEffects.execute] 已取消默认工厂、
         * 改为必填参数，调用方必须显式选择；但类型上仍能显式传入本测试值。生产接线**必须**传
         * [production]，否则读数身份不可区分、旧读数迟到会把新动作放行（v5 P1-B 已堵的口子又开）。
         * 真正的强制（例如把 [UNIDENTIFIED] 的可见性收为 `internal`/测试专用）留待接线时再做，
         * 目前靠约定与代码评审把关——"生产禁用"目前更准确的说法是"取消了默认值，尚未从接口强制禁止"。
         */
        val UNIDENTIFIED: BondReadRequestFactory = BondReadRequestFactory { ticket, nowMillis ->
            BondReadRequest(
                address = ticket.address,
                operationId = ticket.operationId,
                wishVersion = ticket.wishVersion,
                requestedAtMillis = nowMillis,
            )
        }

        /**
         * 生产接线必须使用的工厂：每次读取分配单调递增的 [BondReadRequest.requestId]
         * （同一实例内不重复），并带上稳定的 [BondReadRequest.instanceId]。
         * 守卫据此把"这一轮读"和"上一轮读"分开，旧实例迟到的读数一律拒成 INCONCLUSIVE。
         */
        fun production(instanceId: String): BondReadRequestFactory =
            object : BondReadRequestFactory {
                private val readInstanceId = "$instanceId/${java.util.UUID.randomUUID()}"
                private val counter = java.util.concurrent.atomic.AtomicLong(0)
                override fun create(ticket: EffectTicket, nowMillis: Long): BondReadRequest =
                    BondReadRequest(
                        address = ticket.address,
                        operationId = ticket.operationId,
                        wishVersion = ticket.wishVersion,
                        requestedAtMillis = nowMillis,
                        requestId = counter.incrementAndGet(),
                        instanceId = readInstanceId,
                    )
            }
    }
}

/**
 * 副作用执行的七种结局（Codex 本轮第 1 处）。
 *
 * **唯独 [DONE] 算成功**。守卫没通过、端口报告跳过、端口失败或抛异常，一律不算成功，
 * 调用方不得据此清掉待办、不得显示"已完成"。绝不用布尔合并。
 */
enum class UnpairEffectStatus {
    /** 没有需要执行的副作用。 */
    NOTHING_TO_DO,

    /** 状态未可靠落盘或读不回来：动作列表为空，端口零调用。 */
    NOT_DURABLE,

    /** 待执行副作用不属于当前可靠事务（迟到旧票据/已被更新的事务取代）：端口零调用。 */
    IDENTITY_MISMATCH,

    /** 守卫核对未通过（目标被取代/用户暂停/读数不确定/证据相反）：端口零调用。 */
    GUARD_BLOCKED,

    /** 守卫通过，但端口报告目标或意愿已变而跳过：**不算**成功。 */
    PORT_SKIPPED,

    /** 守卫通过，端口调用失败或抛异常：**不算**成功，待办保留、责任不丢。 */
    PORT_FAILED,

    /** 守卫通过且端口确认完成。 */
    DONE,
}

/**
 * [UnpairPendingEffects.execute] 的结构化结果。
 *
 * 上一条 `execute()` 返回 `List<UnpairAction>`，调用方看到列表非空就容易当成"做完了"；
 * 而它其实只是"检查过守卫"。现在返回值本身就区分「没做/被挡住/失败/真做完」。
 */
data class UnpairEffectExecution(
    val status: UnpairEffectStatus,
    val effect: PendingEffect = PendingEffect.NONE,
    val guard: EffectGuard? = null,
    /** 守卫核对结论（[UnpairEffectStatus.GUARD_BLOCKED] 时非空）。 */
    val guardOutcome: GuardOutcome? = null,
    val diagnostic: String? = null,
) {
    /** 只有真正完成才算成功；跳过/失败/被挡一律不是。 */
    val succeeded: Boolean get() = status == UnpairEffectStatus.DONE

    /** 端口是否真的被调用过（跳过与失败也算调用过，便于断言"没在守卫前动手"）。 */
    val portCalled: Boolean
        get() = status == UnpairEffectStatus.DONE ||
            status == UnpairEffectStatus.PORT_SKIPPED ||
            status == UnpairEffectStatus.PORT_FAILED
}

/**
 * 生产编排入口：**唯一**允许把"待执行副作用"变成端口调用的地方。
 *
 * 上一版把 [UnpairAction.CHECK_EFFECT_GUARD] 当成"守卫已通过"直接调端口 —— 那是把
 * 「需要检查」读成「检查完了」。现在整条链路是：
 *
 * 1. 持久化结果必须是 [UnpairStepPersistence.SAVED]，否则端口零调用；
 * 2. 在 [UnpairStateStore.serialized] 内**重读可靠事务**，票据必须属于它
 *    （迟到的旧动作不许借新状态的名义执行）；
 * 3. 先造 [BondReadRequest] 再读一次配对状态，读数必须能证明"就是这一次读取"；
 * 4. 用 [UnpairGuardEvaluator] 比对**当前目标、当前意愿、配对证据**，
 *    只有 [GuardOutcome.SATISFIED] 才动端口；
 * 5. 端口返回跳过/失败/抛异常一律 [UnpairEffectStatus.PORT_SKIPPED] /
 *    [UnpairEffectStatus.PORT_FAILED]，**绝不当成功**。
 *
 * 完成回执仍须由调用方带票据回喂 `UnpairStateModel.onEffectApplied`，
 * 本入口只负责"要不要执行、执行结果是什么"，不替调用方清待办。
 */
object UnpairPendingEffects {
    /**
     * @param requestFactory 读数身份工厂。**生产接线必须传 [BondReadRequestFactory.production]**；
     *   这里不设默认值，强制调用方显式选择，避免误用测试用的 [BondReadRequestFactory.UNIDENTIFIED]
     *   （Codex 本轮第 3 处裁定）。
     */
    fun execute(
        step: UnpairStepResult,
        port: UnpairEffectPort,
        context: UnpairTargetContext,
        store: UnpairStateStore,
        nowMillis: Long,
        requestFactory: BondReadRequestFactory,
        contextProvider: (() -> UnpairTargetContext)? = null,
    ): UnpairEffectExecution = store.serialized {
        val deferred = step.deferred

        // ① 持久化不成立：不许碰端口。
        //    放行 SAVED 与 NOT_REQUIRED（本次无需改动，磁盘上的依据仍完好）两种；
        //    NOT_DURABLE（写失败）与 NEEDS_CONFIRMATION（读不出来）一律拒绝。
        if (!step.isDurable) {
            return@serialized UnpairEffectExecution(
                UnpairEffectStatus.NOT_DURABLE,
                deferred.effect,
                deferred.guard,
                diagnostic = "state was not durably saved: ${step.persistence.name}",
            )
        }
        if (!step.executableActions.contains(UnpairAction.CHECK_EFFECT_GUARD) || deferred.isEmpty) {
            return@serialized UnpairEffectExecution(UnpairEffectStatus.NOTHING_TO_DO, deferred.effect)
        }

        // ② 锁内重读可靠事务：票据必须属于它，且这条事务**确实已可靠落盘**。
        // 只比对"内存读得回相同票据"不够：Android 的 commit() 在文件写入失败时仍会更新内存
        // Map、却返回 false，一次"写失败"的事务可能"内存读得回、磁盘上没有"。若只凭重读匹配
        // 票据就放行副作用，会把从未落盘的事务当成已保存。（Codex 本轮第 1 处裁定）
        val durable = try {
            store.read().stateOrNull
        } catch (ignored: Exception) {
            null
        }
        if (durable == null || !durable.durableOnDisk) {
            return@serialized UnpairEffectExecution(
                UnpairEffectStatus.NOT_DURABLE,
                deferred.effect,
                deferred.guard,
                diagnostic = if (durable == null) {
                    "durable transaction state is not readable; no effect may run"
                } else {
                    "transaction was never durably committed; no effect may run"
                },
            )
        }
        val ticket = deferred.ticket()
        if (!ticket.belongsToDurable(durable)) {
            return@serialized UnpairEffectExecution(
                UnpairEffectStatus.IDENTITY_MISMATCH,
                deferred.effect,
                deferred.guard,
                diagnostic = "pending effect does not belong to the durable transaction",
            )
        }

        // ③ 先固定读数身份，再读。
        val expected = requestFactory.create(ticket, nowMillis)
        val reading = try {
            port.readBond(expected).toReading()
        } catch (ignored: Exception) {
            null
        }

        // The read can block while the user changes target or pauses; refresh after it.
        val effectiveContext = try {
            contextProvider?.invoke() ?: context
        } catch (ignored: Exception) {
            return@serialized UnpairEffectExecution(
                UnpairEffectStatus.GUARD_BLOCKED, deferred.effect, deferred.guard,
                GuardOutcome.INCONCLUSIVE, "current connection intent unavailable",
            )
        }

        // ④ 真正的守卫核对。CHECK_EFFECT_GUARD 只是"需要检查"。
        val evaluated = UnpairGuardEvaluator.evaluate(
            guard = deferred.guard,
            ticket = ticket,
            reading = reading,
            context = effectiveContext,
            expected = expected,
        )
        // 225353 + 233521: suppressing a FORGET_DEVICE obligation requires proof that the old
        // device can no longer reappear. Two ambiguous "supersede" signals are NOT proof:
        //  (a) rememberedAddress == null — may be a leaked clear (commit=false evicted memory) whose
        //      disk result is unconfirmed, not "user never owned this device";
        //  (b) rememberedAddress is a DIFFERENT non-null device but rememberedAddressDurable == false
        //      — apply-style save shows B only in memory, so the disk may still hold A; retiring A's
        //      cleanup here would resurrect A after a process rebuild.
        // In both cases downgrade to INCONCLUSIVE: responsibility is kept, no port call, and the
        // caller gets a terminal REFUSED with an actionable exit. A real, durably-saved different
        // target still supersedes normally. This never asserts a specific disk state — it only
        // refuses to treat ambiguous memory as proof of completion.
        val suppressWithoutProof =
            evaluated == GuardOutcome.TARGET_SUPERSEDED &&
                deferred.effect == PendingEffect.FORGET_DEVICE &&
                (
                    effectiveContext.rememberedAddress == null ||
                        (
                            !effectiveContext.rememberedAddressDurable &&
                                effectiveContext.rememberedAddress != null &&
                                !effectiveContext.rememberedAddress.equals(deferred.address, ignoreCase = true)
                            )
                    )
        val outcome = if (suppressWithoutProof) GuardOutcome.INCONCLUSIVE else evaluated
        if (outcome != GuardOutcome.SATISFIED) {
            return@serialized UnpairEffectExecution(
                UnpairEffectStatus.GUARD_BLOCKED,
                deferred.effect,
                deferred.guard,
                outcome,
                diagnostic = "effect guard not satisfied: ${outcome.name}",
            )
        }

        // ⑤ 守卫通过才动端口；端口结果决定算不算成功。
        when (deferred.effect) {
            PendingEffect.FORGET_DEVICE -> {
                val result = try {
                    port.forgetDevice(ticket.address, ticket.operationId, ticket.wishVersion)
                } catch (ignored: Exception) {
                    null
                }
                when (result) {
                    ForgetOutcome.FORGOTTEN, ForgetOutcome.ABSENT ->
                        UnpairEffectExecution(UnpairEffectStatus.DONE, deferred.effect, deferred.guard, outcome)

                    ForgetOutcome.SKIPPED_TARGET_CHANGED, ForgetOutcome.SKIPPED_WISH_CHANGED ->
                        UnpairEffectExecution(
                            UnpairEffectStatus.PORT_SKIPPED, deferred.effect, deferred.guard, outcome,
                            diagnostic = "forget skipped: ${result.name}",
                        )

                    ForgetOutcome.FAILED, null ->
                        UnpairEffectExecution(
                            UnpairEffectStatus.PORT_FAILED, deferred.effect, deferred.guard, outcome,
                            diagnostic = "forget failed: ${result?.name ?: "port threw"}",
                        )
                }
            }

            PendingEffect.RESTORE_DEBT -> {
                val result = try {
                    port.restoreConnection(ticket.address, ticket.operationId, ticket.wishVersion)
                } catch (ignored: Exception) {
                    null
                }
                when (result) {
                    RestoreOutcome.TAKEN_OVER, RestoreOutcome.ALREADY_CONNECTED ->
                        UnpairEffectExecution(UnpairEffectStatus.DONE, deferred.effect, deferred.guard, outcome)

                    RestoreOutcome.SKIPPED_NEWER_WISH ->
                        UnpairEffectExecution(
                            UnpairEffectStatus.PORT_SKIPPED, deferred.effect, deferred.guard, outcome,
                            diagnostic = "reconnect skipped: ${result.name}",
                        )

                    RestoreOutcome.FAILED, null ->
                        UnpairEffectExecution(
                            UnpairEffectStatus.PORT_FAILED, deferred.effect, deferred.guard, outcome,
                            diagnostic = "reconnect failed: ${result?.name ?: "port threw"}",
                        )
                }
            }

            PendingEffect.NONE ->
                UnpairEffectExecution(UnpairEffectStatus.NOTHING_TO_DO, deferred.effect)
        }
    }
}

/** 票据是不是属于这份**可靠事务**：操作、地址、副作用三项都要对上。 */
private fun EffectTicket.belongsToDurable(state: UnpairState): Boolean =
    !state.deferred.isEmpty &&
        state.deferred.ticket() == this &&
        state.operationId == operationId &&
        (state.address ?: "").equals(address, ignoreCase = true)
