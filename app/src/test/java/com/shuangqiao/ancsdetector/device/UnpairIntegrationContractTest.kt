package com.shuangqiao.ancsdetector.device

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * v9 集成批（用户 2026-11-10 定路线 1）：**隔离的、非破坏性**解绑集成契约。
 *
 * 这一批把四件事合并验收：
 * 1. 存储契约：用**真实的** [PreferencesPendingBondRemovalStore] 类 + 可注入失败的
 *    [FailingStringPreferences] 内存后端，覆盖写入返回失败、写盘抛异常、旧数据保留、
 *    「用新实例读回」和升级前旧格式兼容。
 * 2. 隔离假端口：[RecoveryRecordGate] 只经 [UnpairEffectPort] 接口调用，测试注入
 *    [FakeUnpairEffectPort]；恢复依据未保存时绝不触发解绑端口。
 * 3. 四语言 UI 映射：[UnpairRunOutcome.message] 区分「这次请求未提交」与
 *    「请求可能已提交但状态未保存」，四语资源齐备且不得互相误报。
 * 4. 证据口径：本批**不是**真实 Android `SharedPreferences` 落盘、也不是真实 Service
 *    重建测试。真实 Android 验证另计（见交接文档），这里只证明隔离边界本身可注入、可验证。
 *
 * 全程无 Android 类型、无 `BondRemover`、无真实 `removeBond` 调用、无设备操作。
 */
class UnpairIntegrationContractTest {
    private val addr = "AA:BB:CC:DD:EE:FF"
    private val other = "11:22:33:44:55:66"
    private val t0 = 1_700_000_000_000L
    private val key = "pending_bond_removals"

    /** 隔离夹具：真实 Store 类 + 可注入失败的内存后端 + 假端口。 */
    private class Fixture {
        val backend = FailingStringPreferences()
        val store = PreferencesPendingBondRemovalStore(backend)
        val port = FakeUnpairEffectPort()
        val gate = RecoveryRecordGate(store, port)
    }

    private fun fixture() = Fixture()

    // ================================================================ 1. 存储契约

    @Test
    fun `a failed blocking write is reported by the real store and leaves old data intact`() {
        val f = fixture()
        val old = PendingBondRemoval(addr, 3L, deferredReconnect = true)
        assertTrue(f.store.write(listOf(old)))
        val rawBefore = f.backend.raw(key)

        f.backend.failBlockingWrite = true
        val next = PendingBondRemoval(other, 4L, deferredReconnect = false)
        assertFalse(f.store.write(listOf(old, next)))

        // 写失败不覆盖磁盘：旧记录逐字节保留，新记录没混进去。
        assertEquals(rawBefore, f.backend.raw(key))
        assertEquals(listOf(old.address), f.store.read().map { it.address })
        assertTrue(f.store.read().single().deferredReconnect)
    }

    @Test
    fun `a throwing blocking write propagates out of the real store and leaves old data intact`() {
        val f = fixture()
        val old = PendingBondRemoval(addr, 3L, deferredReconnect = true)
        assertTrue(f.store.write(listOf(old)))
        val rawBefore = f.backend.raw(key)

        f.backend.throwOnBlockingWrite = IllegalStateException("disk write failed")
        try {
            f.store.write(listOf(old, PendingBondRemoval(other, 4L, false)))
            fail("the real store must not swallow a write exception")
        } catch (expected: IllegalStateException) {
            assertEquals("disk write failed", expected.message)
        }

        assertEquals(rawBefore, f.backend.raw(key))
        assertEquals(listOf(addr), f.store.read().map { it.address })
    }

    @Test
    fun `a throwing read propagates out of the real store without mutating data`() {
        val f = fixture()
        assertTrue(f.store.write(listOf(PendingBondRemoval(addr, 3L, true))))
        val rawBefore = f.backend.raw(key)

        f.backend.throwOnRead = IllegalStateException("read failed")
        try {
            f.store.read()
            fail("the real store must not swallow a read exception")
        } catch (expected: IllegalStateException) {
            assertEquals("read failed", expected.message)
        }

        assertEquals(rawBefore, f.backend.raw(key))
    }

    @Test
    fun `a new store instance reads back the persisted record without a Service rebuild`() {
        // 「重建读回」= 在同一个内存后端上**新建一个 Store 实例**读回；
        // 这验证真实 Store 的编码/解码与跨实例一致性，**不是**真实 Service 重建。
        val f = fixture()
        val record = PendingBondRemoval(
            addr,
            9L,
            deferredReconnect = true,
            certainty = PendingBondCertainty.AWAITING,
            uncertainSinceMillis = t0,
        )
        assertTrue(f.store.write(listOf(record)))

        val rebuilt = PreferencesPendingBondRemovalStore(f.backend).read().single()

        assertEquals(addr, rebuilt.address)
        assertTrue(rebuilt.deferredReconnect)
        assertEquals(PendingBondCertainty.AWAITING, rebuilt.certainty)
        assertEquals(t0, rebuilt.uncertainSinceMillis)
        // 进程内代次不落盘，读回由当前进程重新锚定。
        assertEquals(0L, rebuilt.wishVersion)
    }

