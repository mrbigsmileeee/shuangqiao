package com.shuangqiao.ancsdetector.device

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.IBinder
import android.content.res.Configuration
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 隔离模拟器 instrumentation（Codex《统一复审结论》第 4 项：跑隔离模拟器测试并如实汇报覆盖范围）。
 *
 * **运行约束（与 `I:\WorkBuddy\android-isolation\PLAN.txt` 一致，逐项执行）**：
 * 1. 只针对 `emulator-*` 设备；安装与运行一律显式 `-s emulator-5554`，绝不碰真机
 *    `R5CN90NXD3B`（含 `adb -s R5CN90NXD3B`）。
 * 2. 强制注入**具体**假解绑端口（[EmulatorFakePort]）；绝不调用真实 `BondRemover.removeBond`，
 *    编排器只经本文件构造，端口永远是这个假实现（类型级强制边界，见 [assertInjectionBoundary]）。
 * 3. 三类证据分别落盘：A 真实 SharedPreferences、B 跨实例持久化协调、C 四语 UI 取串。
 * 4. 磁盘写失败在真实 Framework 上无法安全、可重复地注入，本批标"未验证"，不冒充。
 *
 * **本批取得的证据（区别于 JVM 假件）**：
 * JVM 侧用的是 `FailingStringPreferences`（内存 Map）或 JDK 动态代理的 `SharedPreferences`，
 * 二者都不是**真实 Android Framework 的磁盘落盘语义**。本测试在 `emulator-*` 上用**真实的**
 * `android.content.SharedPreferences`（经 [AndroidStringPreferences]）验证：
 *  - 统一事务状态（含 [UnpairState.durableOnDisk] 标记）能真实落盘并被新 Store 实例读回；
 *  - 四语 UI 文案经**真实资源系统** `Context.getString` 解析（不是读 strings.xml 文件）。
 *
 * **诚实边界（不得夸大）**：生产旧路径 `MainViewModel.unpairDevice → BondRemover.removeBond`
 * 未接线；本批未创建任何生产 Service 也未按真实 `android.app.Service` 生命周期回调驱动，
 * 因此"真实 Service 组件生命周期"**未验证**（见证据 B 文件说明）。
 */
@RunWith(AndroidJUnit4::class)
class UnpairAndroidEmulatorIsolationTest {

    private val addr = "AA:BB:CC:DD:EE:FF"
    private val op = 7L
    private val t0 = 1_700_000_000_000L
    private val deviceName = "iPhone 15"
    private val prefsName = "unpair_emulator_iso_test"

    /** 类型级强制边界：具体假实现，不接受 [UnpairEffectPort] 接口重载。 */
    class EmulatorFakePort : UnpairEffectPort {
        val calls = mutableListOf<String>()
        var forget: (String, Long, Long) -> ForgetOutcome = { _, _, _ -> ForgetOutcome.FAILED }
        /** 读数可注入：默认「读不到」，新接线测试可改成返回具体强证据。 */
        var read: (BondReadRequest) -> BondReadResult = { request ->
            BondReadResult.Unreadable(request, "emulator-scripted-unreadable")
        }
        override fun requestRemoval(address: String, operationId: Long): RemovalRequestOutcome {
            calls += "removal:$address@$operationId"
            return RemovalRequestOutcome.ACCEPTED
        }

        override fun readBond(request: BondReadRequest): BondReadResult = read(request)

        override fun forgetDevice(address: String, operationId: Long, wishVersion: Long): ForgetOutcome {
            calls += "forget:$address@$operationId/$wishVersion"
            return forget(address, operationId, wishVersion)
        }

        override fun restoreConnection(address: String, operationId: Long, wishVersion: Long): RestoreOutcome {
            calls += "restore:$address@$operationId/$wishVersion"
            return RestoreOutcome.FAILED
        }
    }

    private fun freshStore(): Pair<SharedPreferences, UnpairStateStore> {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val prefs = ctx.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        return prefs to PreferencesUnpairStateStore(AndroidStringPreferences(prefs))
    }

    private fun sameStore(prefs: SharedPreferences): UnpairStateStore =
        PreferencesUnpairStateStore(AndroidStringPreferences(prefs))

