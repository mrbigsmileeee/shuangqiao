package com.shuangqiao.ancsdetector.device

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Codex《v9 隔离集成批复核结论》三处接线前缺陷 + 强制假端口注入边界，整批一次验收。
 *
 * 1. 已有未完成事务 → 新请求不得覆盖（同设备重试 / 另一设备请求 / 旧副作用未完成）。
 * 2. [UnpairTransactionCoordinator.restore] / [feed] 写失败与抛异常都有明确结果，
 *    不误报已保存、不执行依赖持久化的副作用，同时保留安全恢复责任。
 * 3. 旧格式按明确规则迁移；未知版本、关键字段损坏、读取异常一律 NEEDS_CONFIRMATION，
 *    绝不静默变成空事务，也绝不清空磁盘恢复依据。
 * 4. 强制注入边界：编译期类型封闭的 [IsolatedUnpairHarness]，不是只靠源码搜索。
 *
 * 证据边界：全部为 JVM 隔离测试；未引入 Robolectric、未改构建、未安装 APK、
 * 未操作手机、未调用真实 `removeBond`。真实 `SharedPreferences` 磁盘行为、
 * 真实 Service 组件生命周期、生产 UI 取串仍须在隔离 instrumentation 环境单独验证。
 */
class UnpairCoordinatorHardeningTest {
    private val addr = "AA:BB:CC:DD:EE:FF"
    private val other = "11:22:33:44:55:66"
    private val op = 7L
    private val t0 = 1_700_000_000_000L
    private val key = "unpair_transaction_state"

    private fun accepted(h: IsolatedUnpairHarness) {
        h.fakePort.removal = { _, _ -> RemovalRequestOutcome.ACCEPTED }
        assertTrue(h.coordinator().begin(addr, op, 1L, t0) is UnpairRunOutcome.PROCEEDED)
    }

    // ================================================================ 第 1 处：不得覆盖未完成旧事务

    @Test
    fun `a same device retry must not overwrite an unfinished transaction`() {
        val h = IsolatedUnpairHarness()
        accepted(h)
        val rawBefore = h.backend.raw(key)

        val retry = h.rebuiltCoordinator().begin(addr, op + 1, 2L, t0 + 1_000L)

        assertTrue(retry is UnpairRunOutcome.REFUSED)
        assertEquals(1, h.fakePort.removals()) // 只有第一次 begin 调过端口
        assertEquals(rawBefore, h.backend.raw(key))
        assertTrue(retry.toString().contains("unfinished transaction"))
        assertEquals(UnpairOutcomeMessage.NONE, retry.message())
    }

    @Test
    fun `a request for another device must not overwrite an unfinished transaction`() {
        val h = IsolatedUnpairHarness()
        accepted(h)
        val rawBefore = h.backend.raw(key)

        val foreign = h.rebuiltCoordinator().begin(other, op + 2, 2L, t0 + 1_000L)

        assertTrue(foreign is UnpairRunOutcome.REFUSED)
        assertEquals(1, h.fakePort.removals())
        assertEquals(rawBefore, h.backend.raw(key))
        assertEquals(addr, h.store().read().stateOrNull!!.address)
    }

    @Test
    fun `an unfinished effect blocks a new window through the model itself`() {
        val h = IsolatedUnpairHarness()
        val owed = UnpairState(
            phase = UnpairPhase.REMOVED,
            address = addr,
            operationId = op,
            requestWishVersion = 1L,
            openedAtMillis = t0,
            deferred = DeferredEffect(
                effect = PendingEffect.FORGET_DEVICE,
                operationId = op,
                address = addr,
                wishVersion = 1L,
                guard = EffectGuard.TARGET_STILL_UNBONDED,
            ),
        )
        assertTrue(h.store().write(owed))
        val rawBefore = h.backend.raw(key)

        val outcome = h.rebuiltCoordinator().begin(addr, op + 1, 2L, t0 + 1_000L)

        assertTrue(outcome is UnpairRunOutcome.REFUSED)
        assertTrue((outcome as UnpairRunOutcome.REFUSED).reason.contains("previous episode still owes"))
        assertEquals(0, h.fakePort.removals())
        assertEquals(rawBefore, h.backend.raw(key))
    }