    @Test
    fun `an old two field record survives a new instance read and a failed write`() {
        val f = fixture()
        // 升级前格式：地址|欠账，没有成因与时刻字段。
        f.backend.seed(key, "$addr|1")
        val rawBefore = f.backend.raw(key)

        val restored = PreferencesPendingBondRemovalStore(f.backend).read().single()
        assertEquals(addr, restored.address)
        assertTrue(restored.deferredReconnect)
        assertEquals(PendingBondCertainty.SETTLED, restored.certainty)
        assertEquals(0L, restored.uncertainSinceMillis)

        // 旧格式读到之后再遇写失败：原始数据仍原样保留，不会被重新编码覆盖。
        f.backend.failBlockingWrite = true
        assertFalse(f.store.write(listOf(restored)))
        assertEquals(rawBefore, f.backend.raw(key))
    }

    @Test
    fun `a corrupted record only drops itself in the real store`() {
        val f = fixture()
        f.backend.seed(key, "$addr|1;garbage;|1;$other|0")

        val restored = f.store.read()

        assertEquals(2, restored.size)
        assertTrue(restored.any { it.address == addr && it.deferredReconnect })
        assertTrue(restored.any { it.address == other && !it.deferredReconnect })
    }

    // ================================================================ 2. 隔离假端口 / 恢复依据

    @Test
    fun `recovery record not saved means the unpair port is never called`() {
        val f = fixture()
        f.backend.failBlockingWrite = true

        val outcome = f.gate.beginUnpair(addr, 7L, 1L, t0)

        assertTrue(outcome is UnpairRunOutcome.NOT_SAVED)
        assertEquals(0, f.port.removals())
        assertEquals(RemovalRequestOutcome.NOT_CALLED, f.gate.lastRequestOutcome)
        // 没落盘 → 后端里没有这条恢复依据。
        assertTrue(f.store.read().isEmpty())
    }

    @Test
    fun `a throwing recovery write never calls the unpair port`() {
        val f = fixture()
        f.backend.throwOnBlockingWrite = IllegalStateException("disk full")

        val outcome = f.gate.beginUnpair(addr, 7L, 1L, t0)

        assertTrue(outcome is UnpairRunOutcome.NOT_SAVED)
        assertEquals(0, f.port.removals())
        assertEquals(RemovalRequestOutcome.NOT_CALLED, f.gate.lastRequestOutcome)
    }

    @Test
    fun `a throwing recovery read never calls the unpair port`() {
        val f = fixture()
        f.backend.throwOnRead = IllegalStateException("read failed")

        val outcome = f.gate.beginUnpair(addr, 7L, 1L, t0)

        assertTrue(outcome is UnpairRunOutcome.NOT_SAVED)
        assertEquals(0, f.port.removals())
    }

    @Test
    fun `a persisted recovery record allows exactly one removal request`() {
        val f = fixture()
        f.port.removal = { _, _ -> RemovalRequestOutcome.ACCEPTED }

        val outcome = f.gate.beginUnpair(addr, 7L, 1L, t0)

        assertTrue(outcome is UnpairRunOutcome.PROCEEDED)
        assertEquals(1, f.port.removals())
        assertEquals(RemovalRequestOutcome.ACCEPTED, f.gate.lastRequestOutcome)
        assertEquals(listOf(addr), f.store.read().map { it.address })
    }

    @Test
    fun `the isolated boundary is wired with a fake port and never references the real path`() {
        // 隔离证明：新边界三个源文件都是纯 Kotlin，没有 android 导入、没有真实解绑调用；
        // 生产里的旧真实路径保持原样（未接线、未删除），因此测试不可能误触它。
        val fixturePort: UnpairEffectPort = fixture().port
        assertTrue(fixturePort is FakeUnpairEffectPort)

        for (path in listOf(
            "main/java/com/shuangqiao/ancsdetector/device/RecoveryRecordGate.kt",
            "main/java/com/shuangqiao/ancsdetector/device/UnpairOutcomeMessages.kt",
            "test/java/com/shuangqiao/ancsdetector/device/FailingStringPreferences.kt",
        )) {
            val source = sourceFile(path).readText()
            assertFalse("$path must not import Android types", source.contains("import android."))
            assertFalse("$path must not call the real removal", source.contains("BondRemover.removeBond(target)"))
            assertFalse("$path must not reference BluetoothDevice", source.contains("BluetoothDevice"))
        }

        // 生产旧真实路径已被统一编排路径取代：真实解绑现在只发生在生产端口 ProductionUnpairPort，
        // 不再直接写在 MainViewModel 里（杜绝「两套逻辑同时解绑」）。恢复依据先可靠落盘、写不进
        // 磁盘就抛异常中止——这是旧 beginBondRemoval 前置条件的等价物，但位置已迁到端口与编排层。
        val viewModel = sourceFile("main/java/com/shuangqiao/ancsdetector/MainViewModel.kt").readText()
        val productionPortSrc = sourceFile("main/java/com/shuangqiao/ancsdetector/device/ProductionUnpairPort.kt").readText()
        assertFalse(viewModel.contains("BondRemover.removeBond(target)"))
        assertFalse(viewModel.contains("beginBondRemoval(address)"))
        assertTrue(viewModel.contains("RecoveryRecordUnavailableException"))
        assertTrue(productionPortSrc.contains("BondRemover.removeBond(target)"))
    }

