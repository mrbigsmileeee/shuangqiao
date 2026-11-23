package com.shuangqiao.ancsdetector.device

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * v9 集成批·隔离环境 Android 集成契约（用户 2026-11-10 批准的整批）。
 *
 * 本批一次性验收两处接线边界 + 四项批准范围：
 * - 边界 1：真实 Store + 统一模型 + 编排顺序一起测；请求被接受后窗口内重建，恢复仍视为
 *   "可能处理中"，仍配对的瞬时读数不许当事务结束。
 * - 边界 2：端口调用异常保留"可能已提交"，四态不许合并成布尔，假端口注入调用前/提交后异常。
 * - 范围 1：用**真实** `android.content.SharedPreferences` 框架接口的隔离假件驱动
 *   **真实生产类** `AndroidStringPreferences`，验证编码／写入结果／重建读取。
 * - 范围 2：Service 创建／销毁／重建时的**状态协调编排契约**。
 * - 范围 3：四语言**实际渲染文案**（从真实 strings.xml 解析 + 设备名占位替换），不是资源名字符串测试。
 * - 范围 4：明确验证测试配置不可能走到旧的真实 `BondRemover` 路径。
 *
 * **证据边界（按用户口径写准，不得外推）**：
 * 本批没有引入 Robolectric、没有 androidTest、没有设备、没有改构建配置。
 * 所以 Framework 的 `SharedPreferencesImpl` 磁盘落盘语义（尤其"写失败后内存与磁盘是否都保留
 * 旧值"）、真实 `android.app.Service` 组件生命周期回调、以及生产 UI 的 `Context.getString`
 * 取串，本批**一概没有验证**，须单独记录。隔离假件把"写失败"定义为不覆盖内存旧值，
 * 这只是假件的确定性，不是 Android 的事实。
 * 边界不变：不调用真实 `removeBond`、不安装到现有手机、不清数据、不删除配对、不接线生产链路。
 */
class UnpairAndroidIsolationBatchTest {
    private val addr = "AA:BB:CC:DD:EE:FF"
    private val other = "11:22:33:44:55:66"
    private val op = 7L
    private val t0 = 1_700_000_000_000L
    private val deviceName = "iPhone 15"

    // ================================================================ 边界 1：统一状态机事务 + 编排顺序

    @Test
    fun `the unified transaction persists the full window state and operation identity`() {
        val backend = FailingStringPreferences()
        val store = PreferencesUnpairStateStore(backend)
        val coordinator = UnpairTransactionCoordinator(store, FakeUnpairEffectPort())

        val opened = UnpairState(
            phase = UnpairPhase.WINDOW_OPEN,
            address = addr,
            operationId = op,
            requestWishVersion = 3L,
            openedAtMillis = t0,
            acceptance = RemovalAcceptance.IN_FLIGHT,
            debt = true,
            debtWishVersion = 3L,
            awaitingSinceMillis = t0 + 500L,
            strongReads = 2,
            nextCheckAtMillis = t0 + 60_000L,
            windowChecks = 1,
            deferred = DeferredEffect(
                effect = PendingEffect.RESTORE_DEBT,
                operationId = op,
                address = addr,
                wishVersion = 3L,
                guard = EffectGuard.TARGET_STILL_CURRENT,
            ),
        )
        assertTrue(store.write(opened))

        // 重建读取：新 Store 实例，逐字段比对，证明保存的不是旧式"地址+欠账+SETTLED"。
        val restored = PreferencesUnpairStateStore(backend).read()
        assertTrue(restored is UnpairStateRead.RESTORED)
        assertEquals(opened, restored.stateOrNull)
        val roundTripped = restored.stateOrNull!!
        assertEquals(RemovalAcceptance.IN_FLIGHT, roundTripped.acceptance)
        assertEquals(op, roundTripped.operationId)
        assertEquals(t0, roundTripped.openedAtMillis)
        assertEquals(PendingEffect.RESTORE_DEBT, roundTripped.deferred.effect)
        assertEquals(EffectGuard.TARGET_STILL_CURRENT, roundTripped.deferred.guard)
    }

