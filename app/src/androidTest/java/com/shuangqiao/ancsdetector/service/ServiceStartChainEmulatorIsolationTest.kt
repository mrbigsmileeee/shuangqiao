package com.shuangqiao.ancsdetector.service

import android.bluetooth.BluetoothAdapter
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.shuangqiao.ancsdetector.ShuangqiaoApp
import com.shuangqiao.ancsdetector.bluetooth.AncsTransport
import com.shuangqiao.ancsdetector.bluetooth.AncsTransportEvent
import com.shuangqiao.ancsdetector.bluetooth.ConnectionRepository
import com.shuangqiao.ancsdetector.bluetooth.ReconnectBackoff
import com.shuangqiao.ancsdetector.bluetooth.RetryHandle
import com.shuangqiao.ancsdetector.bluetooth.RetryScheduler
import com.shuangqiao.ancsdetector.device.PairingVerificationClue
import com.shuangqiao.ancsdetector.device.PairingVerificationClueStore
import com.shuangqiao.ancsdetector.device.PendingBondRemoval
import com.shuangqiao.ancsdetector.device.PendingBondRemovalStore
import com.shuangqiao.ancsdetector.device.SavedDevice
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 完整 Service 启动链隔离测试（双桥侧 2026-11-13 裁定：先隔离模拟器验证完整启动链）。
 *
 * 与 PairingVerificationEmulatorIsolationTest 的区别：本测试**不再手动构造 Service / 手调
 * autoBeginConnectionIfAllowed()**，而是由测试专用前台 Activity（[IsoLaunchActivity]）经系统调用启动
 * 真实 AncsConnectionService，让 Android 框架依次执行
 *   onCreate → onStartCommand(收到 Intent) → startForeground → 恢复/核对 → 守卫 → 仓库 beginConnection，
 * 并以 [AncsConnectionService.lifecycleTrace] 记录实际经过的节点，证明整条链真的被框架跑通，
 * 而不只是「服务对象存在」。
 *
 * 例外（诚实边界）：场景6（未决解绑）因模拟器真实蓝牙核对会非确定性核销注入记录，无法走完整启动链，
 * 改为**直接守卫测试**——直接调用真实 beginConnection（与完整链同一段守卫代码），
 * 以 transport.connect() 是否真触发为判定。完整链版本的真机验证另计（用户裁定「真机验证放在后面」）。
 *
 * 安全隔离（铁律）：
 *  - 只在 emulator-* 上跑；绝不碰真机。
 *  - 强制注入假蓝牙传输 / 假调度 / 可控存储；[buildSpy] 设置 app.injectedConnectionRepository，
 *    [launchRealChain] 启动时断言注入已就绪，缺少注入立即失败，不回退真实端口。
 *  - 不调用真实 removeBond；未决解绑路径仅由假 pendingStore 驱动。
 *  - 不记录通知正文 / 验证码 / 密钥。
 *  - 若系统拒绝启动（权限 / 前台限制），链不会跑完，断言失败（而非退回手调函数称全链通过）。
 *
 * 变异说明见 evidence-Service-StartChain-2026-11-13.txt：对守卫条件与 Intent 透传各做一次独立变异，
 * 对应测试应变红，回滚后变绿。
 */
@RunWith(AndroidJUnit4::class)
class ServiceStartChainEmulatorIsolationTest {

