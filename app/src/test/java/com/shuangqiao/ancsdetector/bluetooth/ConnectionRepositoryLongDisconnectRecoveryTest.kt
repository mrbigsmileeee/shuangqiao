package com.shuangqiao.ancsdetector.bluetooth

import kotlin.math.max
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B 的隔离对照（Codex 2026-11-12 裁决）：
 *
 * 长断连后进入 ReconnectPaused，测量「设备在不同时间点回到附近」时的恢复延迟与尝试频率，
 * 对照两种策略：
 *  - 当前策略：connectWhenAvailable(autoConnect=true) 系统后台等待 + 5 分钟看门狗直连回退；
 *  - 候选策略（B）：systemWaitSupported=false → 每 pausedProbeDelayMillis(30s) 一次直连、单 GATT。
 *
 * 全部为 JVM 模拟：假传输 + 可控时钟，绝不触碰真实蓝牙 / 真机 / 扫描权限。
 * 另覆盖用户主动断开、蓝牙关闭、权限不足、配对失效、切换设备、迟到回调，
 * 确保恢复策略不会把用户暂停或系统配对问题误当普通重试。
 *
 * 不变量：autoConnect 等待与直连不得同时持有两条 GATT（FakeTransport 在违反时抛错）。
 */
class ConnectionRepositoryLongDisconnectRecoveryTest {

    private val address = "AA:BB:CC:DD:EE:FF"

    private class ClockState(var now: Long = 0L)

    private class VirtualScheduler(private val clock: ClockState) : RetryScheduler {
        private data class Task(
            val dueAt: Long,
            val action: () -> Unit,
            var cancelled: Boolean = false,
            var ran: Boolean = false,
        )

        private val tasks = mutableListOf<Task>()

        override fun schedule(delayMillis: Long, action: () -> Unit): RetryHandle {
            val t = Task(clock.now + delayMillis, action)
            tasks += t
            return RetryHandle { t.cancelled = true }
        }

        /** 最早一个仍未取消/未执行的任务到期时间（<= upTo），无则 null。 */
        fun peekNextDue(upTo: Long): Long? =
            tasks.filter { !it.cancelled && !it.ran && it.dueAt <= upTo }
                .minOfOrNull { it.dueAt }

        /** 运行最早一个到期任务（<= upTo），时钟推进到其到期时间。返回是否运行了任务。 */
        fun runNextDue(upTo: Long = clock.now): Boolean {
            val next = tasks.filter { !it.cancelled && !it.ran && it.dueAt <= upTo }
                .minByOrNull { it.dueAt } ?: return false
            clock.now = next.dueAt
            next.ran = true
            next.action()
            return true
        }
    }

    private class FakeTransport(
        private val clock: ClockState,
        private val scheduler: VirtualScheduler,
        var systemWaitSupported: Boolean = false,
        var systemWaitReliable: Boolean = false,
        var deviceAvailableAt: Long = Long.MAX_VALUE,
        var handshakeMs: Long = 2000L,
    ) : AncsTransport {
        private var listener: (AncsTransportEvent) -> Unit = {}
        val calls = mutableListOf<String>()
        var connectCalls = 0
            private set
        var systemWaitCalls = 0
            private set
        var lastConnectedAddress: String? = null
            private set
        var openGatt = false
            private set

        /** 当前 system-wait 是否处于活跃等待（由 connectWhenAvailable 置位）。 */
        var systemWaitActive = false
            private set

        /** system-wait 被激活的时刻；用于确定 OS 交付连接的固定时刻。 */
        var systemWaitArmedAt = Long.MAX_VALUE
            private set

        override fun setEventListener(l: (AncsTransportEvent) -> Unit) { listener = l }

        override fun connect(addr: String): Result<Unit> {
            calls += "connect"
            connectCalls++
            check(!openGatt) { "dual GATT: 直连在已有 GATT 未关闭时打开" }
            openGatt = true
            lastConnectedAddress = addr
            scheduleOutcome()
            return Result.success(Unit)
        }

        override fun connectWhenAvailable(addr: String): Result<Boolean> {
            if (!systemWaitSupported) return Result.success(false)
            calls += "system-wait"
            systemWaitCalls++
            check(!openGatt) { "dual GATT: system-wait 在已有 GATT 未关闭时打开" }
            openGatt = true
            lastConnectedAddress = addr
            systemWaitActive = true
            systemWaitArmedAt = clock.now
            // 可靠模式：OS 会在设备可用时交付连接（由测量循环按 deviceAvailableAt 触发），这里不预排固定任务。
            return Result.success(true)
        }

        override fun close() {
            calls += "close"
            openGatt = false
        }

        fun emit(e: AncsTransportEvent) { listener(e) }

        private fun scheduleOutcome() {
            val available = clock.now >= deviceAvailableAt
            val delay = if (available) handshakeMs else 1L
            scheduler.schedule(delay) {
                if (clock.now >= deviceAvailableAt) {
                    emit(AncsTransportEvent.StateChanged(AncsConnectionState.DiscoveringServices))
                    emit(AncsTransportEvent.StateChanged(AncsConnectionState.Subscribing))
                    emit(AncsTransportEvent.StateChanged(AncsConnectionState.Ready))
                    // 关键修正（Codex 2026-11-12）：到达 Ready 后**保持连接**（openGatt 维持 true），
                    // 模拟真实「已建立并持有 GATT」的状态；仅 close() 会把它置回 false。
                    // 此前这里无条件 openGatt=false，无法代表 Ready 后仍持连接，进而测不出
                    // 「已连接时不应再开第二条 GATT」的单 GATT 不变量。
                } else {
                    emit(AncsTransportEvent.StateChanged(AncsConnectionState.Failed("sim gatt fail")))
                    openGatt = false
                }
            }
        }

        /**
         * 可靠 system-wait 时 OS 交付连接的固定时刻：取「system-wait 激活时刻」与「设备回来时刻」
         * 的较大者，再加握手时间。这样即便设备早于 system-wait 激活就已回到范围内，
         * 交付也发生在 system-wait 真正激活之后（而非被算成过去的时刻而被永远错过）。
         * 不可靠（systemWaitReliable=false）时返回 null——OS 永不交付，只能靠看门狗直连回退。
         */
        fun osDeliveryAt(): Long? {
            if (!systemWaitActive || !systemWaitReliable) return null
            return max(systemWaitArmedAt, deviceAvailableAt) + handshakeMs
        }

        /** 测量循环用：当 system-wait 可靠且交付时刻已到，由 OS 交付连接。 */
        fun deliverSystemWaitIfDue(): Boolean {
            val at = osDeliveryAt() ?: return false
            // 合理性上限：避免极端 offset 把虚拟时钟推得过远
            if (at > deviceAvailableAt + 15 * 60_000L) return false
            clock.now = at
            emit(AncsTransportEvent.StateChanged(AncsConnectionState.DiscoveringServices))
            emit(AncsTransportEvent.StateChanged(AncsConnectionState.Subscribing))
            emit(AncsTransportEvent.StateChanged(AncsConnectionState.Ready))
            openGatt = false
            systemWaitActive = false
            return true
        }
    }