    // ================================================================ 3. 四语言 UI 映射

    @Test
    fun `not saved maps to the not submitted prompt and not durable maps to the maybe submitted prompt`() {
        val notSaved = UnpairRunOutcome.NOT_SAVED(UnpairPhase.IDLE, "persist_failed@IDLE")
        val notDurable = UnpairRunOutcome.NOT_DURABLE(UnpairPhase.REMOVED, "persist_failed@REMOVED")

        assertEquals(UnpairOutcomeMessage.ABORTED_NO_RECOVERY, notSaved.message())
        assertEquals(UnpairOutcomeMessage.NOT_DURABLE, notDurable.message())
        assertTrue(notSaved.message().requiresDeviceName)
        assertTrue(notDurable.message().requiresDeviceName)
        // 两种失败绝不能映射到同一句提示（误报会把用户推向错误操作）。
        assertNotEquals(notSaved.message().resourceName, notDurable.message().resourceName)
        assertEquals("unpair_device_aborted_no_recovery", notSaved.message().resourceName)
        assertEquals("unpair_device_not_durable", notDurable.message().resourceName)
    }

    @Test
    fun `proceeded and refused never raise a failure prompt`() {
        assertEquals(UnpairOutcomeMessage.NONE, UnpairRunOutcome.PROCEEDED.message())
        assertEquals(UnpairOutcomeMessage.NONE, UnpairRunOutcome.REFUSED("still owes an effect").message())
        assertEquals("", UnpairOutcomeMessage.NONE.resourceName)
        assertFalse(UnpairOutcomeMessage.NONE.requiresDeviceName)
    }

    @Test
    fun `the gate outcome drives the correct UI prompt and never misreports a missing save`() {
        val f = fixture()
        f.backend.failBlockingWrite = true
        val gated = f.gate.beginUnpair(addr, 7L, 1L, t0)

        // 「恢复依据没存住」→ 明确说"这次请求未提交"，绝不能说"可能已提交"。
        assertEquals(UnpairOutcomeMessage.ABORTED_NO_RECOVERY, gated.message())
        assertNotEquals(UnpairOutcomeMessage.NOT_DURABLE, gated.message())

        // 反过来：请求可能已提交但状态没保存 → 绝不能说"没执行"。
        val durable = UnpairRunOutcome.NOT_DURABLE(UnpairPhase.REMOVED, "persist_failed@REMOVED")
        assertEquals(UnpairOutcomeMessage.NOT_DURABLE, durable.message())
        assertNotEquals(UnpairOutcomeMessage.ABORTED_NO_RECOVERY, durable.message())
    }

    @Test
    fun `all four locales define both prompts with a device placeholder`() {
        val phrases = listOf(
            "values" to Pair("没有执行", "可能已经提交"),
            "values-en" to Pair("was not performed", "may already have been submitted"),
            "values-es" to Pair("no se ejecutó", "Es posible que la solicitud"),
            "values-fr" to Pair("pas été exécutée", "a peut-être déjà été envoyée"),
        )
        for ((locale, expected) in phrases) {
            val text = sourceFile("main/res/$locale/strings.xml").readText()
            val aborted = resourceValue(text, "unpair_device_aborted_no_recovery")
            val durable = resourceValue(text, "unpair_device_not_durable")

            assertTrue("$locale aborted prompt must exist", aborted != null)
            assertTrue("$locale not-durable prompt must exist", durable != null)
            assertTrue("$locale aborted needs device placeholder", aborted!!.contains("%1\$s"))
            assertTrue("$locale not-durable needs device placeholder", durable!!.contains("%1\$s"))
            // 这次请求未提交：明确说"没有执行"。
            assertTrue("$locale aborted must say the request was not performed", aborted.contains(expected.first))
            // 可能已提交但状态未保存：明确说"可能已提交"。
            assertTrue("$locale not-durable must say the request may have been submitted", durable.contains(expected.second))
            // 不能误报：not_durable 绝不能断言"没有执行"。
            assertFalse("$locale not-durable must not claim the request was not performed", durable.contains(expected.first))
            // 并明确说明状态保存失败。
            assertTrue(
                "$locale not-durable must mention the save failure",
                durable.contains("保存") || durable.contains("saved") ||
                    durable.contains("guardar") || durable.contains("enregistr"),
            )
        }
    }

    private fun resourceValue(text: String, name: String): String? =
        Regex("""<string name="$name">([\s\S]*?)</string>""")
            .find(text)?.groupValues?.get(1)

    private fun sourceFile(relativePath: String): File {
        val fromApp = File("src/$relativePath")
        return if (fromApp.exists()) fromApp else File("app/src/$relativePath")
    }
}