    @Test
    fun `an old unversioned record still decodes with defaults instead of being lost`() {
        val backend = FailingStringPreferences()
        // 升级前没有 u1 版本前缀、字段也更少的格式：不能整体丢弃。
        backend.seed("unpair_transaction_state", "WINDOW_OPEN|$addr|$op|1|$t0|NOT_SENT")

        val restored = PreferencesUnpairStateStore(backend).read()

        assertTrue(restored is UnpairStateRead.RESTORED)
        assertTrue((restored as UnpairStateRead.RESTORED).migratedFromLegacy)
        val migrated = restored.stateOrNull!!
        assertEquals(UnpairPhase.WINDOW_OPEN, migrated.phase)
        assertEquals(addr, migrated.address)
        assertEquals(op, migrated.operationId)
        assertEquals(t0, migrated.openedAtMillis)
        assertEquals(RemovalAcceptance.NOT_SENT, migrated.acceptance)
        assertEquals(0L, migrated.strongReads.toLong())
    }

    @Test
    fun `a failed or throwing transaction write is visible and keeps the previous state`() {
        val backend = FailingStringPreferences()
        val store = PreferencesUnpairStateStore(backend)
        val first = UnpairState(phase = UnpairPhase.WINDOW_OPEN, address = addr, operationId = op)
        assertTrue(store.write(first))
        val rawBefore = backend.raw("unpair_transaction_state")

        backend.failBlockingWrite = true
        assertFalse(store.write(first.copy(phase = UnpairPhase.REMOVED)))
        assertEquals(rawBefore, backend.raw("unpair_transaction_state"))
        assertEquals(UnpairPhase.WINDOW_OPEN, store.read().stateOrNull!!.phase)

        backend.failBlockingWrite = false
        backend.throwOnBlockingWrite = IllegalStateException("disk gone")
        try {
            store.write(first.copy(phase = UnpairPhase.REMOVED))
            fail("the real store must not swallow a write exception")
        } catch (expected: IllegalStateException) {
            assertEquals("disk gone", expected.message)
        }
        assertEquals(rawBefore, backend.raw("unpair_transaction_state"))
    }

    @Test
    fun `the orchestration writes the recovery basis before calling the port`() {
        val log = mutableListOf<String>()
        val delegate = PreferencesUnpairStateStore(FailingStringPreferences())
        val store = object : UnpairStateStore {
            override fun read(): UnpairStateRead = delegate.read()
            override fun <T> serialized(block: () -> T): T = delegate.serialized(block)
            override fun write(state: UnpairState): Boolean {
                log += "store.write:${state.phase.name}:${state.acceptance.name}"
                return delegate.write(state)
            }

            override fun clear(): Boolean = delegate.clear()
        }
        val port = FakeUnpairEffectPort()
        port.removal = { _, _ ->
            log += "port.requestRemoval"
            RemovalRequestOutcome.ACCEPTED
        }

        val outcome = UnpairTransactionCoordinator(store, port).begin(addr, op, 1L, t0)

        assertTrue(outcome is UnpairRunOutcome.PROCEEDED)
        // writeDurably 每次落盘都先写 durableOnDisk=false 再覆盖成 true：
        // begin 的开窗写 + 请求结果写各两次，端口调用夹在中间。
        assertEquals(
            listOf(
                "store.write:WINDOW_OPEN:NOT_SENT",
                "store.write:WINDOW_OPEN:NOT_SENT",
                "port.requestRemoval",
                "store.write:WINDOW_OPEN:IN_FLIGHT",
                "store.write:WINDOW_OPEN:IN_FLIGHT",
            ),
            log,
        )
    }