    @Test
    fun `a settled transaction with no pending effect may open a new window`() {
        val h = IsolatedUnpairHarness()
        h.fakePort.removal = { _, _ -> RemovalRequestOutcome.ACCEPTED }
        assertTrue(
            h.store().write(
                UnpairState(phase = UnpairPhase.IDLE, address = null),
            ),
        )

        val outcome = h.rebuiltCoordinator().begin(other, op + 5, 3L, t0 + 5_000L)

        assertEquals(UnpairRunOutcome.PROCEEDED, outcome)
        assertEquals(1, h.fakePort.removals())
        assertEquals(other, h.store().read().stateOrNull!!.address)
    }

    // ================================================================ 第 2 处：写入失败必须向调用方表达

    @Test
    fun `restore reports a failed write and never claims the state is durable`() {
        val h = IsolatedUnpairHarness()
        accepted(h)
        h.backend.failBlockingWrite = true

        val step = h.rebuiltCoordinator().restore(t0 + 1_000L, 1L, addr)

        assertEquals(UnpairStepPersistence.NOT_DURABLE, step.persistence)
        assertFalse(step.isDurable)
        assertTrue(step.executableActions.isEmpty())
        assertNotNull(step.diagnostic)
        assertEquals(UnpairPhase.AWAITING_STRONG, step.phase)
        // 安全恢复责任不丢：磁盘上的旧恢复依据原样保留。
        assertEquals(UnpairPhase.WINDOW_OPEN, h.store().read().stateOrNull!!.phase)
        assertEquals(0, h.fakePort.removals() - 1) // restore 不额外调端口
    }

    @Test
    fun `restore reports a throwing write as not durable`() {
        val h = IsolatedUnpairHarness()
        accepted(h)
        h.backend.throwOnBlockingWrite = IllegalStateException("disk gone")

        val step = h.rebuiltCoordinator().restore(t0 + 1_000L, 1L, addr)

        assertEquals(UnpairStepPersistence.NOT_DURABLE, step.persistence)
        assertFalse(step.isDurable)
        assertTrue(step.executableActions.isEmpty())
    }

    @Test
    fun `feed blocks cleanup actions when the settled state cannot be persisted`() {
        val h = IsolatedUnpairHarness()
        accepted(h)
        val rebuilt = h.rebuiltCoordinator()
        assertEquals(UnpairStepPersistence.SAVED, rebuilt.restore(t0 + 1_000L, 1L, addr).persistence)

        h.backend.failBlockingWrite = true
        val removed = BondReading(
            evidence = BondEvidence.NONE_CONFIRMED,
            address = addr,
            operationId = op,
            wishVersion = 1L,
            sampledAtMillis = t0 + 2_000L,
        )
        val step = rebuilt.feed(removed, t0 + 2_000L, 1L, addr)

        assertEquals(UnpairStepPersistence.NOT_DURABLE, step.persistence)
        assertFalse(step.isDurable)
        // 原始 transition 确实要求 CHECK_EFFECT_GUARD，但写失败时一个动作都不许放行。
        // 原始动作列表已不再对外暴露；此处只验证待执行副作用仍在内存态里。
        assertTrue(step.executableActions.isEmpty())
        assertTrue(step.executableActions.isEmpty())
        // 安全恢复责任不丢：待执行副作用仍在内存态里，磁盘旧依据也没被清掉。
        assertEquals(PendingEffect.FORGET_DEVICE, step.deferred.effect)
        assertNotNull(h.backend.raw(key))
    }

