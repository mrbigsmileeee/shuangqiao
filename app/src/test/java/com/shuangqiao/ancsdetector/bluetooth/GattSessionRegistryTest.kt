package com.shuangqiao.ancsdetector.bluetooth

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 会话身份的**捕获时机**（受控交错，JVM 级）。
 *
 * 复审指出的窗口是「先检查活动性、再读全局号」这两步之间：
 * ```
 * if (isActive(gatt)) return      // ① 通过
 * val n = sessionSequence         // ② 读号 ← 这两步之间可能被挂起
 * ```
 * 旧回调在 ①② 之间挂起 → 旧会话关闭、新会话开出来并自增 → 恢复后在 ② 读到新号，
 * 旧事件就被误标成新事件。
 *
 * 这里用 [GattSessionRegistry] 把号与 gatt 绑成一个快照，验证：**快照拿到手之后，
 * 无论会话怎么拆、新会话怎么开，快照里的号都不会变成新会话的号**。
 * 这是"捕获时机"层面的证明；真实 GATT 回调被 OS 挂起多久仍需真机验证。
 */
class GattSessionRegistryTest {

    private class FakeGatt(val name: String) {
        override fun toString(): String = "FakeGatt($name)"
    }

    @Test
    fun snapshotKeepsItsOwnIdAcrossTeardownAndNewSession() {
        val registry = GattSessionRegistry<FakeGatt>()
        val oldGatt = FakeGatt("old")

        val oldSession = registry.open(oldGatt)

        // 旧回调此刻拿到快照，然后"被挂起"
        val captured = registry.snapshotFor(oldGatt)
        assertNotNull(captured)
        assertEquals(oldSession.id, captured!!.id)

        // 挂起期间：旧会话被拆、新会话开出来（各自自增）
        registry.close()
        val newSession = registry.open(FakeGatt("new"))

        // 恢复后：快照里的号仍是旧号，绝不会变成新会话的号
        assertEquals(oldSession.id, captured.id)
        assertNotEquals(newSession.id, captured.id)
        assertSame(oldGatt, captured.gatt)
    }

    @Test
    fun snapshotForAnOldGattIsNullOnceANewSessionIsLive() {
        val registry = GattSessionRegistry<FakeGatt>()
        val oldGatt = FakeGatt("old")
        val newGatt = FakeGatt("new")

        registry.open(oldGatt)
        registry.close()
        registry.open(newGatt)

        assertNull(registry.snapshotFor(oldGatt))
        assertNull(registry.snapshotFor(FakeGatt("never-opened")))
        assertNotNull(registry.snapshotFor(newGatt))
    }

    @Test
    fun liveSessionIdIsWhatTheRepositoryComparesAgainst() {
        val registry = GattSessionRegistry<FakeGatt>()
        val gatt = FakeGatt("a")

        val session = registry.open(gatt)
        assertEquals(session.id, registry.currentId)

        // 拆会话之后实时号已经推进：旧会话的任何事件都对不上
        val afterClose = registry.close()
        assertEquals(afterClose, registry.currentId)
        assertNotEquals(session.id, registry.currentId)
    }

    @Test
    fun everyOpenGetsAStrictlyLargerId() {
        val registry = GattSessionRegistry<FakeGatt>()
        val first = registry.open(FakeGatt("1")).id
        val second = registry.open(FakeGatt("2")).id
        val third = registry.open(FakeGatt("3")).id

        assertEquals(first + 1, second)
        assertEquals(second + 1, third)
    }

    // ------------------------------------------------------------------
    // 第二轮复审：撤销的原子性，以及「登记之前就到了的回调」
    // ------------------------------------------------------------------