    @Test
    fun `an accepted request rebuilt mid window stays possibly in flight and a bonded reading cannot settle it`() {
        // 真实 Store + 统一模型 + 编排顺序一起测（Codex 边界 1 的核心要求）。
        val backend = FailingStringPreferences()
        val store = PreferencesUnpairStateStore(backend)
        val port = FakeUnpairEffectPort()
        port.removal = { _, _ -> RemovalRequestOutcome.ACCEPTED }

        val firstProcess = UnpairTransactionCoordinator(store, port)
        assertTrue(firstProcess.begin(addr, op, 1L, t0) is UnpairRunOutcome.PROCEEDED)
        assertEquals(UnpairPhase.WINDOW_OPEN, firstProcess.state.phase)
        assertEquals(RemovalAcceptance.IN_FLIGHT, firstProcess.state.acceptance)
        assertTrue(firstProcess.state.requestMayHaveBeenSent)
        assertEquals(1, port.removals())

        // 进程在窗口内被杀：新实例 + 新 Store 实例，只有磁盘上的统一事务状态。
        val secondProcess = UnpairTransactionCoordinator(
            PreferencesUnpairStateStore(backend),
            FakeUnpairEffectPort(),
        )
        val restored = secondProcess.restore(t0 + 1_000L, 1L, addr)
        assertEquals(UnpairPhase.AWAITING_STRONG, restored.phase)
        assertEquals(RemovalAcceptance.IN_FLIGHT, restored.acceptance)
        assertTrue(restored.requestMayHaveBeenSent)
        assertEquals(op, restored.operationId)
        assertEquals(t0, restored.openedAtMillis)

        // 瞬时"仍配对"读数：IN_FLIGHT 下不许当作"解绑已经失败/结束"。
        val stillBonded = BondReading(
            evidence = BondEvidence.BONDED_CONFIRMED,
            address = addr,
            operationId = op,
            wishVersion = 1L,
            sampledAtMillis = t0 + 2_000L,
        )
        val transition = secondProcess.feed(stillBonded, t0 + 2_000L, 1L, addr)

        assertFalse(transition.refused)
        assertEquals(UnpairPhase.AWAITING_STRONG, secondProcess.state.phase)
        assertEquals(RemovalAcceptance.IN_FLIGHT, secondProcess.state.acceptance)
        assertTrue(secondProcess.state.deferred.isEmpty)
        assertFalse(transition.executableActions.contains(UnpairAction.CHECK_EFFECT_GUARD))
        assertTrue(transition.reason.contains("still in flight"))
    }

    @Test
    fun `a none confirmed reading after rebuild can settle, proving the guard is not simply frozen`() {
        val backend = FailingStringPreferences()
        val store = PreferencesUnpairStateStore(backend)
        val port = FakeUnpairEffectPort()
        port.removal = { _, _ -> RemovalRequestOutcome.ACCEPTED }
        assertTrue(UnpairTransactionCoordinator(store, port).begin(addr, op, 1L, t0) is UnpairRunOutcome.PROCEEDED)

        val rebuilt = UnpairTransactionCoordinator(
            PreferencesUnpairStateStore(backend),
            FakeUnpairEffectPort(),
        )
        rebuilt.restore(t0 + 1_000L, 1L, addr)
        val removed = BondReading(
            evidence = BondEvidence.NONE_CONFIRMED,
            address = addr,
            operationId = op,
            wishVersion = 1L,
            sampledAtMillis = t0 + 2_000L,
        )

        val transition = rebuilt.feed(removed, t0 + 2_000L, 1L, addr)

        assertEquals(UnpairPhase.REMOVED, rebuilt.state.phase)
        assertEquals(PendingEffect.FORGET_DEVICE, rebuilt.state.deferred.effect)
        assertTrue(transition.executableActions.contains(UnpairAction.CHECK_EFFECT_GUARD))
    }

    // ================================================================ 边界 2：端口四态 + 异常注入