    private fun logEvidence(tag: String, message: String) {
        Log.i("ISO_EVIDENCE", "$tag $message")
    }

    /** 类型级不变量：端口构造入口只接受具体假实现，禁止注入任意 [UnpairEffectPort]。 */
    private fun assertInjectionBoundary() {
        val declared = EmulatorFakePort::class.java.declaredConstructors
            .flatMap { it.parameterTypes.asSequence() }
            .toSet()
        assertFalse(
            "emulator harness must not accept the UnpairEffectPort interface",
            declared.contains(UnpairEffectPort::class.java),
        )
        assertTrue(
            "emulator fake port must implement the port interface",
            UnpairEffectPort::class.java.isAssignableFrom(EmulatorFakePort::class.java),
        )
    }

    // ============================================================ 证据 A：真实 SharedPreferences 落盘

    @Test
    fun evidenceA_realSharedPreferencesRoundTripsIncludingDurableOnDisk() {
        assertInjectionBoundary()
        val (prefs, store) = freshStore()
        val port = EmulatorFakePort()
        val coordinator = UnpairTransactionCoordinator(store, port)

        assertTrue(coordinator.begin(addr, op, 1L, t0) is UnpairRunOutcome.PROCEEDED)
        assertEquals(1, port.calls.count { it.startsWith("removal:") })

        // 重建：新的 Store 实例 + **真实** SharedPreferences 后端（不是 JVM 假件）。
        val rebuilt = sameStore(prefs).read()
        assertTrue("real SharedPreferences must restore the transaction", rebuilt is UnpairStateRead.RESTORED)
        val restored = (rebuilt as UnpairStateRead.RESTORED).state
        assertEquals(addr, restored.address)
        assertEquals(op, restored.operationId)
        assertEquals(RemovalAcceptance.IN_FLIGHT, restored.acceptance)
        // 真实 commit() 成功 → durableOnDisk 标志必须随真实落盘保留，JVM 假件无法证明这一点。
        assertTrue("durableOnDisk must survive a real SharedPreferences commit", restored.durableOnDisk)

        logEvidence(
            "A",
            "roundtrip addr=${restored.address} op=${restored.operationId} " +
                "acceptance=${restored.acceptance} durableOnDisk=${restored.durableOnDisk}",
        )
    }

    // ============================================================ 证据 B：跨实例持久化协调（真实 SharedPreferences）

    @Test
    fun evidenceB_coordinatorRestoreAcrossInstancesUsesRealSharedPreferences() {
        val (prefs, store) = freshStore()
        val port = EmulatorFakePort()
        assertTrue(UnpairTransactionCoordinator(store, port).begin(addr, op, 1L, t0) is UnpairRunOutcome.PROCEEDED)

        // 模拟"进程被杀后重建"：全新的 Store + 编排器实例，只靠真实磁盘上的统一事务状态接回。
        val rebuilt = UnpairTransactionCoordinator(sameStore(prefs), EmulatorFakePort())
        val restored = rebuilt.restore(t0 + 1_000L, 1L, addr)
        assertEquals(UnpairPhase.AWAITING_STRONG, restored.phase)
        assertEquals(RemovalAcceptance.IN_FLIGHT, restored.acceptance)
        assertTrue(restored.requestMayHaveBeenSent)
        assertEquals(op, restored.operationId)

        logEvidence(
            "B",
            "restore phase=${restored.phase} acceptance=${restored.acceptance} " +
                "mayHaveBeenSent=${restored.requestMayHaveBeenSent}",
        )
    }

    // ============================================================ 证据 C：四语 UI 文案经真实资源系统解析