    @Test
    fun `feed allows cleanup actions only after a successful persistence`() {
        val h = IsolatedUnpairHarness()
        accepted(h)
        val rebuilt = h.rebuiltCoordinator()
        rebuilt.restore(t0 + 1_000L, 1L, addr)

        val removed = BondReading(
            evidence = BondEvidence.NONE_CONFIRMED,
            address = addr,
            operationId = op,
            wishVersion = 1L,
            sampledAtMillis = t0 + 2_000L,
        )
        val step = rebuilt.feed(removed, t0 + 2_000L, 1L, addr)

        assertEquals(UnpairStepPersistence.SAVED, step.persistence)
        assertTrue(step.isDurable)
        assertTrue(step.executableActions.contains(UnpairAction.CHECK_EFFECT_GUARD))
        assertEquals(UnpairPhase.REMOVED, step.phase)
    }

    @Test
    fun `feed reports a throwing write as not durable and keeps the owed effect`() {
        val h = IsolatedUnpairHarness()
        accepted(h)
        val rebuilt = h.rebuiltCoordinator()
        rebuilt.restore(t0 + 1_000L, 1L, addr)
        h.backend.throwOnBlockingWrite = IllegalStateException("disk gone")

        val removed = BondReading(
            evidence = BondEvidence.NONE_CONFIRMED,
            address = addr,
            operationId = op,
            wishVersion = 1L,
            sampledAtMillis = t0 + 2_000L,
        )
        val step = rebuilt.feed(removed, t0 + 2_000L, 1L, addr)

        assertEquals(UnpairStepPersistence.NOT_DURABLE, step.persistence)
        assertTrue(step.executableActions.isEmpty())
        assertEquals(PendingEffect.FORGET_DEVICE, step.deferred.effect)
    }

    // ================================================================ 第 3 处：状态格式不得静默变空事务

    @Test
    fun `a normal round trip reads back as restored and not migrated`() {
        val h = IsolatedUnpairHarness()
        val state = UnpairState(
            phase = UnpairPhase.WINDOW_OPEN,
            address = addr,
            operationId = op,
            requestWishVersion = 1L,
            openedAtMillis = t0,
            acceptance = RemovalAcceptance.IN_FLIGHT,
        )
        assertTrue(h.store().write(state))

        val read = h.store().read()

        assertTrue(read is UnpairStateRead.RESTORED)
        assertFalse((read as UnpairStateRead.RESTORED).migratedFromLegacy)
        assertEquals(state, read.state)
    }

    @Test
    fun `a known legacy format is migrated by an explicit rule`() {
        val h = IsolatedUnpairHarness()
        h.backend.seed(key, "WINDOW_OPEN|$addr|$op|1|$t0|NOT_SENT")

        val read = h.store().read()

        assertTrue(read is UnpairStateRead.RESTORED)
        assertTrue((read as UnpairStateRead.RESTORED).migratedFromLegacy)
        assertEquals(UnpairPhase.WINDOW_OPEN, read.state.phase)
        assertEquals(addr, read.state.address)
        assertEquals(op, read.state.operationId)
    }

    @Test
    fun `an unknown newer version needs confirmation and is never silently dropped`() {
        val h = IsolatedUnpairHarness()
        val raw = "u9|WINDOW_OPEN|$addr|$op|1|$t0|NOT_SENT"
        h.backend.seed(key, raw)

        val read = h.store().read()

        assertTrue(read is UnpairStateRead.NEEDS_CONFIRMATION)
        assertTrue((read as UnpairStateRead.NEEDS_CONFIRMATION).diagnostic.contains("unknown transaction version"))
        assertEquals(raw, h.backend.raw(key)) // 恢复依据原样保留
        assertEquals(UnpairRunOutcome.UNREADABLE_STATE::class.java, h.coordinator().begin(addr, op, 1L, t0).javaClass)
        assertEquals(0, h.fakePort.removals())
        assertEquals(raw, h.backend.raw(key)) // begin 也不许覆盖/清空
    }