    @Test(timeout = 10_000)
    fun earlyCallbackWaitsForTheSessionToBeRegisteredInsteadOfBeingDropped() {
        val registry = GattSessionRegistry<FakeGatt>()
        val born = FakeGatt("born-inside-openWith")
        val started = CountDownLatch(1)
        val attempted = AtomicBoolean(false)
        val observed = AtomicReference<GattSessionRegistry.Session<FakeGatt>?>(null)
        var callbackThread: Thread? = null

        val session = registry.openWith(create = {
            // 模拟「connectGatt 还没返回、回调已经到了」：另一个线程立刻抢快照。
            val t = Thread {
                started.countDown()
                attempted.set(true)
                observed.set(registry.snapshotFor(born))
            }
            callbackThread = t
            t.start()
            assertTrue("回调线程没能启动", started.await(2, TimeUnit.SECONDS))
            // 给它足够时间撞上注册表的锁
            Thread.sleep(100)
            assertTrue(attempted.get())
            assertNull(
                "登记完成前，回调必须被锁挡住；若这里拿到 null，它就会被当成旧会话丢弃",
                observed.get(),
            )
            born
        })

        callbackThread?.join(5_000)
        assertFalse("回调线程不该还卡在锁上", callbackThread?.isAlive ?: false)
        assertNotNull("登记完成后，这条早到的回调必须拿到自己那次会话的号", observed.get())
        assertEquals(session.id, observed.get()!!.id)
        assertSame(born, observed.get()!!.gatt)
    }

    @Test(timeout = 10_000)
    fun cleanupOfARevokedSessionCannotOvertakeANewSession() {
        val registry = GattSessionRegistry<FakeGatt>()
        val oldGatt = registry.open(FakeGatt("old")).gatt
        val newGatt = FakeGatt("new")
        val openedDuringCleanup = AtomicReference<GattSessionRegistry.Session<FakeGatt>?>(null)
        var opener: Thread? = null

        val revokedId = registry.closeIfCurrent(oldGatt) {
            // 清理共享状态期间，另一线程要开新会话：必须被挡住，直到这段清理结束。
            // 这就是「旧会话的清理越过新会话」这个交错的受控复现。
            val t = Thread { openedDuringCleanup.set(registry.open(newGatt)) }
            opener = t
            t.start()
            Thread.sleep(100)
            assertTrue("新会话不许在清理还没做完时就开出来", opener?.isAlive ?: false)
        }

        assertNotNull(revokedId)
        opener?.join(5_000)
        val newSession = openedDuringCleanup.get()
        assertNotNull(newSession)
        assertEquals(newSession!!.id, registry.currentId)
        assertSame(newSession, registry.snapshotFor(newGatt))
        assertTrue("新会话的号必须落在撤销之后", newSession.id > revokedId!!)
    }

    @Test
    fun closeIfCurrentLeavesAGattThatIsNoLongerCurrentCompletelyAlone() {
        val registry = GattSessionRegistry<FakeGatt>()
        val oldGatt = FakeGatt("old")
        val newGatt = FakeGatt("new")
        registry.open(oldGatt)
        val newSession = registry.open(newGatt) // 旧会话已被顶掉

        var cleanupRan = false
        val revoked = registry.closeIfCurrent(oldGatt) { cleanupRan = true }

        assertNull("旧 gatt 不是当前会话，不许撤销", revoked)
        assertFalse("共享状态一个字节都不许清", cleanupRan)
        assertEquals("号也不许推进", newSession.id, registry.currentId)
        assertSame(newSession, registry.snapshotFor(newGatt))
    }

    @Test
    fun revokingReturnsTheLiveIdThatTerminalEventsMustCarry() {
        val registry = GattSessionRegistry<FakeGatt>()
        val gatt = registry.open(FakeGatt("a")).gatt

        val revoked = registry.closeIfCurrent(gatt) {}

        // 仓库拿事件里的号与实时会话号比对。撤销时返回的号必须**等于撤销后的实时号**，
        // 否则 Failed / Disconnected 会被判成旧会话事件丢弃 —— 失败就永远排不进重试。
        assertNotNull(revoked)
        assertEquals(revoked, registry.currentId)
    }
}