    private data class Fx(
        val repo: ConnectionRepository,
        val transport: FakeTransport,
        val scheduler: VirtualScheduler,
        val clock: ClockState,
    )

    private fun fx(
        systemWaitSupported: Boolean,
        systemWaitReliable: Boolean,
        candidateRecovery: Boolean = false,
        pausedProbeDelayMillis: Long = 30_000L,
        maxConsecutiveFailures: Int = 24,
    ): Fx {
        val clock = ClockState(0L)
        val scheduler = VirtualScheduler(clock)
        val transport = FakeTransport(clock, scheduler, systemWaitSupported, systemWaitReliable)
        val repo = ConnectionRepository(
            transport = transport,
            backoff = ReconnectBackoff(random = { 0.0 }),
            retryScheduler = scheduler,
            nowMillis = { clock.now },
            maxConsecutiveFailures = maxConsecutiveFailures,
            pausedProbeDelayMillis = pausedProbeDelayMillis,
            candidateRecovery = candidateRecovery,
        )
        return Fx(repo, transport, scheduler, clock)
    }

    /** 把仓库推到 ReconnectPaused：设备始终不可用 → 连续失败直到暂停态。 */
    private fun driveToReconnectPaused(f: Fx) {
        f.transport.deviceAvailableAt = Long.MAX_VALUE
        f.repo.prepareConnection(address)
        f.repo.beginConnection()
        var guard = 0
        while (f.repo.state.value !is AncsConnectionState.ReconnectPaused && guard < 5000) {
            guard++
            // 不设上限地推进虚拟时钟，跑完所有到期任务，直到进入暂停态
            if (!f.scheduler.runNextDue(Long.MAX_VALUE)) break
        }
        check(f.repo.state.value is AncsConnectionState.ReconnectPaused) {
            "未能进入 ReconnectPaused，当前状态=${f.repo.state.value}"
        }
    }

    private data class RecoveryResult(
        val reachedReady: Boolean,
        val latencyMillis: Long,
        val directAttempts: Int,
        val systemWaitAttempts: Int,
    )

