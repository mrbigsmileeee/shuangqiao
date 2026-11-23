package com.shuangqiao.ancsdetector.device

/**
 * 解绑编排的**共享驱动**（复审 201645）：生产 MainViewModel 与 JVM 测试共用同一条路径。
 *
 * 解决的核心问题：过去生产代码先 drain 旧待办、再 begin，导致
 * - NEEDS_USER 旧事务无生产入口重核，永久停留；
 * - begin 本次刚产生的 FORGET_DEVICE 待办，因 drain 已跑完而本次不兑现，新设备被卡。
 *
 * 本驱动在一个入口里按**明确状态机**推进：
 *   PHASE_1 清旧待办 → PHASE_2 重核 active 旧事务 → PHASE_3 提交一次新请求 →
 *   PHASE_4 兑现本次产生的待办 → 退出。
 *
 * 复审 211156 硬约束：
 * - 一次 run **最多调用一次** coordinator.begin（进而最多一次系统解绑提交），用 [submitted] 硬保证；
 * - 一旦产生明确终态结果，绝不改写为 PROCEEDED（代码用 no-op 阶段 + 一次退出保证）；
 * - 用 while + 显式 phase 流转，**不再用 return@repeat**——每个分支都明确 break 或推进 phase。
 *
 * 所有 context 都在**执行时现取**（contextProvider），绝不用操作开始时的旧快照。
 * 纯 Kotlin：只依赖 coordinator / port / provider，无 Android 类型，JVM 可端到端测。
 */