    @Test
    fun `the four request states are not collapsed into a boolean`() {
        val states = listOf(
            RemovalRequestOutcome.NOT_CALLED,
            RemovalRequestOutcome.REJECTED,
            RemovalRequestOutcome.ACCEPTED,
            RemovalRequestOutcome.UNKNOWN,
        )
        val results = states.map { outcome ->
            val backend = FailingStringPreferences()
            val store = PreferencesUnpairStateStore(backend)
            val port = FakeUnpairEffectPort()
            port.removal = { _, _ -> outcome }
            val coordinator = UnpairTransactionCoordinator(store, port)
            val run = coordinator.begin(addr, op, 1L, t0)
            Triple(outcome, run, coordinator.lastRequestOutcome)
        }

        assertEquals(states, results.map { it.third })
        assertTrue(results[0].second is UnpairRunOutcome.NOT_SUBMITTED)
        // 复审 184851：REJECTED（系统明确拒绝、配对完好）必须与 ACCEPTED 分开，
        // 不能都映射成 PROCEEDED 让用户误以为"已提交删除请求"。
        assertTrue(results[1].second is UnpairRunOutcome.SYSTEM_REJECTED)
        assertTrue(results[2].second is UnpairRunOutcome.PROCEEDED)
        assertTrue(results[3].second is UnpairRunOutcome.SUBMISSION_UNKNOWN)
    }

    @Test
    fun `an exception before the system call is reported as not called`() {
        val backend = FailingStringPreferences()
        val store = PreferencesUnpairStateStore(backend)
        val port = FakeUnpairEffectPort()
        port.removalError = RemovalSubmissionException(
            RemovalRequestOutcome.NOT_CALLED,
            "precondition failed before reaching the system",
        )

        val outcome = UnpairTransactionCoordinator(store, port).begin(addr, op, 1L, t0)

        assertTrue(outcome is UnpairRunOutcome.NOT_SUBMITTED)
        assertEquals(UnpairOutcomeMessage.NOT_SUBMITTED, outcome.message())
        assertEquals(1, port.removals())
    }

    @Test
    fun `an exception after a possible submission keeps the recovery basis and never claims not executed`() {
        val backend = FailingStringPreferences()
        val store = PreferencesUnpairStateStore(backend)
        val port = FakeUnpairEffectPort()
        port.removalError = RemovalSubmissionException(
            RemovalRequestOutcome.UNKNOWN,
            "system call returned by throwing",
        )

        val coordinator = UnpairTransactionCoordinator(store, port)
        val outcome = coordinator.begin(addr, op, 1L, t0)

        assertTrue(outcome is UnpairRunOutcome.SUBMISSION_UNKNOWN)
        assertEquals(UnpairOutcomeMessage.SUBMISSION_UNKNOWN, outcome.message())
        assertNotEquals(UnpairOutcomeMessage.ABORTED_NO_RECOVERY, outcome.message())
        assertEquals(RemovalRequestOutcome.UNKNOWN, coordinator.lastRequestOutcome)
        assertEquals(1, port.removals())
        // 恢复依据必须还在，且已标成"可能已提交"。
        val persisted = store.read().stateOrNull
        assertNotNull(persisted)
        assertEquals(RemovalAcceptance.IN_FLIGHT, persisted!!.acceptance)
        assertTrue(persisted.requestMayHaveBeenSent)
    }

    @Test
    fun `an unclassified port exception is conservatively treated as possibly submitted`() {
        val port = FakeUnpairEffectPort()
        port.removalError = IllegalStateException("opaque vendor failure")
        val coordinator = UnpairTransactionCoordinator(
            PreferencesUnpairStateStore(FailingStringPreferences()),
            port,
        )

        val outcome = coordinator.begin(addr, op, 1L, t0)

        assertTrue(outcome is UnpairRunOutcome.SUBMISSION_UNKNOWN)
        assertEquals(RemovalRequestOutcome.UNKNOWN, coordinator.lastRequestOutcome)
    }