    /** 设设备于 t0+offset 回到附近，运行到 Ready 或超时，返回恢复结果。 */
    private fun measure(f: Fx, offsetMillis: Long, windowMillis: Long = 12 * 60_000L): RecoveryResult {
        val t0 = f.clock.now
        f.transport.deviceAvailableAt = t0 + offsetMillis
        val windowEnd = t0 + windowMillis
        var guard = 0
        while (f.repo.state.value !is AncsConnectionState.Ready && guard < 5000) {
            guard++
            // 下一个要处理的事件：调度任务，或「可靠 system-wait 时 OS 在固定时刻交付连接」
            val nextTask = f.scheduler.peekNextDue(windowEnd)
            var nextEvent: Long? = nextTask
            val osAt = f.transport.osDeliveryAt()
            if (osAt != null && osAt <= windowEnd) {
                nextEvent = nextEvent?.coerceAtMost(osAt) ?: osAt
            }
            if (nextEvent == null) break
            f.clock.now = nextEvent
            // 运行此刻所有到期任务（同一时刻可能有多个）
            var safety = 0
            while (f.scheduler.runNextDue(nextEvent) && safety < 2000) safety++
            // OS 交付（仅可靠 system-wait，且交付时刻已到）
            val deliverNow = f.transport.osDeliveryAt()
            if (deliverNow != null && f.clock.now >= deliverNow) {
                f.transport.deliverSystemWaitIfDue()
            }
        }
        val reached = f.repo.state.value is AncsConnectionState.Ready
        val latency = if (reached) f.clock.now - (t0 + offsetMillis) else -1L
        return RecoveryResult(reached, latency, f.transport.connectCalls, f.transport.systemWaitCalls)
    }

    private fun runScenario(
        systemWaitSupported: Boolean,
        systemWaitReliable: Boolean,
        offsetMillis: Long,
        candidateRecovery: Boolean = false,
        windowMillis: Long = 12 * 60_000L,
    ): RecoveryResult {
        val f = fx(systemWaitSupported, systemWaitReliable, candidateRecovery)
        driveToReconnectPaused(f)
        return measure(f, offsetMillis, windowMillis)
    }

    @Test
    fun `当前策略-可靠 system-wait 恢复延迟约 30s 级（受 30s 探测节拍约束）`() {
        // 可靠 system-wait：OS 在 system-wait 激活且设备可用时交付，延迟受「30s 探测节拍 + 握手」约束，
        // 与设备回来时刻无关，恒为秒级（≤~35s）。
        for (offset in listOf(0L, 30_000L, 299_000L, 300_000L, 301_000L, 600_000L)) {
            val r = runScenario(systemWaitSupported = true, systemWaitReliable = true, offsetMillis = offset)
            assertTrue("offset=$offset 应恢复", r.reachedReady)
            assertTrue(
                "offset=$offset 延迟应为 30s 级而非 ${r.latencyMillis}ms",
                r.latencyMillis in 1..35_000L,
            )
        }
    }

    @Test
    fun `当前策略-system-wait 不可靠时早回设备恢复延迟达分钟级`() {
        // 模拟真实怀疑根因：autoConnect 后台等待不交付，只有 5 分钟看门狗直连能救。
        // 设备一早回来（offset=0，对应真机"凌晨断、白天靠近"），要苦等到首个 5 分钟看门狗，延迟达分钟级。
        val r = runScenario(systemWaitSupported = true, systemWaitReliable = false, offsetMillis = 0L)
        assertTrue("offset=0 应恢复", r.reachedReady)
        assertTrue(
            "offset=0 延迟应达分钟级（看门狗主导）而非 ${r.latencyMillis}ms",
            r.latencyMillis >= 60_000L,
        )
    }

    @Test
    fun `候选策略-每30s直连把恢复延迟压到30s级`() {
        // systemWaitSupported=false → 走每 30s 一次直连，单 GATT、不依赖 autoConnect 等待。
        for (offset in listOf(0L, 30_000L, 31_000L, 299_000L, 300_000L, 301_000L, 600_000L)) {
            val r = runScenario(systemWaitSupported = false, systemWaitReliable = false, offsetMillis = offset)
            assertTrue("候选 offset=$offset 应恢复", r.reachedReady)
            assertTrue(
                "候选 offset=$offset 延迟应≤32s，实际 ${r.latencyMillis}ms",
                r.latencyMillis <= 32_000L,
            )
        }
    }

    @Test
    fun `对照表-打印当前策略与候选策略在不同回来时刻的恢复延迟`() {
        val offsets = listOf(0L, 30_000L, 31_000L, 120_000L, 299_000L, 300_000L, 301_000L, 600_000L)
        println("[恢复延迟对照] 单位=毫秒（负值/-1 表示窗口内未恢复）")
        println("offset | 当前(reliable) | 当前(unreliable) | 候选(30s直连)")
        for (o in offsets) {
            val curRel = runScenario(true, true, o)
            val curUnr = runScenario(true, false, o)
            val cand = runScenario(false, false, o)
            // 候选与可靠路径应在 12 分钟观测窗内恢复（不变量：单 GATT、无 dual-GATT 异常）
            assertTrue("候选 offset=$o 应恢复", cand.reachedReady)
            assertTrue("当前(reliable) offset=$o 应恢复", curRel.reachedReady)
            assertTrue("候选 offset=$o 延迟应≤35s", cand.latencyMillis in 1..35_000L)
            assertTrue("当前(reliable) offset=$o 延迟应≤35s", curRel.latencyMillis in 1..35_000L)
            println(
                "%7d | %13d | %15d | %14d".format(
                    o,
                    if (curRel.reachedReady) curRel.latencyMillis else -1,
                    if (curUnr.reachedReady) curUnr.latencyMillis else -1,
                    if (cand.reachedReady) cand.latencyMillis else -1,
                ),
            )
        }
    }

