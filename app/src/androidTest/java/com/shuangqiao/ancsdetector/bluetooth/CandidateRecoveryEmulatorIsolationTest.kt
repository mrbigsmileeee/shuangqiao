package com.shuangqiao.ancsdetector.bluetooth

import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList

/**
 * B 实验候选的 **Android 模拟器隔离实验**（Codex 2026-11-12 最终裁决批准；术语纠正：这是
 * "Android 模拟器隔离实验"，**不是真机实验**）。
 *
 * 与 JVM 单测（ConnectionRepositoryLongDisconnectRecoveryTest）的区别：这里在**真实 Android Runtime**
 * 上运行候选调度代码，用**真实 `Handler`/`Looper` 消息循环**驱动重连定时器，而不是手动推进的虚拟时钟。
 * 目的是验证候选策略在真实 Android 调度与真实线程环境下：① 进入长断连暂停后，候选 15s 直连探测确实在
 *   真实 Looper 上按节拍触发；② 单 GATT 不变量在真实跨线程调度下不被破坏；③ 探测计数在用户重试/自动
 *   重试后正确归零。
 *
 * 运行约束（与 `I:\WorkBuddy\android-isolation\PLAN.txt` 一致）：
 *  - 只对 `emulator-*` 安装与运行；绝不碰真机（含 `481QFGED22FEL` / 旧 `R5CN90NXD3B`）。
 *  - 注入**假传输**（`EmulatorFakeAncsTransport`）+ 真实 `Handler` 调度；**绝不调用真实 `removeBond`**，
 *    候选路径本身不触碰解绑端口，本测试亦不构造任何解绑编排器。
 *  - 经由测试配置**显式**传入 `candidateRecovery = true` 开启候选；生产 `ShuangqiaoApp` 仍默认 false，
 *    不得把"默认关闭的生产包测过"说成"候选已生效"。
 *  - 产物/证据放 I 盘，不覆盖现有候选包。
 *
 * 诚实边界（不得冒充）：本实验只证明候选调度逻辑在真实 Android Runtime 下运行正确；
 * **不证明**真实 iPhone 可连接时机、Flyme 后台行为或电池消耗。模拟器测试通过也不能消除
 * "退避到 5 分钟低频后，无法保证靠近后 30 秒内恢复"这一产品目标差距。
 *
 * 计时模型（由源码实测推导，非臆测）：
 *  - 物理断连后先走快速重连窗口：10 次 × 2000ms（FastReconnectPolicy），随后退避（本测试用 10ms）。
 *  - 累计 24 次失败后进入 `ReconnectPaused`；进入暂停态的那一次 `connect` 即 c24。
 *  - 进入暂停态后由 [CandidateDirectReconnectPolicy] 排定候选直连：第 1 次约 +15s，前 20 次都是 15s。
 *  - 故 15s 节拍只出现在"进入暂停态之后的候选探测"，首两次 `connect`（c1→c2）约 2.3s（快速窗口），
 *    本测试据此把基准取为"进入暂停态的那次连接"，而非 c1。
 */
@RunWith(AndroidJUnit4::class)
class CandidateRecoveryEmulatorIsolationTest {

    private lateinit var schedThread: HandlerThread
    private lateinit var schedHandler: Handler
    private lateinit var transport: EmulatorFakeAncsTransport
    private lateinit var repo: ConnectionRepository

    private val address = "AA:BB:CC:DD:EE:FF"

    @Before
    fun setUp() {
        // 独立的调度线程 + 真实 Looper：候选定时器与传输结果回调都跑在这个真实消息循环上。
        schedThread = HandlerThread("iso-candidate-sched").also { it.start() }
        schedHandler = Handler(schedThread.looper)
        transport = EmulatorFakeAncsTransport(handshakeMs = 300L, looper = schedThread.looper)
        repo = ConnectionRepository(
            transport = transport,
            // 退避用极短延迟，让"24 次失败 → ReconnectPaused"在秒级内完成（真实 Android 调度下）。
            backoff = ReconnectBackoff(baseDelaysMillis = listOf(10L, 10L, 10L), random = { 0.0 }),
            retryScheduler = object : RetryScheduler {
                override fun schedule(delayMillis: Long, action: () -> Unit): RetryHandle {
                    val r = Runnable { action() }
                    schedHandler.postDelayed(r, delayMillis)
                    return RetryHandle { schedHandler.removeCallbacks(r) }
                }
            },
            nowMillis = System::currentTimeMillis,
            maxConsecutiveFailures = 24,
            // 测试配置显式开启候选策略（生产默认 false，本处仅实验）。
            candidateRecovery = true,
        )
    }

    @After
    fun tearDown() {
        schedThread.quitSafely()
    }

    /** 轮询直到进入 ReconnectPaused（受真实 Android 调度节拍约束，需等到快速窗口耗尽 ~25s）。 */
    private fun waitUntilReconnectPaused(timeoutMillis: Long = 60_000L): Boolean {
        val start = System.currentTimeMillis()
        while (System.currentTimeMillis() - start < timeoutMillis) {
            if (repo.state.value is AncsConnectionState.ReconnectPaused) return true
            Thread.sleep(200L)
        }
        return false
    }