    /** 构造一份字段齐全的 u1 记录，再替换指定字段，确保测的是该字段而不是"截断"。 */
    private fun u1With(index: Int, replacement: String): String {
        val fields = mutableListOf(
            "WINDOW_OPEN", addr, "$op", "1", "$t0", "NOT_SENT", "0", "1", "0", "0",
            "0", "0", "0", "0", "0", "0", "0", "NONE", "0", "", "0", "TARGET_STILL_CURRENT",
        )
        fields[index] = replacement
        return "u1|" + fields.joinToString("|")
    }

    @Test
    fun `corrupt key fields each need confirmation instead of decoding to IDLE`() {
        val corrupt = listOf(
            "u1|WINDOW_OPEN|$addr" to "truncated",
            u1With(0, "NO_SUCH_PHASE") to "corrupt enum field phase",
            u1With(2, "not-a-number") to "corrupt numeric field operationId",
            u1With(5, "NO_SUCH_ACCEPTANCE") to "corrupt enum field acceptance",
            u1With(6, "MAYBE") to "corrupt flag field debt",
            u1With(17, "NO_SUCH_EFFECT") to "corrupt enum field deferred.effect",
        )
        for ((raw, expected) in corrupt) {
            val h = IsolatedUnpairHarness()
            h.backend.seed(key, raw)

            val read = h.store().read()

            assertTrue("$raw must need confirmation", read is UnpairStateRead.NEEDS_CONFIRMATION)
            assertTrue(
                "$raw diagnostic must mention $expected",
                (read as UnpairStateRead.NEEDS_CONFIRMATION).diagnostic.contains(expected),
            )
            assertEquals(raw, h.backend.raw(key))
            assertTrue(h.coordinator().begin(addr, op, 1L, t0) is UnpairRunOutcome.UNREADABLE_STATE)
            assertEquals(0, h.fakePort.removals())
        }
    }

    @Test
    fun `an active transaction missing its address needs confirmation`() {
        val h = IsolatedUnpairHarness()
        val raw = "u1|WINDOW_OPEN||$op|1|$t0|NOT_SENT|0|0|0|0|0|0|0|0|0|0|0|NONE|0||0|TARGET_STILL_CURRENT"
        h.backend.seed(key, raw)

        val read = h.store().read()

        assertTrue(read is UnpairStateRead.NEEDS_CONFIRMATION)
        assertTrue((read as UnpairStateRead.NEEDS_CONFIRMATION).diagnostic.contains("missing target address"))
        assertEquals(raw, h.backend.raw(key))
    }

    @Test
    fun `a throwing read needs confirmation and keeps the recovery basis`() {
        val h = IsolatedUnpairHarness()
        accepted(h)
        val rawBefore = h.backend.raw(key)
        h.backend.throwOnRead = IllegalStateException("read failed")

        val read = h.store().read()

        assertTrue(read is UnpairStateRead.NEEDS_CONFIRMATION)
        assertEquals(rawBefore, h.backend.raw(key))
        val step = h.rebuiltCoordinator().restore(t0 + 1_000L, 1L, addr)
        assertEquals(UnpairStepPersistence.NEEDS_CONFIRMATION, step.persistence)
        assertTrue(step.executableActions.isEmpty())
        assertTrue(h.coordinator().begin(addr, op, 1L, t0) is UnpairRunOutcome.UNREADABLE_STATE)
        assertEquals(1, h.fakePort.removals()) // 只有最初的 accepted() 调用过端口
    }

    @Test
    fun `an absent store is the only case allowed to open a fresh window`() {
        val h = IsolatedUnpairHarness()
        h.fakePort.removal = { _, _ -> RemovalRequestOutcome.ACCEPTED }

        assertTrue(h.store().read() is UnpairStateRead.ABSENT)
        assertEquals(UnpairRunOutcome.PROCEEDED, h.coordinator().begin(addr, op, 1L, t0))
        assertEquals(1, h.fakePort.removals())
    }