    // ---------- B 实验候选（15s 直连，隔离候选，未合入交付） ----------

    @Test
    fun `候选15s-恢复延迟在30秒窗口内（基于握手≈2s假设，不称满足30秒目标）`() {
        // Codex 纠正：原 30s 间隔候选在表里出现 31~32s，已超过用户定的 30 秒验收窗口，
        // 不能称“满足 30 秒目标”。改用 15s 间隔后，最差（设备刚错过一次探测）≈ 等待≤15s + 握手2s ≈ 17s，
        // 落在 30s 窗口内；但这建立在「握手≈2s」的测试假设上，不是 iPhone 真机保证，故只断言 ≤30s。
        for (offset in listOf(0L, 14_000L, 15_000L, 16_000L, 30_000L, 45_000L, 60_000L, 120_000L)) {
            val r = runScenario(
                systemWaitSupported = false,
                systemWaitReliable = false,
                offsetMillis = offset,
                candidateRecovery = true,
            )
            assertTrue("候选15s offset=$offset 应恢复", r.reachedReady)
            assertTrue(
                "候选15s offset=$offset 延迟应≤30s（实测 ${r.latencyMillis}ms；基于握手≈2s 假设，非真机保证）",
                r.latencyMillis in 1..30_000L,
            )
        }
    }

    @Test
    fun `候选15s-恢复延迟对照表（多回来时刻，基于握手≈2s假设）`() {
        // 前段 offset 落在「前 20 次 15s 快探窗口」（≈300s）内：恢复延迟应 ≤30s。
        // 后段 offset 超出快探窗口、已进入几何退避：仅观察延迟（不再保证 ≤30s，这是退避的有意取舍），
        // 但仍应最终恢复。仅证明调度逻辑；功耗/真机连接仍需真机测量。
        val fastOffsets = listOf(0L, 14_000L, 15_000L, 16_000L, 30_000L, 45_000L, 60_000L, 120_000L)
        // 后段超出「前 20 次 15s 快探窗口」（≈300s），已进入几何退避：恢复延迟不再保证 ≤30s，
        // 需要更大的观测窗才能看到恢复（这里用 15 分钟窗）。
        val backoffOffsets = listOf(450_000L, 600_000L)
        println("[候选15s 恢复延迟对照] 单位=毫秒（基于握手≈2s 假设；-1 表示窗口内未恢复）")
        println("offset | 候选15s直连(恢复延迟) | 备注")
        for (o in fastOffsets) {
            val r = runScenario(false, false, o, candidateRecovery = true)
            assertTrue("候选15s offset=$o 应恢复", r.reachedReady)
            assertTrue("候选15s offset=$o 延迟应≤30s（实测 ${r.latencyMillis}ms）", r.latencyMillis in 1..30_000L)
            println("%7d | %14d | 快探窗口内".format(o, r.latencyMillis))
        }
        for (o in backoffOffsets) {
            val r = runScenario(false, false, o, candidateRecovery = true, windowMillis = 15 * 60_000L)
            assertTrue("候选15s offset=$o 退避后仍应恢复（15min 观测窗）", r.reachedReady)
            println("%7d | %14d | 已进入退避：延迟不再保证≤30s（有意取舍）".format(o, r.latencyMillis))
        }
    }

    @Test
    fun `候选15s-探测尝试次数随失败递增`() {
        val f = fx(false, false, candidateRecovery = true)
        f.transport.deviceAvailableAt = Long.MAX_VALUE
        f.repo.prepareConnection(address)
        f.repo.beginConnection()
        var g = 0
        while (f.repo.state.value !is AncsConnectionState.ReconnectPaused && g < 5000) {
            g++
            if (!f.scheduler.runNextDue(Long.MAX_VALUE)) break
        }
        assertTrue(f.repo.state.value is AncsConnectionState.ReconnectPaused)
        // 进入暂停态时已由 scheduleCandidatePausedProbe() 排定第 1 次探测（pausedProbeAttempts=1）。
        // 此后每跑一次探测（设备仍不可用）计数严格 +1；这里只验证单调性，不与循环下标绑死。
        var prevAttempts = f.repo.pausedProbeAttempts
        assertTrue("进入暂停态应已排定至少第 1 次探测", prevAttempts >= 1)
        for (i in 1..5) {
            assertTrue("应仍有探测待执行（第 $i 次）", f.scheduler.runNextDue(Long.MAX_VALUE))
            var inner = 0
            while (f.scheduler.runNextDue(f.clock.now + 1L) && inner < 10) inner++
            assertTrue(
                "候选探测计数应比上次 +1（第 $i 次，上次=$prevAttempts 实际=${f.repo.pausedProbeAttempts}）",
                f.repo.pausedProbeAttempts == prevAttempts + 1,
            )
            prevAttempts = f.repo.pausedProbeAttempts
        }
    }

