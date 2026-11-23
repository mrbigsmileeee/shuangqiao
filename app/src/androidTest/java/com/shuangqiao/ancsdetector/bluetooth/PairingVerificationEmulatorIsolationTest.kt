package com.shuangqiao.ancsdetector.bluetooth

import android.app.Service
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.shuangqiao.ancsdetector.ShuangqiaoApp
import com.shuangqiao.ancsdetector.device.AndroidStringPreferences
import com.shuangqiao.ancsdetector.device.PairingVerificationClue
import com.shuangqiao.ancsdetector.device.PairingVerificationClueStore
import com.shuangqiao.ancsdetector.device.PreferencesPairingVerificationClueStore
import com.shuangqiao.ancsdetector.service.AncsConnectionService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 配对核对隔离模拟器 instrumentation（Codex 2026-11-13 复审批准进入隔离测试）。
 *
 * 运行约束（与 `I:\WorkBuddy\android-isolation\PLAN.txt` 一致，逐项执行）：
 * 1. 只对 `emulator-*` 设备；安装与运行一律显式 `-s emulator-5554`，绝不碰真机
 *    （`481QFGED22FEL` / 旧 `R5CN90NXD3B`）。
 * 2. 强制注入**具体**假传输（`IsoFakeAncsTransport`，实现 [AncsTransport]）与（可选）假存储；
 *    绝不调用真实 BLE、绝不触碰真实配对/解绑。生产旧解绑路径未接线，本测试不触发它。
 * 3. 证据经 `Logcat` tag=`ISO_VERIFY` 输出（与既有隔离测试同构），由宿主抓回写三份证据文件：
 *    A 真实 SharedPreferences 配对线索落盘/恢复、B 真实 Service 调度目标绑定、C 真实运行时判定与存储失败行为。
 *
 * 本测试回答 Codex 批准的两项重点：
 *  - 重点①：存储失败后的生产行为（读失败 → 重建无线索 → 是否盲连；当前行为被记为**待修缺陷**，不冒充绿灯）。
 *  - 重点②：用**真实 Service** 的广播→判定→排期/取消整条链验证目标绑定（他设备事件不取消 iPhone 重查；
 *    代次绑定；重配对只恢复一次；暂停/切换/未决解绑不误连；不可读时有界调度停且责任如实保留）。
 *
 * 诚实边界（不得冒充）：
 *  - 真实 Android 模拟器上**没有**已配对的 iPhone，因此「读配对表判缺失/判恢复」这一步无法安全注入，
 *    由 [onBondStateChanged] 驱动的证据登记／排期部分（真实 Service 链）被实测；读表判定依赖真实
 *    [android.bluetooth.BluetoothAdapter]，本批标「未在模拟器上验证读表判定」，不冒充。
 *  - 真实 Service 组件生命周期由 `startService` 真实驱动（onCreate→onStartCommand），区别于 JVM 假件。
 *  - 磁盘写失败在真实 Framework 上无法安全、可重复注入（生产写入路径未暴露注入点），
 *    存储失败行为用 JVM 等价假件（[FailingReadStore]/[FailingWriteStore]）在真实运行时覆盖，
 *    不声称在真实磁盘故障下复现。
 */
@RunWith(AndroidJUnit4::class)
class PairingVerificationEmulatorIsolationTest {