    @Test
    fun `the legacy gate also stops propagating port exceptions`() {
        val backend = FailingStringPreferences()
        val port = FakeUnpairEffectPort()
        port.removalError = RemovalSubmissionException(
            RemovalRequestOutcome.UNKNOWN,
            "submitted then failed",
        )
        val gate = RecoveryRecordGate(PreferencesPendingBondRemovalStore(backend), port)

        val outcome = gate.beginUnpair(addr, op, 1L, t0)

        assertTrue(outcome is UnpairRunOutcome.SUBMISSION_UNKNOWN)
        assertEquals(UnpairOutcomeMessage.SUBMISSION_UNKNOWN, outcome.message())
        assertEquals(RemovalRequestOutcome.UNKNOWN, gate.lastRequestOutcome)
        assertEquals(1, port.removals())
        // 旧式恢复依据也没被清掉。
        assertEquals(1, PreferencesPendingBondRemovalStore(backend).read().size)
    }

    // ================================================================ 范围 1：真实 SharedPreferences 接口契约

    @Test
    fun `the real AndroidStringPreferences writes through commit and reads back after a rebuild`() {
        val androidPrefs = IsolatedAndroidSharedPreferences()
        val store = PreferencesUnpairStateStore(AndroidStringPreferences(androidPrefs.sharedPreferences))
        val state = UnpairState(
            phase = UnpairPhase.WINDOW_OPEN,
            address = addr,
            operationId = op,
            requestWishVersion = 1L,
            openedAtMillis = t0,
            acceptance = RemovalAcceptance.IN_FLIGHT,
        )

        assertTrue(store.write(state))

        // 真实生产类走的必须是同步 commit()，不是异步 apply()。
        assertEquals(1, androidPrefs.commitCalls)
        assertEquals(0, androidPrefs.applyCalls)
        assertTrue(androidPrefs.raw("unpair_transaction_state")!!.startsWith("u1|WINDOW_OPEN|"))

        // 重建读取：新的 AndroidStringPreferences 实例 + 新的 Store 实例，指向同一框架接口后端。
        val rebuiltStore = PreferencesUnpairStateStore(
            AndroidStringPreferences(androidPrefs.sharedPreferences),
        )
        assertEquals(state, rebuiltStore.read().stateOrNull)
    }

    @Test
    fun `a commit returning false is propagated and never reaches the port`() {
        val androidPrefs = IsolatedAndroidSharedPreferences()
        androidPrefs.failCommit = true
        val store = PreferencesUnpairStateStore(AndroidStringPreferences(androidPrefs.sharedPreferences))
        val port = FakeUnpairEffectPort()

        val outcome = UnpairTransactionCoordinator(store, port).begin(addr, op, 1L, t0)

        assertTrue(outcome is UnpairRunOutcome.NOT_SAVED)
        assertEquals(0, port.removals())
        assertEquals(1, androidPrefs.commitCalls)
    }

    @Test
    fun `a commit throwing is propagated as a failed write and never reaches the port`() {
        val androidPrefs = IsolatedAndroidSharedPreferences()
        androidPrefs.throwOnCommit = IllegalStateException("disk full")
        val store = PreferencesUnpairStateStore(AndroidStringPreferences(androidPrefs.sharedPreferences))
        val port = FakeUnpairEffectPort()

        val outcome = UnpairTransactionCoordinator(store, port).begin(addr, op, 1L, t0)

        assertTrue(outcome is UnpairRunOutcome.NOT_SAVED)
        assertEquals(0, port.removals())
    }