    @Test
    fun `候选15s-长时间失败退避至封顶低频且不停止`() {
        // Codex：达到次数后 Stop 会与"离开很久后靠近自动恢复"冲突。改为退避封顶 5min 后
        // **维持低频直连**，永不永久停止——实验条件下（假传输成功、设备准时回来）数小时后仍按封顶 5min
        // 间隔排定下一次探测；这不是向用户承诺"≤5min 恢复"，握手/权限/设备可连接性仍可能延长或失败。
        val f = fx(false, false, candidateRecovery = true)
        f.transport.deviceAvailableAt = Long.MAX_VALUE // 设备永远不回来
        f.repo.prepareConnection(address)
        f.repo.beginConnection()
        var g = 0
        while (f.repo.state.value !is AncsConnectionState.ReconnectPaused && g < 5000) {
            g++
            if (!f.scheduler.runNextDue(Long.MAX_VALUE)) break
        }
        assertTrue(f.repo.state.value is AncsConnectionState.ReconnectPaused)
        // 推进约 1 小时虚拟时间：应已退避封顶到 5min 低频，且持续排期（不停止）
        var guard = 0
        while (f.scheduler.runNextDue(f.clock.now + 60 * 60_000L) && guard < 5000) guard++
        assertTrue("候选退避封顶后不应停止探测（仍应有待执行任务）", f.scheduler.peekNextDue(Long.MAX_VALUE) != null)
        val attemptsAtFloor = f.repo.pausedProbeAttempts
        assertTrue("1 小时后探测次数应已显著增长（退避进行中），实际=$attemptsAtFloor", attemptsAtFloor > 25)
        // 再推进数小时：探测次数继续增长、不收敛到停止，且始终停在 ReconnectPaused
        val before = f.repo.pausedProbeAttempts
        var guard2 = 0
        while (f.scheduler.runNextDue(f.clock.now + 3 * 60 * 60_000L) && guard2 < 5000) guard2++
        assertTrue("候选不应永久停止（数小时后仍有探测）", f.scheduler.peekNextDue(Long.MAX_VALUE) != null)
        assertTrue(
            "候选探测次数应随退避持续递增而非停止，before=$before now=${f.repo.pausedProbeAttempts}",
            f.repo.pausedProbeAttempts > before,
        )
        assertSame(AncsConnectionState.ReconnectPaused::class.java, f.repo.state.value::class.java)
    }

    @Test
    fun `候选15s-系统等待受支持但不回调时仍每15秒直连（验证真实分支）`() {
        // Codex：此前对照只测了 systemWaitSupported=false 的回退，不能证明真实传输支持系统等待时
        // 候选仍每 15s 直连。本测试用 systemWaitSupported=true 且始终不回调的假传输，
        // 开启 candidateRecovery 后验证：直连按 15s 节拍发生（非等 5min 看门狗），恢复延迟仍 ≤30s，
        // 且完全是 GATT 直连（systemWaitCalls=0），证明候选绕过了系统等待。
        for (offset in listOf(0L, 14_000L, 15_000L, 16_000L, 30_000L, 60_000L, 120_000L)) {
            val r = runScenario(
                systemWaitSupported = true, // 真实传输支持系统等待
                systemWaitReliable = false, // 但 OS 永不交付连接（iPhone autoConnect 不回调的真机模型）
                offsetMillis = offset,
                candidateRecovery = true,
            )
            assertTrue("候选15s(systemWait支持但不回调) offset=$offset 应恢复", r.reachedReady)
            assertTrue(
                "候选15s offset=$offset 延迟应≤30s（实测 ${r.latencyMillis}ms；基于握手≈2s 假设，非真机保证）",
                r.latencyMillis in 1..30_000L,
            )
            // 关键：直连确实发生（connectCalls>0），且不是只靠系统等待（systemWaitCalls 应为 0）
            assertTrue("候选应直接 GATT 连接而非仅系统等待", r.directAttempts > 0)
            assertEquals("候选路径不应触发系统等待", 0, r.systemWaitAttempts)
        }
    }

    @Test
    fun `候选15s-设备数小时后才回来低频路径仍自动恢复（含系统等待受支持但不回调）`() {
        // Codex：停止探测会与"离开很久后靠近自动恢复"冲突。改为封顶低频后，
        // 即便设备在退避封顶（5min 低频）阶段才回来，实验条件下（假传输成功、设备准时回来）
        // 仍按封顶间隔排定探测并最终自动恢复。注意：这是**实验条件下的模拟上界**，不是向用户承诺 ≤5min 恢复，
        // 握手/权限/设备可连接性在真机仍可能延长或失败。同时覆盖 systemWaitSupported=false 与 true（真机分支）两种传输。
        val offset = 3L * 60 * 60_000L // 3 小时后才回来
        for ((swSupported, label) in listOf(
            false to "系统等待不支持",
            true to "系统等待受支持但不回调",
        )) {
            val r = runScenario(swSupported, false, offset, candidateRecovery = true, windowMillis = offset + 10 * 60_000L)
            assertTrue("候选($label) 3小时后回来仍应自动恢复（低频路径）", r.reachedReady)
            // 低频阶段恢复延迟上限=封顶 5min（实验条件下、假传输成功的模拟上界；非真机保证）
            assertTrue(
                "候选($label) 低频阶段恢复延迟应≤5min（模拟假传输成功条件下的上界，非真机保证；实测 ${r.latencyMillis}ms）",
                r.latencyMillis in 1..(5 * 60_000L),
            )
        }
    }