    @Test
    fun `an unreadable state maps to a distinct UI prompt in all four locales`() {
        val phrases = listOf(
            "values" to "没能读取",
            "values-en" to "could not read",
            "values-es" to "no pudo leer",
            "values-fr" to "n'a pas pu lire",
        )
        for ((locale, phrase) in phrases) {
            val text = sourceFile("main/res/$locale/strings.xml").readText()
            // Android 资源里 `\'` 是转义单引号；渲染后的实际文案是 `'`。
            val rendered = Regex("""<string name="unpair_device_state_unreadable">([\s\S]*?)</string>""")
                .find(text)?.groupValues?.get(1)?.replace("\\'", "'")
            assertNotNull("$locale missing state_unreadable", rendered)
            assertTrue("$locale must say the record could not be read", rendered!!.contains(phrase))
            assertTrue("$locale must include the device placeholder", rendered.contains("%1\$s"))
            assertFalse("$locale must never claim not executed", rendered.contains("没有执行"))
        }
        assertEquals(
            UnpairOutcomeMessage.UNREADABLE_STATE,
            UnpairRunOutcome.UNREADABLE_STATE("unknown version").message(),
        )
        assertNotEquals(
            UnpairOutcomeMessage.ABORTED_NO_RECOVERY,
            UnpairRunOutcome.UNREADABLE_STATE("unknown version").message(),
        )
    }

    // ================================================================ 第 4 处：强制注入边界（类型级）

    @Test
    fun `the isolated harness closes port injection at the type level`() {
        // Codex：仅靠源码搜索"没有调用 removeBond"不足以证明未来所有测试配置都不会走真实路径。
        // 这里用反射检查夹具的公开构造入口，证明它在编译期就只能接具体假实现。
        val h = IsolatedUnpairHarness()
        h.assertInjectionBoundary()

        val parameterTypes = IsolatedUnpairHarness::class.java.declaredConstructors
            .flatMap { it.parameterTypes.asSequence() }
            .toSet()
        assertFalse(
            "harness must not expose the UnpairEffectPort interface",
            parameterTypes.contains(UnpairEffectPort::class.java),
        )
        assertTrue(
            "harness must expose only the concrete fake port",
            parameterTypes.contains(FakeUnpairEffectPort::class.java),
        )
        assertEquals(FakeUnpairEffectPort::class.java, h.fakePort.javaClass)

        // 所有编排器实例都经夹具创建，端口恒为同一个强制注入的假实现。
        h.fakePort.removal = { _, _ -> RemovalRequestOutcome.ACCEPTED }
        h.coordinator().begin(addr, op, 1L, t0)
        assertEquals(1, h.rebuiltCoordinator().let { h.fakePort.removals() })
    }

    // ================================================================ 卡死事务收口（真机 bug 修复）

    /** 一条过期、无副作用的 AWAITING_STRONG 事务：生产层无人兑现期限动作时的僵死形态。 */
    private fun stuckState(address: String = addr): UnpairState = UnpairState(
        phase = UnpairPhase.AWAITING_STRONG,
        address = address,
        operationId = op,
        requestWishVersion = 1L,
        openedAtMillis = t0,
        acceptance = RemovalAcceptance.IN_FLIGHT,
        awaitingSinceMillis = t0,
        nextCheckAtMillis = t0 + 1_000L,
        deferred = DeferredEffect(),
    )

    private fun scriptBond(port: FakeUnpairEffectPort, evidence: BondEvidence) {
        port.bond = { request ->
            BondReadResult.Reading(
                request = request,
                evidence = evidence,
                serviceAvailable = true,
            )
        }
    }