    private lateinit var app: ShuangqiaoApp

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        grantPermissions()
        // 清空记忆设备：确保 onStartCommand 内的 reconcilePairingVerification 走「无记忆地址」提前返回，
        // 不会因读真实配对表把 pairingVerificationRestoreFailed 复位（本测试直接控制该标志）。
        app.lastDeviceStore.clear()
    }

    @After
    fun tearDown() {
        AncsConnectionService.lastStartedInstance?.let { svc ->
            try { svc.stopSelf() } catch (_: Throwable) { }
        }
        AncsConnectionService.lastStartedInstance = null
        app.injectedConnectionRepository = null
        // 兜底清记忆设备：场景6会写入当前连接目标，避免污染后续用例的「无记忆地址」前提。
        app.lastDeviceStore.clear()
    }

    private fun grantPermissions() {
        val ui = InstrumentationRegistry.getInstrumentation().uiAutomation
        ui.grantRuntimePermission(app.packageName, android.Manifest.permission.BLUETOOTH_CONNECT)
        ui.grantRuntimePermission(app.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
    }

    // ========================================================================
    // 假传输 / 假调度 / 可观测 Spy
    // ========================================================================

    /** 不自动回调状态，判定完全由测试驱动；只记录 connect 调用地址。 */
    class IsoFakeAncsTransport : AncsTransport {
        val connectAddresses = mutableListOf<String>()
        private var listener: (AncsTransportEvent) -> Unit = {}
        override fun setEventListener(l: (AncsTransportEvent) -> Unit) { listener = l }
        override fun connect(deviceAddress: String): Result<Unit> {
            connectAddresses += deviceAddress
            return Result.success(Unit)
        }
        override fun close() { }
    }

    /** 不执行任何定时器动作：判定完全由直接调用驱动，杜绝异步重连干扰断言。 */
    class NoOpRetryScheduler : RetryScheduler {
        override fun schedule(delayMillis: Long, action: () -> Unit): RetryHandle = RetryHandle { }
    }

    /** 可控测试接缝：只多记一笔「仓库自动入口 beginConnection 是否被调用」及其 userInitiated 实参，
     *  并暴露底层假传输的 connect 调用，作为「是否真正发起连接」的判定依据（拦截发生在 beginConnection 内部，
     *  beginConnection 仍会被调用一次，所以必须用 transport.connectAddresses 判断是否真连）。 */
    class SpyRepo(
        transport: AncsTransport,
        verificationStore: PairingVerificationClueStore? = null,
        pendingStore: PendingBondRemovalStore? = null,
    ) : ConnectionRepository(
        transport = transport,
        backoff = ReconnectBackoff(),
        retryScheduler = NoOpRetryScheduler(),
        intentStore = null,
        pendingStore = pendingStore,
        verificationStore = verificationStore,
    ) {
        val fakeTransport: IsoFakeAncsTransport = transport as IsoFakeAncsTransport
        var beginConnectionCalls = 0
            private set
        var lastBeginUserInitiated: Boolean? = null
            private set

        override fun beginConnection(userInitiated: Boolean) {
            lastBeginUserInitiated = userInitiated
            beginConnectionCalls++
            super.beginConnection(userInitiated)
        }
    }

    /** 返回固定待核对解绑记录的假存储，用于驱动「未决解绑拦截」路径（不触碰真实系统）。 */
    class FakePendingStore(private val records: List<PendingBondRemoval>) : PendingBondRemovalStore {
        override fun read(): List<PendingBondRemoval> = records
        override fun write(records: List<PendingBondRemoval>): Boolean = true
    }

    /** read() 抛异常：模拟「存储恢复读取失败」——仓库应如实置 pairingVerificationRestoreFailed=true（与真实 restorePairingVerificationClues 抛异常同效）。 */
    class ThrowingVerificationStore : PairingVerificationClueStore {
        override fun read(): List<PairingVerificationClue> = throw RuntimeException("injected read failure")
        override fun write(records: List<PairingVerificationClue>): Boolean = false
    }

    // ========================================================================
    // 启动辅助
    // ========================================================================

    /**
     * 设置注入后，由系统经前台 Activity 启动真实 Service；返回框架创建的实例。
     * 启动前断言 app.injectedConnectionRepository 已就绪——缺失即视为隔离失效，立即失败。
     */
    private fun launchRealChain(userInitiated: Boolean, spy: SpyRepo): AncsConnectionService? {
        assertNotNull("注入仓库必须就绪，否则视为隔离失效（不回退真实端口）", app.injectedConnectionRepository)
        IsoLaunchActivity.pendingUserInitiated = userInitiated
        val scenario = ActivityScenario.launch(IsoLaunchActivity::class.java)
        // 轮询等待框架实际创建 Service 并跑完 onStartCommand（startForeground 同步完成）。
        val deadline = System.currentTimeMillis() + 8_000L
        while (System.currentTimeMillis() < deadline) {
            val svc = AncsConnectionService.lastStartedInstance
            if (svc != null && svc.lifecycleTrace.contains("onStartCommand")) break
            Thread.sleep(30L)
        }
        scenario.close()
        return AncsConnectionService.lastStartedInstance
    }

    private fun buildSpy(
        pendingStore: PendingBondRemovalStore? = null,
        verificationStore: PairingVerificationClueStore? = null,
    ): SpyRepo {
        val spy = SpyRepo(IsoFakeAncsTransport(), verificationStore = verificationStore, pendingStore = pendingStore)
        app.injectedConnectionRepository = spy
        return spy
    }

    private fun assertChainReachedStart(svc: AncsConnectionService?) {
        assertNotNull("框架必须实际创建 Service 实例（不是手调函数）", svc)
        val trace = svc!!.lifecycleTrace
        assertTrue("必须实际进入 onStartCommand", trace.contains("onStartCommand"))
        assertTrue("startForeground 必须实际被调用", trace.contains("startForeground"))
        assertTrue("必须实际评估守卫", trace.contains("guardEval"))
    }

    // ========================================================================
    // 用例（合并覆盖裁定要求的 7 类场景）
    // ========================================================================

    /**
     * 场景1：恢复读取失败 + 自动启动。
     * 期望：实际进入 onStartCommand；不发起 beginConnection（保留可观察的核对责任）。
     */
    @Test
    fun evidenceStart_restoreReadFailedAutoStart_noBlindConnect() {
        // 验证存储 read() 抛异常 → 仓库如实置 pairingVerificationRestoreFailed=true（与真实路径 restorePairingVerificationClues 抛异常同效）
        val spy = buildSpy(verificationStore = ThrowingVerificationStore())
        spy.restorePairingVerificationClues()
        val svc = launchRealChain(userInitiated = false, spy = spy)
        assertChainReachedStart(svc)
        val trace = svc!!.lifecycleTrace
        assertFalse("恢复读取失败时必须保留可观察的核对责任，绝不盲连", trace.contains("guardPass.beginConnection"))
        assertEquals("恢复读取失败时 beginConnection 绝不能被调用", 0, spy.beginConnectionCalls)
    }

    /**
     * 场景2：读取成功 + 自动启动。
     * 期望：正常进入连接入口；假传输收到预期调用。
     */
    @Test
    fun evidenceStart_restoreSuccessAutoStart_connects() {
        val spy = buildSpy() // 默认 pairingVerificationRestoreFailed=false，无待核对
        val svc = launchRealChain(userInitiated = false, spy = spy)
        assertChainReachedStart(svc)
        val trace = svc!!.lifecycleTrace
        assertTrue("恢复成功时守卫应放行并进入 beginConnection", trace.contains("guardPass.beginConnection"))
        assertEquals(1, spy.beginConnectionCalls)
        assertEquals(false, spy.lastBeginUserInitiated)
    }

    /**
     * 场景3：EXTRA_USER_INITIATED=true。
     * 期望：标记从启动 Intent 经 Service 传到仓库（真实透传路径，区别于手调函数）。
     */
    @Test
    fun evidenceStart_userInitiatedTrue_propagatedThroughIntent() {
        val spy = buildSpy()
        val svc = launchRealChain(userInitiated = true, spy = spy)
        assertChainReachedStart(svc)
        assertTrue(svc!!.lifecycleTrace.contains("guardPass.beginConnection"))
        assertEquals(1, spy.beginConnectionCalls)
        assertEquals(true, spy.lastBeginUserInitiated) // 标记从启动 Intent 经 Service 传到仓库
    }

    /**
     * 场景4：未带标记或 false。
     * 期望：按自动连接处理，不能误判为用户主动。
     */
    @Test
    fun evidenceStart_noFlagTreatedAsAuto() {
        val spy = buildSpy()
        val svc = launchRealChain(userInitiated = false, spy = spy) // 不带 EXTRA_USER_INITIATED=true
        assertChainReachedStart(svc)
        assertEquals(1, spy.beginConnectionCalls)
        assertEquals(false, spy.lastBeginUserInitiated) // 不能误判为用户主动
    }

    /**
     * 场景5：恢复读取失败 + 用户主动标记。
     * 期望：配对安全守卫仍然生效（userInitiated 不能绕过）。
     */
    @Test
    fun evidenceStart_restoreFailedPlusUserInitiated_guardStillBlocks() {
        val spy = buildSpy(verificationStore = ThrowingVerificationStore())
        spy.restorePairingVerificationClues() // 置 pairingVerificationRestoreFailed=true
        val svc = launchRealChain(userInitiated = true, spy = spy)
        assertChainReachedStart(svc)
        val trace = svc!!.lifecycleTrace
        assertFalse("即使用户主动（EXTRA_USER_INITIATED=true），配对安全守卫仍须生效", trace.contains("guardPass.beginConnection"))
        assertEquals(0, spy.beginConnectionCalls)
    }

    /**
     * 场景6：未决解绑条件下的自动 / 用户主动路径（**直接守卫测试**，非完整启动链）。
     *
     * 完整启动链版本在模拟器上不可行：服务的 [AncsConnectionService.reconcilePendingBondRemoval]
     * 会拿真实 BluetoothAdapter.bondedDevices() 核对注入的待核对记录，而模拟器 getBondedDevices()
     * 不稳定（空 / 返回本机地址），会非确定性地把注入记录核销掉，使拦截无从按地址匹配。
     * 真机完整链验证另计（用户裁定「真机验证放在后面」）。
     *
     * 此处改为**直接守卫测试**：直接调用真实 beginConnection（与完整链调用的是同一段守卫代码），
     * 以真实 transport.connect() 是否被触发作为「是否真发起连接」的判定（而非 wrap 计数，
     * 因为 beginConnection 被调用一次不代表真的连）。明确标注：这**不是**完整启动链，只验证守卫语义。
     *
     * 期望：自动被未决解绑拦截（不触发真实连接）；用户主动绕过未决解绑拦截（不绕过配对安全守卫）并真正发起连接。
     */
    @Test
    fun evidenceStart_pendingUnpair_autoBlockedUserAllowed() {
        val targetAddr = "AA:BB:CC:DD:EE:FF"
        val pending = FakePendingStore(
            listOf(PendingBondRemoval(address = targetAddr, wishVersion = 1L, deferredReconnect = false)),
        )
        val spy = buildSpy(pendingStore = pending)
        // 载入待核对记录到内存（与完整链 restorePendingBondRemovals 同一方法）
        val restored = spy.restorePendingBondRemovals()
        assertTrue("待核对记录必须成功载入内存", restored >= 1)

        // 设置「当前连接目标」= targetAddr，使 currentAddress() 命中待核对记录
        // （restoreRememberedConnection 在 Idle 且 shouldAutoConnect 时把 intent 置为 Connecting(targetAddr)，
        //  从而 currentAddress() 返回该地址；这是真实行为，并非缺陷）。
        val remembered = spy.restoreRememberedConnection(targetAddr)
        assertTrue("必须把当前连接目标设为待核对地址", remembered)

        // 自动路径：应被未决解绑拦截
        // （beginConnection 仍被调用一次，但守卫提前 return，绝不触发真实 connect）
        spy.beginConnection(userInitiated = false)
        assertEquals("未决解绑下自动连接必须被拦截：绝不可发起真实连接", 0, spy.fakeTransport.connectAddresses.size)
        assertEquals("自动路径必须命中未决解绑拦截（beginConnection 仍记一次调用）", 1, spy.beginConnectionCalls)
        assertEquals(false, spy.lastBeginUserInitiated)

        // 用户主动路径：应绕过未决解绑拦截（不绕过配对安全守卫），真正发起连接
        spy.beginConnection(userInitiated = true)
        assertEquals("用户主动路径必须放行并发起真实连接", 1, spy.fakeTransport.connectAddresses.size)
        assertEquals("用户主动路径连接的必须是待核对地址", targetAddr, spy.fakeTransport.connectAddresses[0])
        assertEquals(true, spy.lastBeginUserInitiated)
    }

    /**
     * 场景7：Service 重建（测试主动 stopSelf + 重新启动，说明：不是系统回收重启）。
     * 期望：两次都各自记录 onCreate→onStartCommand，且为不同实例。
     */
    @Test
    fun evidenceStart_serviceRebuild_recordsNewChain() {
        val spy1 = buildSpy()
        val svc1 = launchRealChain(userInitiated = false, spy = spy1)
        assertNotNull(svc1)
        val trace1 = svc1!!.lifecycleTrace
        assertTrue(trace1.contains("onCreate"))
        assertTrue(trace1.contains("onStartCommand"))

        // 测试主动停止并再次启动（明确：这是测试主动 stopSelf + 重新启动，不是系统回收重启）
        svc1.stopSelf()
        AncsConnectionService.lastStartedInstance = null

        val svc2 = launchRealChain(userInitiated = false, spy = buildSpy())
        assertNotNull(svc2)
        assertTrue("重建后应为新实例", svc2 !== svc1)
        val trace2 = svc2!!.lifecycleTrace
        assertTrue(trace2.contains("onCreate"))
        assertTrue(trace2.contains("onStartCommand"))
    }
}