    @Test
    fun `候选15s-握手超过2秒时延迟相应增大但仍恢复`() {
        // Codex：测试假设握手固定约 2 秒，不是 iPhone 真机保证；需覆盖更长握手。
        val f = fx(false, false, candidateRecovery = true)
        f.transport.handshakeMs = 8_000L
        driveToReconnectPaused(f)
        val r = measure(f, offsetMillis = 0L)
        assertTrue("握手8s 仍应恢复", r.reachedReady)
        // 最差：等待≤15s + 握手8s ≈ 23s，仍受控（已接近 30s 窗口余量，说明 15s 间隔仅留约 13~15s 握手余量）
        assertTrue("握手8s 延迟应受控（实测 ${r.latencyMillis}ms）", r.latencyMillis in 1..30_000L)
    }

    @Test
    fun `已连接时不再开启第二条GATT-单GATT不变量含持连接态`() {
        // Codex：当前假传输在模拟 Ready 后把 openGatt 置为 false，不能代表真实 Ready 后仍持连接；
        // 修正后需补测“已连接时不再开启第二条连接”。
        val f = fx(false, false, candidateRecovery = true)
        f.transport.deviceAvailableAt = 0L
        f.repo.prepareConnection(address)
        f.repo.beginConnection()
        var g = 0
        while (f.repo.state.value !is AncsConnectionState.Ready && g < 2000) {
            g++
            f.scheduler.runNextDue(Long.MAX_VALUE)
        }
        assertTrue(f.repo.state.value is AncsConnectionState.Ready)
        // 修正后的假传输：Ready 仍持有连接，openGatt 保持 true
        assertTrue("Ready 后应仍持有 GATT（openGatt=true）", f.transport.openGatt)
        val connectsAfterReady = f.transport.connectCalls
        // 设备持续在范围内：再跑很长一段时间，仓库不应再发起任何连接（单 GATT，已持连接）
        var guard = 0
        while (f.scheduler.runNextDue(f.clock.now + 120_000L) && guard < 1000) guard++
        assertEquals("已连接时不应再开启第二条 GATT / 不应重复 connect", connectsAfterReady, f.transport.connectCalls)
    }

    // ---------- 候选：探测计数在"重新开始"语义下的清零核对（Codex 11-12 裁决 #2） ----------

    /** 把仓库推到 ReconnectPaused 后再跑若干次探测，使 pausedProbeAttempts 明显 > 1。 */
    private fun driveToPausedAndProbe(f: Fx, probes: Int = 3) {
        f.transport.deviceAvailableAt = Long.MAX_VALUE
        f.repo.prepareConnection(address)
        f.repo.beginConnection()
        var g = 0
        while (f.repo.state.value !is AncsConnectionState.ReconnectPaused && g < 5000) {
            g++
            if (!f.scheduler.runNextDue(Long.MAX_VALUE)) break
        }
        check(f.repo.state.value is AncsConnectionState.ReconnectPaused) { "未能进入 ReconnectPaused" }
        repeat(probes) {
            check(f.scheduler.runNextDue(Long.MAX_VALUE)) { "应仍有探测待执行" }
            var inner = 0
            while (f.scheduler.runNextDue(f.clock.now + 1L) && inner < 10) inner++
        }
    }

    @Test
    fun `候选15s-用户主动重试后探测计数清零`() {
        // "用户主动重试"（retryNow）视为新一轮长断连起点：探测计数清零后重新从 1 计起。
        val f = fx(false, false, candidateRecovery = true)
        driveToPausedAndProbe(f)
        assertTrue("重试前计数应 > 1", f.repo.pausedProbeAttempts > 1)
        f.repo.retryNow()
        assertEquals("用户主动重试后探测计数应清零", 0, f.repo.pausedProbeAttempts)
    }

    @Test
    fun `候选15s-自动重试后探测计数清零`() {
        // 处于 ReconnectPaused 时的自动/触发重试（retryAfterPause → resetFailureCycle）应清零计数。
        val f = fx(false, false, candidateRecovery = true)
        driveToPausedAndProbe(f)
        assertTrue("重试前计数应 > 1", f.repo.pausedProbeAttempts > 1)
        f.repo.retryAfterPause()
        assertEquals("自动重试后探测计数应清零", 0, f.repo.pausedProbeAttempts)
    }