    @Test
    fun `the two isolated fakes disagree on write failure semantics, so neither may be extrapolated to Android`() {
        // Codex 本轮明确要求单独记录：内存假后端把"写失败"定义为不覆盖旧值，
        // **不能据此推断真实 Android SharedPreferences 落盘失败后内存与磁盘一定都保留旧值**。
        // 这条测试显式证明两种隔离假件的语义本身就不同，因此都只是假件契约：
        //  - FailingStringPreferences：失败时不覆盖内存旧值；
        //  - IsolatedAndroidSharedPreferences（JDK 代理实现真实框架接口）：
        //    AndroidStringPreferences 先调 edit().putString() 再 commit()，
        //    所以 commit() 返回 false 时内存已经被改写，磁盘是否落盘未知。
        // Framework `SharedPreferencesImpl` 的真实落盘语义本批未验证，须单独记录。
        val first = UnpairState(phase = UnpairPhase.WINDOW_OPEN, address = addr, operationId = op)

        val custom = FailingStringPreferences()
        val customStore = PreferencesUnpairStateStore(custom)
        assertTrue(customStore.write(first))
        val customBefore = custom.raw("unpair_transaction_state")
        custom.failBlockingWrite = true
        assertFalse(customStore.write(first.copy(phase = UnpairPhase.REMOVED)))
        assertEquals(customBefore, custom.raw("unpair_transaction_state"))
        assertEquals(UnpairPhase.WINDOW_OPEN, customStore.read().stateOrNull!!.phase)

        val androidPrefs = IsolatedAndroidSharedPreferences()
        val androidStore = PreferencesUnpairStateStore(
            AndroidStringPreferences(androidPrefs.sharedPreferences),
        )
        assertTrue(androidStore.write(first))
        val androidBefore = androidPrefs.raw("unpair_transaction_state")
        androidPrefs.failCommit = true
        assertFalse(androidStore.write(first.copy(phase = UnpairPhase.REMOVED)))
        // 两次写入各调用一次 commit()：第一次成功、第二次返回 false。
        assertEquals(2, androidPrefs.commitCalls)
        // 但内存已在 commit() 之前被 edit().putString() 改写 —— 与自定义假件相反。
        assertNotEquals(androidBefore, androidPrefs.raw("unpair_transaction_state"))

        // 代理假件实现的确实是 Android 框架自己的接口，而不是自定义 StringPreferences。
        assertTrue(
            android.content.SharedPreferences::class.java.isAssignableFrom(
                androidPrefs.sharedPreferences.javaClass,
            ),
        )
    }

    // ================================================================ 范围 2：Service 生命周期状态协调（编排层）

    @Test
    fun `service create destroy and recreate keep the transaction coordinated without a false conclusion`() {
        // 这里验证的是 **Service 回调应调用的编排顺序与状态协调**：
        // onCreate 读回 → 事务仍可能处理中；onDestroy 丢弃内存实例；重建后再读回仍一致。
        // 纯 JVM 无法实例化 android.app.Service，真实组件生命周期未验证（见类 KDoc）。
        val backend = FailingStringPreferences()
        val port = FakeUnpairEffectPort()
        port.removal = { _, _ -> RemovalRequestOutcome.ACCEPTED }
        assertTrue(
            UnpairTransactionCoordinator(PreferencesUnpairStateStore(backend), port)
                .begin(addr, op, 1L, t0) is UnpairRunOutcome.PROCEEDED,
        )

        // onCreate #1
        val onCreate = UnpairTransactionCoordinator(
            PreferencesUnpairStateStore(backend), FakeUnpairEffectPort(),
        ).restore(t0 + 1_000L, 1L, addr)
        assertEquals(UnpairPhase.AWAITING_STRONG, onCreate.phase)
        assertEquals(RemovalAcceptance.IN_FLIGHT, onCreate.acceptance)

        // onDestroy：内存实例被丢弃，磁盘状态不受影响。
        val persistedBetweenLives = PreferencesUnpairStateStore(backend).read().stateOrNull
        assertNotNull(persistedBetweenLives)
        assertEquals(op, persistedBetweenLives!!.operationId)

        // recreate → onCreate #2：仍按统一模型接回"可能处理中"，不许误报已解绑/未执行。
        val onCreateAgain = UnpairTransactionCoordinator(
            PreferencesUnpairStateStore(backend), FakeUnpairEffectPort(),
        ).restore(t0 + 2_000L, 1L, addr)
        assertEquals(UnpairPhase.AWAITING_STRONG, onCreateAgain.phase)
        assertEquals(RemovalAcceptance.IN_FLIGHT, onCreateAgain.acceptance)
        assertTrue(onCreateAgain.requestMayHaveBeenSent)
        assertTrue(onCreateAgain.deferred.isEmpty)
    }

    // ================================================================ 范围 3：四语言实际 UI 文案渲染