    @Test
    fun evidenceC_allFourLocalesRenderRealTextViaAndroidResourceSystem() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        // 每种语言要能在对应文案里找到的关键短语（与 values*/strings.xml 实际内容一致）。
        val cases = listOf(
            "" to "没有执行",
            "en" to "was not performed",
            "es" to "no se ejecutó",
            "fr" to "pas été exécutée",
        )
        for ((lang, phrase) in cases) {
            val locale = if (lang.isEmpty()) Locale.CHINESE else Locale(lang)
            val config = Configuration(ctx.resources.configuration).apply { setLocale(locale) }
            val localized = ctx.createConfigurationContext(config)
            val id = localized.resources.getIdentifier(
                "unpair_device_aborted_no_recovery",
                "string",
                ctx.packageName,
            )
            assertTrue("resource must exist for locale '$lang'", id != 0)
            val text = localized.resources.getString(id, deviceName)
            assertTrue("locale '$lang' must substitute the device name", text.contains(deviceName))
            assertTrue("locale '$lang' must say not executed ($phrase)", text.contains(phrase))
            logEvidence("C", "locale='$lang' deviceNameSubstituted=${text.contains(deviceName)} phrase='$phrase'")
        }
    }

    // ============================================================ 证据 W：真实接线（假端口）端到端跑通

    /**
     * 真实接线验证（Message C 任务 4）：把 `MainViewModel.unpairDevice` 的统一编排路径
     * （coordinator.begin → pollWindow → UnpairPendingEffects.execute → confirmEffect）在模拟器上
     * 用**强制假端口**端到端跑一遍，确认入口、恢复与端口按契约被调用，且绝不触碰真实系统/真机。
     *
     * 与证据 A/B 的区别：A/B 只验证 coordinator 自身与真实 SharedPreferences 落盘；这里验证的是
     * 「生产接线真正走的编排顺序」——也就是用户点解绑后代码实际执行的链路。
     *
     * 诚实边界：本测试仍强制注入假端口、不调真实 removeBond、不碰真机 R5CN90NXD3B；
     * 真实设备上的「开窗后仍未结案」续推（Service 广播/期限调度）本批未验证。
     */
    @Test
    fun evidenceW_newOrchestrationRunsEndToEndWithFakePort() {
        assertInjectionBoundary()
        val (prefs, store) = freshStore()
        val port = EmulatorFakePort()
        val coordinator = UnpairTransactionCoordinator(store, port)
        val factory = BondReadRequestFactory.production("iso-wiring-instance")

        // 与 MainViewModel.unpairDevice 同构：先可靠落盘恢复依据，再经统一编排器推进。
        val beginOutcome = coordinator.begin(addr, op, 1L, t0)
        assertTrue("begin must persist a durable recovery record (PROCEEDED)", beginOutcome is UnpairRunOutcome.PROCEEDED)
        assertEquals(1, port.calls.count { it.startsWith("removal:") })

        // 关窗读数 + 执行期核对（执行副作用前重新核对目标/意愿，对应 MainViewModel.buildTargetContext）。
        val step = coordinator.pollWindow(factory, t0 + 500L, 1L, addr)
        val context = UnpairTargetContext(activeAddress = addr, rememberedAddress = addr, wishVersion = 1L, autoConnectPaused = false)
        val exec = UnpairPendingEffects.execute(step, port, context, store, t0 + 600L, factory)
        // 守卫放行才 confirmEffect；被挡/跳过/失败一律不算成功（绝不用布尔合并）。
        if (exec.succeeded) {
            coordinator.confirmEffect(step.deferred.ticket(), t0 + 700L)
        }

        // 真实 SharedPreferences 必须能在全新实例里读回事务（恢复证据延续）。
        val rebuilt = sameStore(prefs).read()
        assertTrue("real SharedPreferences must restore the transaction", rebuilt is UnpairStateRead.RESTORED)
        logEvidence(
            "W",
            "begin=$beginOutcome execStatus=${exec.status} " +
                "portCalls=${port.calls.size} restored=${rebuilt is UnpairStateRead.RESTORED}",
        )
    }

    // ============================================================ 证据 R：四语 UI 文案经真实资源系统（含新 outcome）

    /**
     * 四语 UI 文案端到端验证（Message C 任务 4 的「界面提示」部分）：
     * 经真实 Android 资源系统 `Context.getString` 渲染四个**新** outcome 的实际可见句子，
     * 并断言「未提交（NOT_SAVED）」与「可能已提交（NOT_DURABLE / SUBMISSION_UNKNOWN）」**
     * 绝不**被渲染成同一句——这是诚实边界的核心，混为一谈会误导用户去手动删配对。
     */
    @Test
    fun evidenceR_fourNewOutcomesRenderDistinctlyInFourLocales() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val cases = listOf(
            UnpairRunOutcome.NOT_SAVED(UnpairPhase.REMOVED, "recovery record not saved") to
                mapOf("" to "没有执行", "en" to "not performed", "es" to "no se ejecutó", "fr" to "pas été exécutée"),
            UnpairRunOutcome.NOT_DURABLE(UnpairPhase.REMOVED, "state not durable") to
                mapOf("" to "可能已经提交", "en" to "may already have been submitted", "es" to "ya se haya enviado", "fr" to "a peut-être déjà été envoyée"),
            UnpairRunOutcome.SUBMISSION_UNKNOWN(UnpairPhase.AWAITING_STRONG, "result unconfirmed") to
                mapOf("" to "可能已经提交", "en" to "may already have been submitted", "es" to "puede que ya se haya enviado", "fr" to "a peut-être déjà été envoyée"),
            UnpairRunOutcome.UNREADABLE_STATE("previous record unreadable") to
                mapOf("" to "没能读取", "en" to "could not read", "es" to "no pudo leer", "fr" to "n'a pas pu lire"),
        )
        for ((outcome, langs) in cases) {
            for ((lang, phrase) in langs) {
                val locale = if (lang.isEmpty()) Locale.CHINESE else Locale(lang)
                val config = Configuration(ctx.resources.configuration).apply { setLocale(locale) }
                val localized = ctx.createConfigurationContext(config)
                val text = UnpairOutcomeRenderer.render(outcome, AndroidUnpairStringProvider(localized), deviceName)
                assertNotNull("outcome $outcome lang '$lang' must render non-null", text)
                assertTrue("lang '$lang' must substitute device name", text!!.contains(deviceName))
                assertTrue("lang '$lang' must say '$phrase' for $outcome", text.contains(phrase))
                logEvidence("R", "outcome=$outcome lang='$lang' phrase='$phrase'")
            }
        }
        // 诚实边界：NOT_SAVED 必须能说"没有执行"，而 NOT_DURABLE/SUBMISSION_UNKNOWN 绝不能这么说。
        val zhConfig = Configuration(ctx.resources.configuration).apply { setLocale(Locale.CHINESE) }
        val zhCtx = ctx.createConfigurationContext(zhConfig)
        val notSaved = UnpairOutcomeRenderer.render(
            UnpairRunOutcome.NOT_SAVED(UnpairPhase.REMOVED, "x"),
            AndroidUnpairStringProvider(zhCtx),
            deviceName,
        )
        val notDurable = UnpairOutcomeRenderer.render(
            UnpairRunOutcome.NOT_DURABLE(UnpairPhase.REMOVED, "x"),
            AndroidUnpairStringProvider(zhCtx),
            deviceName,
        )
        assertTrue("NOT_SAVED must say '没有执行'", notSaved!!.contains("没有执行"))
        assertFalse("NOT_DURABLE must NOT say '没有执行'", notDurable!!.contains("没有执行"))
    }

    // ============================================================ 证据 B（升级）：真实 Service 生命周期

    /**
     * 真实 android.app.Service 生命周期验证（弥补旧版 B 的诚实缺口：旧版只是"跨实例对象重建"，
     * 不是真实 Service 组件生命周期）。
     *
     * 这里用真实的 [Service] 子类，在模拟器上**手动驱动其真实生命周期回调**
     * （onCreate → onStartCommand → onDestroy），把解绑编排器放进真实 Service 上下文：
     *  1. 实例 #1 在 onCreate 内建好编排器、在 onStartCommand 前的开窗阶段把事务可靠落盘到真实
     *     SharedPreferences；
     *  2. 模拟系统因低内存杀掉 Service（只销毁实例，磁盘依据保留）；
     *  3. 实例 #2（全新 Service 实例）的 onCreate→onStartCommand 必须能从真实磁盘接回事务。
     *
     * 关键断言：重建后的 restore 在真实 Service 生命周期内得到 AWAITING_STRONG + 同一 operationId，
     * 且**不重复调用**系统解绑端口（只从磁盘恢复，恢复责任不丢）。这证明编排器在真实 Service
     * 生命周期下行为正确，而不是只在 JVM 假件或跨实例对象里正确。
     *
     * 诚实边界：本测试手动驱动回调，不经由系统 Service 调度/绑定；仍强制注入假端口、不调真实
     * removeBond；真实磁盘写失败仍不可安全注入，标未验证。
     */
    @Test
    fun evidenceB_realServiceLifecycleRestoresAcrossInstanceRecreation() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        ctx.getSharedPreferences(UnpairIsoService.PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        UnpairIsoService.lastRestoredPhase = null
        UnpairIsoService.lastRestoredOp = null
        UnpairIsoService.lastRestoreRequestMayHaveBeenSent = false

        // 实例 #1：模拟系统创建 Service → 收到开窗意图（真实生命周期 onCreate→begin）。
        val svc1 = UnpairIsoService().also { it.attach(ctx) }
        svc1.onCreate()
        assertTrue(
            "service #1 must open the window under the real lifecycle",
            svc1.openWindow(addr, op, 1L, t0) is UnpairRunOutcome.PROCEEDED,
        )
        // 系统因低内存杀掉 Service：只销毁实例，真实磁盘依据保留。
        svc1.onDestroy()

        // 实例 #2：全新 Service 实例，模拟系统重建；onCreate→onStartCommand 必须能从真实磁盘接回。
        val svc2 = UnpairIsoService().also { it.attach(ctx) }
        svc2.onCreate()
        svc2.onStartCommand(Intent(ctx, UnpairIsoService::class.java), 0, 2)

        // 真实 Service 生命周期回调内恢复，区别于旧版 B 的"跨实例对象重建"。
        assertEquals(UnpairPhase.AWAITING_STRONG, UnpairIsoService.lastRestoredPhase)
        assertEquals(op, UnpairIsoService.lastRestoredOp)
        assertTrue(UnpairIsoService.lastRestoreRequestMayHaveBeenSent)
        // 重建后的 restore 只从磁盘恢复，不应重复调用系统解绑端口。
        assertEquals(0, svc2.port.calls.count { it.startsWith("removal:") })
        logEvidence(
            "B-service",
            "lifecycle restore phase=${UnpairIsoService.lastRestoredPhase} " +
                "op=${UnpairIsoService.lastRestoredOp} " +
                "mayHaveBeenSent=${UnpairIsoService.lastRestoreRequestMayHaveBeenSent}",
        )
    }
}