    /**
     * 真实 Android 调度下的候选直连：进入 ReconnectPaused 后，下一次候选 15s 直连应在真实 Looper 上
     * 按节拍触发（约 15s 后一次），且单 GATT 不变量不被破坏。
     */
    @Test
    fun candidateDirectConnectFiresOnRealAndroidSchedulerWithCorrectCadence() {
        transport.deviceAvailableAt = Long.MAX_VALUE // 设备永不回来 → 每次探测都会失败
        repo.prepareConnection(address)
        repo.beginConnection()

        // 等到进入长断连暂停态（约 25s：10 次快速窗口 × 2s + 退避）。
        assertTrue("应在限时内进入 ReconnectPaused（真实 Android 调度）", waitUntilReconnectPaused())

        // 进入暂停态的那一次连接（c24）作为基准；下一次候选 15s 直连应≈15s 后发生。
        val base = transport.connectTimes.last()
        val baseCount = transport.connectCalls
        // 真实 Looper 把第一次候选探测（约 +15s）跑完，容差足够覆盖调度抖动。
        Thread.sleep(16_000L)

        assertTrue("进入 ReconnectPaused 后候选 15s 直连应再次发生", transport.connectCalls > baseCount)
        val probe = transport.connectTimes.last()
        val gap = probe - base
        assertTrue("候选 15s 直连间隔应≈15s（实测 $gap ms）", gap in 12_000L..18_000L)
        assertEquals("单 GATT 不变量：不得出现第二条 GATT 被打开", 0, transport.dualGattViolations)
    }

    /**
     * 单 GATT 不变量：设备立即可用时，第一次直连即到达 Ready 并持有连接；之后不应再开第二条 GATT。
     */
    @Test
    fun singleGattInvariantHoldsUnderRealScheduling() {
        transport.deviceAvailableAt = 0L // 立即可用
        repo.prepareConnection(address)
        repo.beginConnection()
        Thread.sleep(8_000L) // 足以完成退避 + 首次直连 + 握手 + 到达 Ready（且不应再发第二次连接）
        assertTrue("设备可用时应到达 Ready", repo.state.value is AncsConnectionState.Ready)
        assertEquals("已连接后不应再开启第二条 GATT / 不应重复 connect", 1, transport.connectCalls)
        assertEquals("单 GATT：不得出现第二条 GATT 被打开", 0, transport.dualGattViolations)
    }

    /**
     * 探测计数清零：长断连恢复阶段进入暂停态后计数 >= 1；用户主动重试(retryNow) 与自动重试
     * (retryAfterPause) 都应把计数归零，且重新进入暂停态后计数能再次累计（真实 Android 调度下、跨线程读写仍一致）。
     */
    @Test
    fun counterResetsOnRetryUnderRealScheduling() {
        transport.deviceAvailableAt = Long.MAX_VALUE
        repo.prepareConnection(address)
        repo.beginConnection()
        assertTrue("应在限时内进入 ReconnectPaused", waitUntilReconnectPaused())
        assertTrue("进入暂停态时应已排定至少一次候选探测（计数>=1）", repo.pausedProbeAttempts >= 1)

        // 用户主动重试：计数归零
        repo.retryNow()
        assertEquals("用户主动重试后探测计数应清零", 0, repo.pausedProbeAttempts)

        // 重新推进到 ReconnectPaused 并再积累计数
        assertTrue("重试后应能再次进入 ReconnectPaused", waitUntilReconnectPaused())
        assertTrue("再次进入暂停态后计数应重新累计（>=1）", repo.pausedProbeAttempts >= 1)

        // 自动重试：计数归零
        repo.retryAfterPause()
        assertEquals("自动重试后探测计数应清零", 0, repo.pausedProbeAttempts)
    }

    /** 模拟器用假传输：实现 [AncsTransport]，用真实 Handler 延迟模拟握手/结果回调，绝不触碰真实蓝牙。 */
    class EmulatorFakeAncsTransport(
        private val handshakeMs: Long = 300L,
        looper: Looper,
    ) : AncsTransport {
        val connectCalls: Int
            get() = connectCount.get()
        val connectTimes: List<Long>
            get() = connectTimestamps.toList()
        var dualGattViolations: Int = 0
            private set
        var deviceAvailableAt: Long = Long.MAX_VALUE
        private val connectCount = java.util.concurrent.atomic.AtomicInteger(0)
        private val connectTimestamps = CopyOnWriteArrayList<Long>()
        private var openGatt = false
        private var liveSession = 0L
        private var sessionCounter = 0L
        private var listener: (AncsTransportEvent) -> Unit = {}
        private val handler = Handler(looper)

        override fun setEventListener(l: (AncsTransportEvent) -> Unit) { listener = l }

        override fun connect(addr: String): Result<Unit> {
            // 单 GATT 不变量守护：若已持有 GATT 还被要求再开，记一次违规（不抛异常以免打断 Looper）。
            if (openGatt) {
                dualGattViolations++
                return Result.failure(IllegalStateException("dual GATT opened"))
            }
            connectCount.incrementAndGet()
            connectTimestamps.add(System.currentTimeMillis())
            openGatt = true
            val session = ++sessionCounter
            liveSession = session
            handler.postDelayed({
                val available = System.currentTimeMillis() >= deviceAvailableAt
                if (available) {
                    listener(AncsTransportEvent.StateChanged(AncsConnectionState.DiscoveringServices, session))
                    listener(AncsTransportEvent.StateChanged(AncsConnectionState.Subscribing, session))
                    listener(AncsTransportEvent.StateChanged(AncsConnectionState.Ready, session))
                    // 到达 Ready 后保持 openGatt=true，模拟真实"已持连接"状态。
                } else {
                    listener(AncsTransportEvent.StateChanged(AncsConnectionState.Failed("sim gatt fail"), session))
                    openGatt = false
                }
            }, handshakeMs)
            return Result.success(Unit)
        }

        override fun close() { openGatt = false }
        override fun currentSessionId(): Long = liveSession
    }
}