    private fun localizedProvider(locale: String): UnpairStringProvider {
        val text = sourceFile("main/res/$locale/strings.xml").readText()
        return UnpairStringProvider { resourceName, name ->
            val template = Regex("""<string name="$resourceName">([\s\S]*?)</string>""")
                .find(text)?.groupValues?.get(1)
                ?: error("missing $resourceName in $locale")
            template.replace("%1\$s", name).replace("\\'", "'")
        }
    }

    private fun rendered(locale: String, outcome: UnpairRunOutcome): String? =
        UnpairOutcomeRenderer.render(outcome, localizedProvider(locale), deviceName)

    @Test
    fun `not submitted prompts are localized without a save failure claim`() {
        for (locale in listOf("values", "values-en", "values-es", "values-fr")) {
            val text = rendered(locale, UnpairRunOutcome.NOT_SUBMITTED)
            assertNotNull("$locale not-submitted prompt must be visible", text)
            assertTrue("$locale must include the device name", text!!.contains(deviceName))
            assertFalse("$locale must not expose a format placeholder", text.contains("%1\$s"))
            assertNotEquals("$locale must not reuse the storage-failure prompt",
                rendered(locale, UnpairRunOutcome.NOT_SAVED(UnpairPhase.IDLE, "test")), text)
        }
    }
    @Test
    fun `all four locales render real localized text with the device name`() {
        val notExecuted = listOf(
            "values" to "没有执行",
            "values-en" to "was not performed",
            "values-es" to "no se ejecutó",
            "values-fr" to "pas été exécutée",
        )
        val maybeSubmitted = listOf(
            "values" to "可能已经提交",
            "values-en" to "may already have been submitted",
            "values-es" to "ya se haya enviado",
            "values-fr" to "a peut-être déjà été envoyée",
        )

        for ((locale, notExecutedPhrase) in notExecuted) {
            val aborted = rendered(locale, UnpairRunOutcome.NOT_SAVED(UnpairPhase.IDLE, "d"))
            assertNotNull("$locale aborted render", aborted)
            assertTrue("$locale must substitute the device name", aborted!!.contains(deviceName))
            assertFalse("$locale must not leak the placeholder", aborted.contains("%1\$s"))
            assertTrue("$locale aborted must say not executed", aborted.contains(notExecutedPhrase))
        }

        for ((locale, maybePhrase) in maybeSubmitted) {
            val notExecutedPhrase = notExecuted.first { it.first == locale }.second
            val durable = rendered(locale, UnpairRunOutcome.NOT_DURABLE(UnpairPhase.REMOVED, "d"))
            val unknown = rendered(locale, UnpairRunOutcome.SUBMISSION_UNKNOWN(UnpairPhase.WINDOW_OPEN, "d"))

            for (text in listOf(durable, unknown)) {
                assertNotNull("$locale failure render", text)
                assertTrue("$locale must substitute the device name", text!!.contains(deviceName))
                assertTrue("$locale must say maybe submitted", text.contains(maybePhrase))
                assertFalse("$locale must never claim not executed", text.contains(notExecutedPhrase))
            }
            assertNotEquals("$locale two failure prompts must differ", durable, unknown)
        }
    }

    @Test
    fun `proceeded and refused render no failure prompt`() {
        assertNull(rendered("values", UnpairRunOutcome.PROCEEDED))
        assertNull(rendered("values", UnpairRunOutcome.REFUSED("owed")))
    }

    // ================================================================ 范围 4：隔离的**补充**证据
    // Codex 本轮明确：类型级强制边界是 IsolatedUnpairHarness，源码扫描只能作补充，
    // 不能仅凭它证明未来所有 Android 测试配置都不会触及旧真实路径。