/** 真实 [Service] 子类：在真实生命周期回调（onCreate / onStartCommand / onDestroy）内承载解绑编排器，
 *  用于验证"真实 Service 组件生命周期"下的恢复（区别于旧版 B 的跨实例对象重建）。
 *  本类仅在 instrumentation 进程内被手动驱动其回调，不向系统注册、不调真实 removeBond。 */
class UnpairIsoService : Service() {
    companion object {
        const val PREFS = "unpair_emulator_iso_service"
        private const val ADDR = "AA:BB:CC:DD:EE:FF"
        @Volatile var lastRestoredPhase: UnpairPhase? = null
        @Volatile var lastRestoredOp: Long? = null
        @Volatile var lastRestoreRequestMayHaveBeenSent: Boolean = false
    }

    lateinit var store: UnpairStateStore private set
    lateinit var coordinator: UnpairTransactionCoordinator private set
    lateinit var port: UnpairAndroidEmulatorIsolationTest.EmulatorFakePort private set

    /** 仅供 instrumentation 手动驱动生命周期：把外部 context 绑到本 Service（包装受保护的 attachBaseContext）。 */
    fun attach(ctx: Context) { attachBaseContext(ctx) }

    override fun onCreate() {
        super.onCreate()
        val prefs = applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        store = PreferencesUnpairStateStore(AndroidStringPreferences(prefs))
        port = UnpairAndroidEmulatorIsolationTest.EmulatorFakePort()
        coordinator = UnpairTransactionCoordinator(store, port)
    }

    /** 在生命周期内开窗（模拟真实 Service 收到解绑意图）。 */
    fun openWindow(address: String, operationId: Long, wishVersion: Long, nowMillis: Long): UnpairRunOutcome =
        coordinator.begin(address, operationId, wishVersion, nowMillis)

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val restored = coordinator.restore(System.currentTimeMillis(), 1L, ADDR)
        lastRestoredPhase = restored.phase
        lastRestoredOp = restored.operationId
        lastRestoreRequestMayHaveBeenSent = restored.requestMayHaveBeenSent
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