    @Test
    fun `候选15s-切换设备后探测计数清零`() {
        // prepareConnection(新地址) → prepareConnectionState → resetFailureCycle → 计数清零。
        val f = fx(false, false, candidateRecovery = true)
        driveToPausedAndProbe(f)
        assertTrue("切换前计数应 > 1", f.repo.pausedProbeAttempts > 1)
        f.repo.prepareConnection("11:22:33:44:55:66")
        assertEquals("切换设备后探测计数应清零", 0, f.repo.pausedProbeAttempts)
    }

    @Test
    fun `候选15s-蓝牙关开后探测计数清零`() {
        // BT Off 仅停调度、保留计数；BT On（wasUnavailable → resetFailureCycle）才清零。
        val f = fx(false, false, candidateRecovery = true)
        driveToPausedAndProbe(f)
        assertTrue("关蓝牙前计数应 > 1", f.repo.pausedProbeAttempts > 1)
        f.repo.onBluetoothPowerStateChanged(BluetoothPowerState.Off)
        assertTrue("蓝牙关闭期间应保留计数（未丢失）", f.repo.pausedProbeAttempts > 1)
        f.repo.onBluetoothPowerStateChanged(BluetoothPowerState.On)
        assertEquals("蓝牙重新开启后探测计数应清零", 0, f.repo.pausedProbeAttempts)
    }

    @Test
    fun `候选15s-成功连接后探测计数清零`() {
        // 设备回来 → 下一次直连到达 Ready → onTransportStateChanged.Ready 清零计数。
        val f = fx(false, false, candidateRecovery = true)
        driveToPausedAndProbe(f)
        assertTrue("连接前计数应 > 1", f.repo.pausedProbeAttempts > 1)
        f.transport.deviceAvailableAt = f.clock.now
        var guard = 0
        while (f.repo.state.value !is AncsConnectionState.Ready && guard < 5000) {
            guard++
            if (!f.scheduler.runNextDue(Long.MAX_VALUE)) break
        }
        assertTrue(f.repo.state.value is AncsConnectionState.Ready)
        assertEquals("成功连接后探测计数应清零", 0, f.repo.pausedProbeAttempts)
    }