    @Test
    fun `source scan supplements the type level fake port boundary`() {
        val testRoot = sourceFile("test")
        val testSources = testRoot.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        assertTrue(testSources.isNotEmpty())

        // 只看**代码**：去掉块注释、行注释与字符串字面量，避免断言自身把扫描文件误判。
        for (file in testSources) {
            val code = codeOnly(file.readText())
            assertFalse(
                "${file.name} must not import BondRemover",
                code.contains("import com.shuangqiao.ancsdetector.bluetooth.BondRemover"),
            )
            assertFalse(
                "${file.name} must not instantiate MainViewModel",
                code.contains("MainViewModel("),
            )
            assertFalse(
                "${file.name} must not instantiate the real Service",
                code.contains("AncsConnectionService(") || code.contains("import android.app.Service"),
            )
            assertFalse(
                "${file.name} must not call removeBond",
                code.contains("removeBond("),
            )
        }

        // 强制注入：本批夹具的端口只能是假实现。
        val port: UnpairEffectPort = FakeUnpairEffectPort()
        assertTrue(port is FakeUnpairEffectPort)

        // 生产旧真实路径已被统一编排路径取代：真实解绑现在只发生在生产端口 ProductionUnpairPort，
        // 不再直接写在 MainViewModel 里（杜绝「两套逻辑同时解绑」）。恢复依据先可靠落盘、写不进
        // 磁盘就抛异常中止——这是旧 beginBondRemoval 前置条件的等价物，但位置已迁到端口与编排层。
        val viewModel = sourceFile("main/java/com/shuangqiao/ancsdetector/MainViewModel.kt").readText()
        val productionPortSrc = sourceFile("main/java/com/shuangqiao/ancsdetector/device/ProductionUnpairPort.kt").readText()
        assertFalse(viewModel.contains("BondRemover.removeBond(target)"))
        assertFalse(viewModel.contains("beginBondRemoval(address)"))
        assertTrue(viewModel.contains("RecoveryRecordUnavailableException"))
        assertTrue(productionPortSrc.contains("BondRemover.removeBond(target)"))

        // 新边界类都是纯 Kotlin，不含 Android 类型。
        for (name in listOf(
            "UnpairStateStore.kt",
            "UnpairTransactionCoordinator.kt",
            "RecoveryRecordGate.kt",
            "UnpairOutcomeMessages.kt",
        )) {
            val source = sourceFile("main/java/com/shuangqiao/ancsdetector/device/$name").readText()
            assertFalse("$name must not import Android types", source.contains("import android."))
            assertFalse("$name must not reference BluetoothDevice", source.contains("BluetoothDevice"))
        }
        // 隔离假件实现的是真实 Android 框架接口，但它本身不含真实解绑端口。
        val isolated = sourceFile(
            "test/java/com/shuangqiao/ancsdetector/device/IsolatedAndroidSharedPreferences.kt",
        ).readText()
        assertTrue(isolated.contains("import android.content.SharedPreferences"))
        assertFalse(isolated.contains("BondRemover"))
    }

    /** 去掉块注释、`//` 行注释与 `"..."` 字符串字面量，只留可执行代码供源码策略断言。 */
    private fun codeOnly(source: String): String {
        // ① 块注释 /** ... */ 与 /* ... */
        val noBlocks = StringBuilder()
        var i = 0
        var inBlock = false
        while (i < source.length) {
            if (!inBlock && i + 1 < source.length && source[i] == '/' && source[i + 1] == '*') {
                inBlock = true
                i += 2
                continue
            }
            if (inBlock && i + 1 < source.length && source[i] == '*' && source[i + 1] == '/') {
                inBlock = false
                i += 2
                continue
            }
            noBlocks.append(if (inBlock) ' ' else source[i])
            i += 1
        }
        // ② 每行去掉 // 注释与字符串字面量
        return buildString {
            for (line in noBlocks.toString().lines()) {
                val withoutLineComment = line.substringBefore("//")
                var inString = false
                var escaped = false
                for (ch in withoutLineComment) {
                    when {
                        escaped -> escaped = false
                        inString && ch == '\\' -> escaped = true
                        ch == '"' -> inString = !inString
                        inString -> Unit
                        else -> append(ch)
                    }
                }
                append('\n')
            }
        }
    }

    private fun sourceFile(relativePath: String): File {
        val fromApp = File("src/$relativePath")
        return if (fromApp.exists()) fromApp else File("app/src/$relativePath")
    }
}