class UnpairDriver(
    private val coordinator: UnpairTransactionCoordinator,
    private val port: UnpairEffectPort,
    private val store: UnpairStateStore,
    private val contextProvider: () -> UnpairTargetContext,
    private val requestFactory: BondReadRequestFactory,
    private val nowProvider: () -> Long,
) {
    data class Result(
        val outcome: UnpairRunOutcome,
        val drainCount: Int,
        val recheckCount: Int,
        val submitCount: Int,
        val blocked: Boolean,
    )

    private enum class Phase { DRAIN_OLD, RECHECK, SUBMIT, DRAIN_NEW, DONE }

    fun run(address: String, operationId: Long, wishVersion: Long): Result {
        var drainCount = 0
        var recheckCount = 0
        var submitCount = 0
        var blocked = false
        var terminal: UnpairRunOutcome? = null
        var phase = Phase.DRAIN_OLD
        var steps = 0
        val maxSteps = 16

        while (phase != Phase.DONE && steps++ < maxSteps) {
            if (UnpairReconcileAlarms.isMarked(store.storageIdentity)) {
                terminal = if (submitCount > 0) {
                    UnpairRunOutcome.NOT_DURABLE(coordinator.state.phase, "transaction state is not confirmed")
                } else {
                    UnpairRunOutcome.UNREADABLE_STATE("previous transaction state is not confirmed")
                }
                blocked = true
                break
            }
            when (phase) {
                Phase.DRAIN_OLD -> {
                    val d = coordinator.drainPendings(contextProvider, requestFactory, nowProvider())
                    drainCount++
                    when {
                        d.blockedByPersistence -> {
                            terminal = UnpairRunOutcome.UNREADABLE_STATE("pending-effect cleanup was not durable")
                            blocked = true
                            phase = Phase.DONE
                        }
                        d.executed || d.resolvedByGuard -> phase = Phase.DRAIN_OLD
                        d.status == UnpairEffectStatus.NOTHING_TO_DO && !d.heldByUser -> phase = Phase.RECHECK
                        else -> {
                            terminal = UnpairRunOutcome.REFUSED("previous effect awaits confirmation")
                            blocked = true
                            phase = Phase.DONE
                        }
                    }
                }
                Phase.RECHECK -> {
                    val current = try {
                        when (val read = store.read()) {
                            is UnpairStateRead.RESTORED -> read.state
                            is UnpairStateRead.ABSENT -> null
                            is UnpairStateRead.NEEDS_CONFIRMATION -> {
                                terminal = UnpairRunOutcome.UNREADABLE_STATE(read.diagnostic)
                                blocked = true
                                phase = Phase.DONE
                                null
                            }
                        }
                    } catch (ignored: Exception) {
                        terminal = UnpairRunOutcome.UNREADABLE_STATE("previous transaction is unreadable")
                        blocked = true
                        phase = Phase.DONE
                        null
                    }
                    if (phase == Phase.DONE) continue
                    if (current?.hasPendingEffect == true) {
                        phase = Phase.DRAIN_OLD
                    } else if (current?.isActive == true) {
                        if (current.phase == UnpairPhase.WINDOW_OPEN || recheckCount > 0) {
                            terminal = UnpairRunOutcome.REFUSED("previous transaction remains unresolved")
                            blocked = true
                            phase = Phase.DONE
                            continue
                        }
                        val ctx = contextProvider()
                        val checked = coordinator.recheckStale(
                            nowProvider(), ctx.wishVersion, ctx.activeAddress, requestFactory,
                        ) { req -> port.readBond(req) }
                        recheckCount++
                        when {
                            checked.persistence == UnpairStepPersistence.NOT_DURABLE ||
                                checked.persistence == UnpairStepPersistence.NEEDS_CONFIRMATION -> {
                                terminal = UnpairRunOutcome.UNREADABLE_STATE("previous transaction could not be safely resolved")
                                blocked = true
                                phase = Phase.DONE
                            }
                            checked.refused || checked.state.isActive -> {
                                terminal = UnpairRunOutcome.REFUSED("previous transaction remains unresolved")
                                blocked = true
                                phase = Phase.DONE
                            }
                            else -> phase = Phase.DRAIN_OLD
                        }
                    } else if (current?.debtClaimPending == true || current?.debt == true) {
                        terminal = UnpairRunOutcome.REFUSED("previous connection responsibility is unresolved")
                        blocked = true
                        phase = Phase.DONE
                    } else {
                        phase = Phase.SUBMIT
                    }
                }
                Phase.SUBMIT -> {
                    // Do not transfer a user confirmation to a newer connection wish.
                    if (contextProvider().wishVersion != wishVersion) {
                        terminal = UnpairRunOutcome.REFUSED("connection intent changed during the request")
                        blocked = true
                        phase = Phase.DONE
                        continue
                    }
                    val now = nowProvider()
                    terminal = coordinator.begin(address, operationId, wishVersion, now)
                    submitCount++
                    if (terminal is UnpairRunOutcome.NOT_SAVED || terminal is UnpairRunOutcome.NOT_DURABLE ||
                        terminal is UnpairRunOutcome.UNREADABLE_STATE || terminal is UnpairRunOutcome.REFUSED
                    ) {
                        blocked = true
                        phase = Phase.DONE
                        continue
                    }
                    val ctx = contextProvider()
                    val closed = coordinator.pollWindow(requestFactory, nowProvider(), ctx.wishVersion, ctx.activeAddress)
                    if (closed.persistence == UnpairStepPersistence.NOT_DURABLE ||
                        closed.persistence == UnpairStepPersistence.NEEDS_CONFIRMATION
                    ) {
                        terminal = UnpairRunOutcome.NOT_DURABLE(closed.phase, "post-submission state was not durable")
                        blocked = true
                        phase = Phase.DONE
                    } else {
                        phase = Phase.DRAIN_NEW
                    }
                }
                Phase.DRAIN_NEW -> {
                    val d = coordinator.drainPendings(contextProvider, requestFactory, nowProvider())
                    drainCount++
                    if (d.blockedByPersistence) {
                        terminal = UnpairRunOutcome.NOT_DURABLE(coordinator.state.phase, "pending-effect completion was not durable")
                        blocked = true
                    }
                    // A submitted request's result is never upgraded after an inconclusive read.
                    phase = Phase.DONE
                }
                Phase.DONE -> Unit
            }
        }
        if (phase != Phase.DONE && terminal == null) {
            terminal = UnpairRunOutcome.REFUSED("previous transaction did not settle within the work limit")
            blocked = true
        }
        return Result(
            outcome = terminal ?: UnpairRunOutcome.REFUSED("driver did not reach a conclusion"),
            drainCount = drainCount, recheckCount = recheckCount,
            submitCount = submitCount, blocked = blocked,
        )
    }
}