    @Test
    fun `候选15s-迟到的旧会话回调被丢弃不影响当前已连接状态`() {
        // 迟到旧会话回调的丢弃是候选开关无关的共享逻辑，需在 candidateRecovery=true 下再次确认。
        val f = fx(false, false, candidateRecovery = true)
        f.transport.deviceAvailableAt = Long.MAX_VALUE
        f.repo.prepareConnection(address)
        f.repo.beginConnection()
        f.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.Ready))
        f.transport.emit(
            AncsTransportEvent.StateChanged(
                AncsConnectionState.Disconnected("stale", 0),
                sessionId = 99L,
            ),
        )
        assertSame(AncsConnectionState.Ready::class.java, f.repo.state.value::class.java)
    }

    @Test
    fun `候选15s-尝试频率与模拟恢复分布（实验条件输出，非真机保证）`() {
        // 1) 实际尝试频率（探测间隔序列）：连续失败时由 15s 基础间隔起步，
        //    超过 20 次后 2 倍几何退避，封顶 5min 并维持低频（不停止）。
        //    注意：这是**调度逻辑**的实测序列，不是向用户承诺的恢复时限。
        val p = CandidateDirectReconnectPolicy()
        val delays = mutableListOf<Long>()
        repeat(40) { delays += (p.onProbeResult(false) as CandidateDirectReconnectPolicy.Decision.Schedule).delayMillis }
        println("[候选15s 尝试频率] 连续失败下的探测间隔序列（ms）：")
        println(delays.take(24).joinToString(", "))
        println("…封顶后维持=${delays.last()}ms（=5min 封顶，不再增长、不返回停止）")
        assertEquals("封顶后维持 5min 低频", 5 * 60_000L, delays.last())

        // 2) 模拟恢复分布：各"回来时刻"下的恢复延迟与直连次数（假传输成功 + 握手≈2s 假设）。
        //    这是 JVM 模拟的**实验条件结果**，非真机保证——握手/权限/可连接性在真机可能延长或失败。
        val offsets = listOf(0L, 14_000L, 15_000L, 16_000L, 30_000L, 60_000L, 120_000L, 450_000L, 600_000L)
        println("[候选15s 模拟恢复分布] 单位=ms（基于握手≈2s 假设；-1 表示窗口内未恢复）")
        println("offset | 恢复延迟 | 直连尝试次数 | 备注")
        for (o in offsets) {
            val window = if (o > 300_000L) 15 * 60_000L else 12 * 60_000L
            val r = runScenario(false, false, o, candidateRecovery = true, windowMillis = window)
            val note = if (!r.reachedReady) "窗口内未恢复" else if (r.latencyMillis <= 30_000L) "快探窗口内(≤30s)" else "退避/低频阶段(不保证30s)"
            println(
                "%7d | %9d | %13d | %s".format(
                    o,
                    if (r.reachedReady) r.latencyMillis else -1,
                    r.directAttempts,
                    note,
                ),
            )
            // 不变量：实验条件下（假传输成功 + 设备准时回来）每个 offset 都应自动恢复
            assertTrue("候选15s offset=$o 应自动恢复（实验条件）", r.reachedReady)
        }
    }

    // ---------- 边界：恢复策略不得把用户暂停/系统问题误当普通重试 ----------

    @Test
    fun `用户主动断开后即便设备回来也不自动重连`() {
        val f = fx(false, false)
        f.transport.deviceAvailableAt = Long.MAX_VALUE
        f.repo.prepareConnection(address)
        f.repo.beginConnection()
        f.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.Ready))
        val afterReady = f.transport.connectCalls
        f.repo.disconnectByUser()
        // 设备此刻回来
        f.transport.deviceAvailableAt = f.clock.now
        // 跑 5 秒内的定时器：足够抓住"立即重连"这类错误行为，又避开连接达成后残留的握手看门狗（约 20s+）造成误判。
        var guard = 0
        while (f.scheduler.runNextDue(f.clock.now + 5_000L) && guard < 1000) guard++
        assertEquals("主动断开后不应再发起连接", afterReady, f.transport.connectCalls)
        assertSame(AncsConnectionState.Disconnected::class.java, f.repo.state.value::class.java)
    }

    @Test
    fun `蓝牙关闭期间不自动重连`() {
        val f = fx(false, false)
        f.transport.deviceAvailableAt = Long.MAX_VALUE
        f.repo.prepareConnection(address)
        f.repo.beginConnection()
        f.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.Ready))
        val afterReady = f.transport.connectCalls
        f.repo.onBluetoothPowerStateChanged(BluetoothPowerState.Off)
        f.transport.deviceAvailableAt = f.clock.now
        var guard = 0
        while (f.scheduler.runNextDue(f.clock.now + 120_000L) && guard < 1000) guard++
        assertEquals("蓝牙关闭期间不应再发起连接", afterReady, f.transport.connectCalls)
    }

    @Test
    fun `权限不足时不自动重连`() {
        val f = fx(false, false)
        f.transport.deviceAvailableAt = Long.MAX_VALUE
        f.repo.prepareConnection(address)
        f.repo.beginConnection()
        f.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.Ready))
        val afterReady = f.transport.connectCalls
        f.repo.onPermissionRequired()
        f.transport.deviceAvailableAt = f.clock.now
        var guard = 0
        while (f.scheduler.runNextDue(f.clock.now + 120_000L) && guard < 1000) guard++
        assertEquals("权限不足不应再发起连接", afterReady, f.transport.connectCalls)
    }

    @Test
    fun `配对失效为终态不自动重连`() {
        val f = fx(false, false)
        // 先通过一次成功连接到达 Ready（设备立即可用），避免初始失败 outcome 残留在队列里制造假重试
        f.transport.deviceAvailableAt = 0L
        f.repo.prepareConnection(address)
        f.repo.beginConnection()
        var g = 0
        while (f.repo.state.value !is AncsConnectionState.Ready && g < 2000) {
            g++
            f.scheduler.runNextDue(Long.MAX_VALUE)
        }
        assertTrue("应已到达 Ready", f.repo.state.value is AncsConnectionState.Ready)
        val afterReady = f.transport.connectCalls
        // 传输层上报配对失败（LE 绑定 / 链路加密建立失败）
        f.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.PairingFailed))
        // 设备此刻回来也不应触发任何自动重连
        f.transport.deviceAvailableAt = f.clock.now
        var guard = 0
        while (f.scheduler.runNextDue(f.clock.now + 120_000L) && guard < 1000) guard++
        assertEquals("配对失效不应再发起连接", afterReady, f.transport.connectCalls)
        assertSame(AncsConnectionState.PairingFailed::class.java, f.repo.state.value::class.java)
    }

    @Test
    fun `切换设备后重连目标应为新地址`() {
        val f = fx(false, false)
        f.transport.deviceAvailableAt = Long.MAX_VALUE
        f.repo.prepareConnection(address)
        f.repo.beginConnection()
        f.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.Ready))
        val other = "11:22:33:44:55:66"
        f.repo.prepareConnection(other)
        f.repo.beginConnection()
        assertEquals("重连目标应切换到新设备", other, f.transport.lastConnectedAddress)
    }

    @Test
    fun `迟到的旧会话回调被丢弃不影响当前已连接状态`() {
        val f = fx(false, false)
        f.transport.deviceAvailableAt = Long.MAX_VALUE
        f.repo.prepareConnection(address)
        f.repo.beginConnection()
        f.transport.emit(AncsTransportEvent.StateChanged(AncsConnectionState.Ready))
        // 迟到回调携带旧会话号(99)，仓库应忽略
        f.transport.emit(
            AncsTransportEvent.StateChanged(
                AncsConnectionState.Disconnected("stale", 0),
                sessionId = 99L,
            ),
        )
        assertSame(AncsConnectionState.Ready::class.java, f.repo.state.value::class.java)
    }
}