    private lateinit var app: ShuangqiaoApp
    private lateinit var scope: CoroutineScope
    private val iphone = "AA:BB:CC:DD:EE:FF"
    private val other = "11:22:33:44:55:66"

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    }

    @After
    fun tearDown() {
        // 手动驱动的 Service 不走系统生命周期，必须显式 onDestroy 清理（注销广播/取消协程作用域）。
        stopServiceSafe(AncsConnectionService.lastStartedInstance)
        AncsConnectionService.lastStartedInstance = null
        app.injectedConnectionRepository = null
        scope.cancel()
    }

    /** 仅 instrumentation 内部：绕过不可见的 protected onDestroy，安全清理手动驱动的 Service。 */
    private fun stopServiceSafe(svc: AncsConnectionService?) {
        if (svc == null) return
        try {
            Service::class.java.getDeclaredMethod("onDestroy").apply { isAccessible = true }
                .invoke(svc)
        } catch (_: Throwable) {
            // 清理失败不应影响其它测试
        }
    }

    private fun logEvidence(tag: String, message: String) {
        Log.i("ISO_VERIFY", "$tag $message")
    }

    // ========================================================================
    // 假传输：记录 connect 调用地址，绝不自动回调状态（判定完全由测试驱动）。
    // ========================================================================

    class IsoFakeAncsTransport : AncsTransport {
        val connectAddresses = mutableListOf<String>()
        private var listener: (AncsTransportEvent) -> Unit = {}
        override fun setEventListener(l: (AncsTransportEvent) -> Unit) { listener = l }
        override fun connect(deviceAddress: String): Result<Unit> {
            connectAddresses += deviceAddress
            return Result.success(Unit)
        }
        override fun close() {}
    }

    /** 不执行任何定时器动作：判定测试完全由直接调用驱动，杜绝异步重连干扰断言。 */
    class NoOpRetryScheduler : RetryScheduler {
        override fun schedule(delayMillis: Long, action: () -> Unit): RetryHandle = RetryHandle { }
    }

    private fun buildRepo(
        transport: AncsTransport,
        verificationStore: PairingVerificationClueStore?,
    ): ConnectionRepository = ConnectionRepository(
        transport = transport,
        backoff = ReconnectBackoff(),
        retryScheduler = NoOpRetryScheduler(),
        verificationStore = verificationStore,
    )

    private fun realStore(ctx: Context, name: String): PairingVerificationClueStore {
        val prefs = ctx.getSharedPreferences(name, Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        return PreferencesPairingVerificationClueStore(AndroidStringPreferences(prefs))
    }

    /** 已判缺失、处于核对终态、目标为 iphone 的仓库（不连真实设备）。 */
    private fun terminalRepo(
        transport: AncsTransport,
        store: PairingVerificationClueStore? = null,
    ): ConnectionRepository {
        val repo = buildRepo(transport, store)
        repo.prepareConnection(iphone)
        repo.beginConnection()
        assertTrue(repo.onPairingRecordLost(iphone))
        return repo
    }

    /**
     * 手动驱动**真实** [AncsConnectionService] 生命周期（与 [UnpairAndroidEmulatorIsolationTest]
     * 同构）：直接构造实例并调用 onCreate，避免 instrumentation 内 `startService` 触发系统
     * "Force stopping due to start instr" 杀死测试进程，也避免 onStartCommand 的 startForeground
     * 在后台 instrumentation 进程抛 ForegroundServiceStartNotAllowed。
     *
     * 代价：手动构造绕过了系统 attach，需补上 application 与 base context（仅本测试内部反射），
     * 不改动任何生产代码。onCreate 会注册真实广播接收器并把实例登记到 lastStartedInstance；
     * 之后显式用 STATE_ON 触发"蓝牙开 + 启动"的本义——对有核对责任的 iPhone 排一次有界重查，
     * 与 onStartCommand 内 scheduleVerificationRecheck 同语义。
     */
    private fun startRealServiceWith(repo: ConnectionRepository): AncsConnectionService {
        app.injectedConnectionRepository = repo
        val svc = AncsConnectionService()
        // 补 application（生产代码经 `application as ShuangqiaoApp` 取仓库；手动驱动时框架不注入）。
        Service::class.java.getDeclaredField("mApplication").apply { isAccessible = true }
            .set(svc, app)
        // 补 base context（attachBaseContext 受保护，反射调用）。
        ContextWrapper::class.java.getDeclaredMethod("attachBaseContext", Context::class.java)
            .apply { isAccessible = true }.invoke(svc, app)
        svc.onCreate()
        // 模拟"蓝牙开 + 服务启动"：触发对 iPhone 的有界重查排期（不发起 GATT，state 仍为核对终态）。
        svc.onBluetoothStateChanged(android.bluetooth.BluetoothAdapter.STATE_ON)
        assertNotNull("real AncsConnectionService must be created by manual lifecycle drive", svc)
        return svc
    }

    /** 轮询直到条件成立（onStartCommand 在 onCreate 之后由系统投递，需等其排好重查）。 */
    private fun waitForCondition(timeoutMs: Long = 3_000L, cond: () -> Boolean): Boolean {
        val start = System.currentTimeMillis()
        while (System.currentTimeMillis() - start < timeoutMs) {
            if (cond()) return true
            Thread.sleep(20L)
        }
        return cond()
    }

    // ========================================================================
    // 证据 A：真实 SharedPreferences 落盘/恢复配对核对线索（真实 Framework 磁盘语义）
    // ========================================================================

    @Test
    fun evidenceA_realSharedPreferencesRoundTripsVerificationClue() {
        val store = realStore(app, "verify_iso_prefs_A")
        val repo1 = buildRepo(IsoFakeAncsTransport(), store)
        repo1.prepareConnection(iphone)
        repo1.beginConnection()
        assertTrue("onPairingRecordLost must switch to needs-verification", repo1.onPairingRecordLost(iphone))
        // 线索必须真实落盘到 SharedPreferences（不是 JVM 假 Map）。
        assertTrue("clue must be persisted to real SharedPreferences", store.read().any { it.address == iphone })

        // 重建：新仓库实例 + 同一份真实磁盘偏好。
        val repo2 = buildRepo(IsoFakeAncsTransport(), store)
        val restored = repo2.restorePairingVerificationClues()
        assertEquals(1, restored)
        assertTrue("responsibility must survive a real SharedPreferences rebuild", repo2.hasPairingVerificationResponsibility(iphone))
        logEvidence(
            "A",
            "roundtrip addr=$iphone restored=$restored " +
                "responsibilityAfterRebuild=${repo2.hasPairingVerificationResponsibility(iphone)}",
        )
    }

    // ========================================================================
    // 证据 B：真实 Service 调度目标绑定（重点②）
    // ========================================================================

    @Test
    fun evidenceB_realServiceBindsRecheckToTargetAndIgnoresOtherDevice() {
        val transport = IsoFakeAncsTransport()
        val store = realStore(app, "verify_iso_prefs_B")
        val repo = terminalRepo(transport, store) // 终态 + 责任在 iphone
        val svc = startRealServiceWith(repo)

        // 服务启动后真实链：reconcile/schedule 已尝试为 iPhone 排重查（蓝牙不可读时退回有界重查；
        // 可读空表时已正确收口为「缺失」——二者都是真实 Service 行为，故只断言确定性不变量）。
        val scheduledAfterStartup = svc.verificationRecheckScheduler.isScheduledFor(iphone)
        assertTrue(
            "iPhone verification responsibility must be present after startup (real Service chain ran)",
            repo.hasPairingVerificationResponsibility(iphone),
        )
        logEvidence("B", "scheduledAfterStartup=$scheduledAfterStartup")

        // 目标设备自身的 BOND_NONE：登记证据、代次推进（P1-1 确定性不变量）。
        val tokenBeforeIphone = repo.pairingEvidenceToken()
        svc.onBondStateChanged(iphone, BluetoothDevice.BOND_NONE)
        assertTrue(
            "evidence token must advance for the target device's BOND_NONE (P1-1)",
            repo.pairingEvidenceToken() > tokenBeforeIphone,
        )
        assertTrue(
            "iPhone verification responsibility must be retained after its own BOND_NONE",
            repo.hasPairingVerificationResponsibility(iphone),
        )

        // 他设备广播 BOND_NONE：重查目标绝不得被切换成 other（P1-2 核心），也不得推进代次（P1-1）。
        val tokenBeforeOther = repo.pairingEvidenceToken()
        svc.onBondStateChanged(other, BluetoothDevice.BOND_NONE)
        val (targetAfterOther, _) = svc.debugRecheckState()
        assertTrue(
            "recheck target must NOT switch to the other device (P1-2)",
            targetAfterOther != other,
        )
        assertFalse(
            "other device must not have its own recheck scheduled (P1-2)",
            svc.verificationRecheckScheduler.isScheduledFor(other),
        )
        assertEquals(
            "evidence token must NOT advance for a non-target device (P1-1)",
            tokenBeforeOther,
            repo.pairingEvidenceToken(),
        )
        // 若 iPhone 重查仍排定，其目标必为 iPhone（绝不可能是 other）。
        if (svc.verificationRecheckScheduler.isScheduledFor(iphone)) {
            assertEquals("scheduled recheck target must be the iPhone", iphone, targetAfterOther)
        }
        logEvidence(
            "B",
            "scheduledAfterStartup=$scheduledAfterStartup " +
                "tokenIphoneAdvanced=${repo.pairingEvidenceToken() > tokenBeforeIphone} " +
                "targetAfterOther=$targetAfterOther " +
                "otherHasRecheck=${svc.verificationRecheckScheduler.isScheduledFor(other)} " +
                "tokenOtherUnchanged=${repo.pairingEvidenceToken() == tokenBeforeOther}",
        )
    }

    @Test
    fun evidenceB_realServiceKeepsVerificationThroughBluetoothRecovery() {
        val transport = IsoFakeAncsTransport()
        val store = realStore(app, "verify_iso_prefs_B2")
        val repo = terminalRepo(transport, store)
        val svc = startRealServiceWith(repo)
        // terminalRepo 的 beginConnection 已发起过一次连接，作为比较基线。
        val before = transport.connectAddresses.count { it == iphone }

        // 蓝牙恢复：真实链必须重协调 + 重排有界重查，责任不丢、且不**新增**任何 GATT 连接（不盲连）。
        svc.onBluetoothStateChanged(android.bluetooth.BluetoothAdapter.STATE_ON)
        assertTrue(
            "after bluetooth recovery the iPhone recheck must still be scheduled (not blind-retried)",
            waitForCondition { svc.verificationRecheckScheduler.isScheduledFor(iphone) },
        )
        assertTrue("debugRecheckState 在蓝牙恢复后仍应报告已排定", svc.debugRecheckState().second)
        // 蓝牙恢复不得**新增**任何 GATT 连接：责任仍在核对态，任何连接都必须先经可靠读数。
        assertEquals(
            "bluetooth recovery must NOT blindly (re)connect while verification pending",
            before,
            transport.connectAddresses.count { it == iphone },
        )
        logEvidence(
            "B",
            "afterBtRecovery scheduledForIphone=${svc.verificationRecheckScheduler.isScheduledFor(iphone)} " +
                "blindConnects=${transport.connectAddresses.count { it == iphone }}",
        )
    }

    // ========================================================================
    // 证据 C：真实运行时判定 + 存储失败行为（重点① + 重点②深层判定）
    // ========================================================================

    /** 重点②：重配对只恢复一次（BOND_BONDED 后的核实出口只开一次 GATT）。 */
    @Test
    fun evidenceC_repairResumesConnectionExactlyOnce() {
        val transport = IsoFakeAncsTransport()
        val repo = terminalRepo(transport)
        repo.noteBondedEvidenceObserved(iphone)
        assertTrue("resume after verified pairing must connect once", repo.resumeAfterPairingVerified(iphone))
        val afterFirst = transport.connectAddresses.count { it == iphone }
        // 重复广播/重复核对不得开第二条 GATT。
        assertFalse("duplicate resume must NOT open a second GATT", repo.resumeAfterPairingVerified(iphone))
        assertEquals(
            "exactly one GATT connection for the repair (beginConnection already connected once)",
            afterFirst,
            transport.connectAddresses.count { it == iphone },
        )
        logEvidence("C", "repairConnects=$afterFirst duplicateBlocked=${!repo.resumeAfterPairingVerified(iphone)}")
    }

    /** 重点②：用户暂停（主动断开）后不得误连。 */
    @Test
    fun evidenceC_pausedByUserBlocksResume() {
        val transport = IsoFakeAncsTransport()
        val repo = terminalRepo(transport)
        repo.disconnectByUser()
        val before = transport.connectAddresses.count { it == iphone }
        assertFalse("paused-by-user must NOT resume to GATT", repo.resumeAfterPairingVerified(iphone))
        assertEquals(before, transport.connectAddresses.count { it == iphone })
        logEvidence("C", "pausedBlocksResume=${!repo.resumeAfterPairingVerified(iphone)}")
    }

    /** 重点②：切换目标设备后不得对旧设备误连。 */
    @Test
    fun evidenceC_switchedTargetBlocksOldDeviceResume() {
        val transport = IsoFakeAncsTransport()
        val repo = terminalRepo(transport)
        repo.prepareConnection(other) // 切换到 other：意图地址改变，iphone 线索仍留但不该被旧地址消费
        val before = transport.connectAddresses.count { it == iphone }
        assertFalse("resume must target the current device, not the old iphone", repo.resumeAfterPairingVerified(iphone))
        assertEquals(before, transport.connectAddresses.count { it == iphone })
        logEvidence("C", "switchedBlocksOldDevice=${!repo.resumeAfterPairingVerified(iphone)}")
    }

    /** 重点②：存在未决解绑时不得误连。 */
    @Test
    fun evidenceC_pendingUnpairBlocksResume() {
        val transport = IsoFakeAncsTransport()
        val repo = terminalRepo(transport)
        assertTrue(repo.beginBondRemoval(iphone))
        val before = transport.connectAddresses.count { it == iphone }
        assertFalse("pending unpair must NOT resume to GATT", repo.resumeAfterPairingVerified(iphone))
        assertEquals(before, transport.connectAddresses.count { it == iphone })
        logEvidence("C", "pendingUnpairBlocksResume=${!repo.resumeAfterPairingVerified(iphone)}")
    }

    /** 重点②：迟到（代次不符）的缺失证据被拒，责任保留，不发起 GATT。 */
    @Test
    fun evidenceC_staleLossEvidenceRejectedResponsibilityRetained() {
        val transport = IsoFakeAncsTransport()
        val repo = buildRepo(transport, null)
        repo.prepareConnection(iphone)
        repo.beginConnection()
        // 读数前先取号；读表期间用户完成重新配对（BOND_BONDED）会推进代次，使旧号失效。
        val staleToken = repo.pairingEvidenceToken()
        repo.noteBondedEvidenceObserved(iphone) // 代次推进 → 旧号变为迟到
        val before = transport.connectAddresses.count { it == iphone }
        val rejected = !repo.onPairingRecordLost(iphone, staleToken)
        assertTrue("stale loss evidence must be rejected", rejected)
        assertTrue("responsibility must be retained after stale evidence", repo.hasPairingVerificationResponsibility(iphone))
        assertEquals(before, transport.connectAddresses.count { it == iphone })
        logEvidence(
            "C",
            "staleRejected=$rejected " +
                "responsibilityRetained=${repo.hasPairingVerificationResponsibility(iphone)}",
        )
    }

    /**
     * 重点①（回归）：读线索失败 → 重建进入核对熔断 → 不允许盲连。
     *
     * 诚实做法（Codex 要求）：不把测试预期改成绿灯。这里断言「重建后不得发起 GATT 盲连」，
     * 该断言必须保持通过，防止重建再次退化成盲连。
     */
    @Test
    fun evidenceC_failedRestoreMustNotBlindConnect() {
        val store = FailingReadStore()
        val transport1 = IsoFakeAncsTransport()
        val repo1 = buildRepo(transport1, store)
        repo1.prepareConnection(iphone)
        repo1.beginConnection()
        assertTrue(repo1.onPairingRecordLost(iphone)) // 线索创建并落盘（write 成功）

        // 进程重建：新仓库 + 同一份「读会抛异常」的存储 → 读失败 → 0 条恢复。
        val transport2 = IsoFakeAncsTransport()
        val repo2 = buildRepo(transport2, store)
        val restored = repo2.restorePairingVerificationClues()
        assertEquals(0, restored)
        assertTrue("restore failure must be observable (not falsely claimed recovered)", repo2.pairingVerificationRestoreFailed)

        // 重建后按普通启动路径：恢复失败熔断必须把状态钉在核对态，不得进入 GATT。
        repo2.prepareConnection(iphone)
        repo2.beginConnection(userInitiated = false)
        val blindConnects = transport2.connectAddresses.count { it == iphone }

        logEvidence(
            "C",
            "restoreFailed=${repo2.pairingVerificationRestoreFailed} " +
                "blindConnectsAfterFailedRestore=$blindConnects " +
                "restoreFailureBlockedBlindConnect=${blindConnects == 0}",
        )

        // 安全不变量：重建读失败后不得发起 GATT。
        assertEquals(
            "rebuild after failed verification-clue restore must NOT proceed to GATT; " +
                "observed blind connects=$blindConnects",
            0,
            blindConnects,
        )
    }

    // ========================================================================
    // 证据 B（续）：Service 层自动连接守卫（autoBeginConnectionIfAllowed）
    // 诚实边界（双桥侧复审 2026-11-13）：
    //  - 本批用例手动构造真实 Service 对象、调用 onCreate、再直接驱动抽出的守卫函数
    //    autoBeginConnectionIfAllowed()；它们验证这段守卫函数的行为，并用变异验证证明测试对该守卫敏感。
    //    它们【没有】验证系统实际执行的完整 onStartCommand 调用链（startForeground 在手动
    //    instrumentation 下无法安全触发，故抽出函数由测试直接驱动）。完整系统调度的 onStartCommand
    //    路径尚需单独验证。
    //  - 「先准备连接、再令恢复读取失败」是人为构造的交错状态，适合作为守卫敏感性测试，
    //    但不能单凭它证明真实冷启动一定按此顺序发生。
    // 设计约束：不得假绿——必须证明移除守卫就会触发可观察的 beginConnection 调用；以正常读取成功作对照。
    // 由于仓库层 :246 旗标在 flag=true 时也会把状态钉在 PairingNeedsVerification 从而阻断 GATT，
    // 单看端口调用为零无法区分是仓库层还是 Service 层拦的，故用 Spy 仓库统计 beginConnection 调用
    // ——这正是 Service 守卫唯一能决定的事。
    // 两条规则分开测：① 配对安全守卫（state/flag）——两条路径都拦；② 未决解绑拦截——
    // 仅自动路径拦、用户主动路径绕过（userInitiated 透传）。
    // ========================================================================

    /**
     * 规则①（配对安全守卫，自动路径）：恢复失败标志为 true 时，守卫不得调用仓库自动入口 beginConnection。
     * 经真实 Service 生命周期（onCreate→onBluetoothStateChanged）后，驱动抽出的守卫函数
     * autoBeginConnectionIfAllowed（与 onStartCommand 同逻辑；完整 onStartCommand 调用链另需单独验证）。
     *
     * 注意：本测试「先 prepareConnection 再令恢复读取失败」是人为构造的交错状态，仅作守卫敏感性测试，
     * 不证明真实冷启动一定按此顺序发生。
     *
     * 变异验证（不在生产代码留缝）：临时移除守卫的 `&& !repository.pairingVerificationRestoreFailed`
     * 后，同一测试应变红（beginConnectionCalls 由 0 变 1），恢复后重新变绿。证明该测试确实在守护
     * Service 守卫，而非被仓库层顺带挡掉。生产守卫从不削弱——变异仅在临时副本上跑。
     */
    @Test
    fun evidenceB_serviceBlocksAutoConnectOnRestoreFailure() {
        app.lastDeviceStore.clear() // 确保 restoreRememberedDeviceIfAllowed 为空操作
        val transport = IsoFakeAncsTransport()
        val store = FailingReadStore()
        val repo = SpyConnectionRepository(transport, store)
        // 先正常准备连接目标（状态→Connecting、地址=iphone，此时读失败标志尚为 false）：
        // 这样一旦移除 Service 守卫，beginConnection 会真正走到 connectNow 并发起 GATT（可观察自动连接）。
        repo.prepareConnection(iphone)
        // 模拟"开机/重建时读线索失败"：恢复抛异常 → 标志置位、返回 0；置标不改状态（仍 Connecting）。
        val restored = repo.restorePairingVerificationClues()
        assertEquals(0, restored)
        assertTrue("restore failure must be observable", repo.pairingVerificationRestoreFailed)
        app.injectedConnectionRepository = repo
        val svc = startRealServiceWith(repo)
        // 自动启动路径：userInitiated=false（与 onStartCommand 在无 EXTRA_USER_INITIATED 时一致）。
        svc.autoBeginConnectionIfAllowed(userInitiated = false)
        assertEquals(
            "Service guard must prevent invoking repository.beginConnection on restore failure (auto path)",
            0,
            repo.beginConnectionCalls,
        )
        assertEquals(0, transport.connectAddresses.count { it == iphone })
        logEvidence(
            "B",
            "svcGuardRetained beginConnectionCalls=${repo.beginConnectionCalls} " +
                "blindConnects=${transport.connectAddresses.count { it == iphone }}",
        )
    }

    /**
     * 对照：正常读取成功（恢复标志为 false）时，守卫不得误伤自动连接——
     * 抽出的守卫函数应正常调用 beginConnection 并发起 GATT。证明该守卫只拦"读失败"这一条路径。
     */
    @Test
    fun evidenceB_serviceAllowsAutoConnectOnRestoreSuccess() {
        app.lastDeviceStore.clear()
        val transport = IsoFakeAncsTransport()
        val store = realStore(app, "svc_ctrl_store")
        val repo = buildRepo(transport, store)
        assertEquals(0, repo.restorePairingVerificationClues()) // 读空表成功，标志保持 false
        assertFalse("restore success must leave flag clear", repo.pairingVerificationRestoreFailed)
        repo.prepareConnection(iphone) // 正常路径：状态进入 Connecting，目标已知
        app.injectedConnectionRepository = repo
        val svc = startRealServiceWith(repo)
        // 自动启动路径：userInitiated=false。守卫对"读成功（标志 false）"须与失败路径表现相反：放行自动连接。
        svc.autoBeginConnectionIfAllowed(userInitiated = false)
        assertTrue(
            "Service guard must NOT block normal auto-connect when restore succeeded",
            transport.connectAddresses.count { it == iphone } >= 1,
        )
        logEvidence(
            "B",
            "svcControl blindConnects=${transport.connectAddresses.count { it == iphone }}",
        )
    }

    /**
     * 规则①（配对安全守卫，用户主动路径）：恢复失败标志为 true 时，即便 userInitiated=true，
     * 守卫也必须拦下 beginConnection——证明 userInitiated 标记【不能】绕过配对安全守卫。
     * 与 evidenceB_serviceBlocksAutoConnectOnRestoreFailure（自动路径）分开测，两条路径都须被同一守卫拦住。
     */
    @Test
    fun evidenceB_safetyGuardBlocksUserInitiatedToo() {
        app.lastDeviceStore.clear()
        val transport = IsoFakeAncsTransport()
        val repo = SpyConnectionRepository(transport, FailingReadStore())
        repo.prepareConnection(iphone)
        repo.restorePairingVerificationClues() // 抛异常 → flag=true
        assertTrue(repo.pairingVerificationRestoreFailed)
        app.injectedConnectionRepository = repo
        val svc = startRealServiceWith(repo)
        // 用户主动路径：userInitiated=true。安全守卫仍须拦下。
        svc.autoBeginConnectionIfAllowed(userInitiated = true)
        assertEquals(
            "userInitiated flag must NOT bypass the pairing-safety guard (restore failure)",
            0,
            repo.beginConnectionCalls,
        )
        assertEquals(0, transport.connectAddresses.count { it == iphone })
        logEvidence(
            "B",
            "safetyGuardBlocksUserInitiatedToo beginConnectionCalls=${repo.beginConnectionCalls}",
        )
    }

    /**
     * 回归修复点：userInitiated 标记必须原样透传到 beginConnection（此前抽取守卫时硬编码为 false，
     * 导致用户主动连接被误判为自动连接并触发未决解绑拦截）。本测试直接验证透传。
     */
    @Test
    fun evidenceB_userInitiatedFlagPropagated() {
        app.lastDeviceStore.clear()
        // 用户主动路径：守卫放行条件下透传 true。
        val transportT = IsoFakeAncsTransport()
        val repoT = SpyConnectionRepository(transportT, realStore(app, "svc_flag_true"))
        repoT.prepareConnection(iphone)
        repoT.restorePairingVerificationClues() // flag=false
        app.injectedConnectionRepository = repoT
        val svcT = startRealServiceWith(repoT)
        svcT.autoBeginConnectionIfAllowed(userInitiated = true)
        assertEquals(true, repoT.lastBeginUserInitiated)
        // 自动路径：透传 false。
        val transportF = IsoFakeAncsTransport()
        val repoF = SpyConnectionRepository(transportF, realStore(app, "svc_flag_false"))
        repoF.prepareConnection(iphone)
        repoF.restorePairingVerificationClues()
        app.injectedConnectionRepository = repoF
        val svcF = startRealServiceWith(repoF)
        svcF.autoBeginConnectionIfAllowed(userInitiated = false)
        assertEquals(false, repoF.lastBeginUserInitiated)
        logEvidence(
            "B",
            "userInitiatedPropagated true=${repoT.lastBeginUserInitiated} false=${repoF.lastBeginUserInitiated}",
        )
    }

    /**
     * 规则②（未决解绑拦截，独立于规则①）：仅自动路径（userInitiated=false）被 blockAutoConnectWhilePending 拦截，
     * 用户主动路径（userInitiated=true）绕过它。本测试用挂起的未决解绑 + 守卫放行条件（flag=false、状态 Connecting）
     * 隔离这一条规则，与配对安全守卫分开验证。
     */
    @Test
    fun evidenceB_pendingUnpairInterceptionBypassedOnlyForUserInitiated() {
        app.lastDeviceStore.clear()
        // 自动路径：未决解绑拦截应拦下 connectNow（beginConnection 被调用但被拦截）。
        val transportAuto = IsoFakeAncsTransport()
        val repoAuto = SpyConnectionRepository(transportAuto, realStore(app, "svc_pending_auto"))
        repoAuto.prepareConnection(iphone) // 状态=Connecting、地址=iphone（守卫放行）
        assertTrue(repoAuto.beginBondRemoval(iphone)) // 挂起一条未决解绑
        repoAuto.restorePairingVerificationClues() // flag=false
        app.injectedConnectionRepository = repoAuto
        val svcAuto = startRealServiceWith(repoAuto)
        svcAuto.autoBeginConnectionIfAllowed(userInitiated = false)
        assertEquals(1, repoAuto.beginConnectionCalls) // 守卫放行 → beginConnection 被调用
        assertEquals(0, transportAuto.connectAddresses.count { it == iphone }) // 但被未决解绑拦截挡下

        // 用户主动路径：同条件下应绕过未决解绑拦截，真正发起 GATT。
        val transportUi = IsoFakeAncsTransport()
        val repoUi = SpyConnectionRepository(transportUi, realStore(app, "svc_pending_ui"))
        repoUi.prepareConnection(iphone)
        assertTrue(repoUi.beginBondRemoval(iphone))
        repoUi.restorePairingVerificationClues()
        app.injectedConnectionRepository = repoUi
        val svcUi = startRealServiceWith(repoUi)
        svcUi.autoBeginConnectionIfAllowed(userInitiated = true)
        assertEquals(1, repoUi.beginConnectionCalls)
        assertEquals(1, transportUi.connectAddresses.count { it == iphone }) // 绕过拦截，真正连接
        logEvidence(
            "B",
            "pendingInterception autoConnects=${transportAuto.connectAddresses.count { it == iphone }} " +
                "userInitiatedConnects=${transportUi.connectAddresses.count { it == iphone }}",
        )
    }

    // ========================================================================
    // 假存储：JVM 等价替身（真实磁盘故障无法在模拟器安全注入，用其覆盖存储失败语义）。
    // ========================================================================

    /** 读盘抛异常：覆盖「读不到 → 不得谎称责任已跨重建恢复」（重点①）。 */
    class FailingReadStore : PairingVerificationClueStore {
        override fun read(): List<PairingVerificationClue> = throw IllegalStateException("disk unavailable")
        override fun write(records: List<PairingVerificationClue>): Boolean = true
    }

    /** 写盘返回 false：覆盖「写失败只记标志、不得谎称已落盘」（与 JVM 侧同语义）。 */
    class FailingWriteStore : PairingVerificationClueStore {
        override fun read(): List<PairingVerificationClue> = emptyList()
        override fun write(records: List<PairingVerificationClue>): Boolean = false
    }

    /**
     * 可控测试接缝：只多记一笔"仓库自动入口 beginConnection 是否被调用"及其 userInitiated 实参，
     * 其余行为完全委托真实仓库。用于验证 Service 守卫是否调用了自动入口、以及 userInitiated 是否透传，
     * 不在生产路径留任何开关。
     */
    class SpyConnectionRepository(
        transport: AncsTransport,
        verificationStore: PairingVerificationClueStore?,
    ) : ConnectionRepository(
        transport = transport,
        backoff = ReconnectBackoff(),
        retryScheduler = NoOpRetryScheduler(),
        verificationStore = verificationStore,
    ) {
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
}