    /**
     * 复审 2026-11-18（任务 181443）语义升级：旧版期望"IN_FLIGHT 卡死事务收口后放行新设备"，
     * 但终审判定那会丢失旧系统请求可能迟到生效的责任。新语义下 IN_FLIGHT + 仍配对
     * 只能升级为 NEEDS_USER（保留 active、保留 IN_FLIGHT），新设备的解绑必须继续被挡，
     * 直到旧责任被用户显式处置。这不是回归，是安全边界收紧。
     */
    @Test
    fun `a still-bonded IN_FLIGHT stale transaction escalates and still blocks a new device`() {
        val h = IsolatedUnpairHarness()
        assertTrue(h.store().write(stuckState()))
        scriptBond(h.fakePort, BondEvidence.BONDED_CONFIRMED)
        h.fakePort.removal = { _, _ -> RemovalRequestOutcome.ACCEPTED }

        val outcome = h.rebuiltCoordinator().begin(other, op + 1, 2L, t0 + 10_000L)

        // 新设备不得开窗：旧 IN_FLIGHT 责任仍在。
        assertTrue(outcome is UnpairRunOutcome.REFUSED)
        assertEquals(0, h.fakePort.removals())
        // 旧事务升级为 NEEDS_USER，IN_FLIGHT 事实与地址都保留。
        val after = h.store().read().stateOrNull!!
        assertEquals(UnpairPhase.NEEDS_USER, after.phase)
        assertEquals(RemovalAcceptance.IN_FLIGHT, after.acceptance)
        assertEquals(addr, after.address)
    }

    /**
     * 复审语义升级：已解绑的强读数收口到 REMOVED，但必须挂 FORGET_DEVICE 欠账，
     * 不能像旧版那样直接清空记忆责任后放行新设备（系统配对表与 App 记忆是两份数据）。
     */
    @Test
    fun `an unpaired stale transaction is reconciled with a retained forget obligation`() {
        val h = IsolatedUnpairHarness()
        assertTrue(h.store().write(stuckState()))
        scriptBond(h.fakePort, BondEvidence.NONE_CONFIRMED)
        h.fakePort.removal = { _, _ -> RemovalRequestOutcome.ACCEPTED }

        val outcome = h.rebuiltCoordinator().begin(other, op + 1, 2L, t0 + 10_000L)

        // 欠账未清前不许给新设备开窗。
        assertTrue(outcome is UnpairRunOutcome.REFUSED)
        assertEquals(0, h.fakePort.removals())
        // 收口状态保留 FORGET_DEVICE 待办，且是旧目标地址。
        val after = h.store().read().stateOrNull!!
        assertEquals(PendingEffect.FORGET_DEVICE, after.deferred.effect)
        assertEquals(addr, after.deferred.address)
    }

    @Test
    fun `a stale transaction with unreadable bond stays refused instead of being guessed`() {
        val h = IsolatedUnpairHarness()
        assertTrue(h.store().write(stuckState()))
        h.fakePort.bond = { request -> BondReadResult.Unreadable(request, "off") }
        val rawBefore = h.backend.raw(key)

        val outcome = h.rebuiltCoordinator().begin(other, op + 1, 2L, t0 + 10_000L)

        assertTrue(outcome is UnpairRunOutcome.REFUSED)
        assertEquals(0, h.fakePort.removals())
        // 收口失败时绝不改写磁盘上的恢复依据。
        assertEquals(rawBefore, h.backend.raw(key))
    }

    @Test
    fun `a stale transaction that still owes an effect is never reconciled`() {
        val h = IsolatedUnpairHarness()
        assertTrue(
            h.store().write(
                stuckState().copy(
                    phase = UnpairPhase.REMOVED,
                    deferred = DeferredEffect(
                        effect = PendingEffect.FORGET_DEVICE,
                        operationId = op,
                        address = addr,
                        wishVersion = 1L,
                        guard = EffectGuard.TARGET_STILL_UNBONDED,
                    ),
                ),
            ),
        )
        scriptBond(h.fakePort, BondEvidence.BONDED_CONFIRMED)
        val rawBefore = h.backend.raw(key)

        val outcome = h.rebuiltCoordinator().begin(other, op + 1, 2L, t0 + 10_000L)

        assertTrue(outcome is UnpairRunOutcome.REFUSED)
        assertEquals(0, h.fakePort.removals())
        assertEquals(rawBefore, h.backend.raw(key))
    }

    private fun sourceFile(relativePath: String): File {
        val fromApp = File("src/$relativePath")
        return if (fromApp.exists()) fromApp else File("app/src/$relativePath")
    }
}
