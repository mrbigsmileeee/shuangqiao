package com.shuangqiao.ancsdetector.bluetooth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 会话专属共享状态容器的行为测试（受控交错，JVM 级）。
 *
 * 要挡住的具体交错（复审第三轮提出）：
 * 1. 旧回调先 `readIfCurrent(gatt, session)` 拿到当前 payload 引用（并通过会话身份校验）；
 * 2. 它在写共享状态之前被挂起；
 * 3. 旧会话被撤销、新会话建立（内部把 payload 换成了一个新对象）；
 * 4. 旧回调恢复，继续把 notificationSource 等写进"共享字段"。
 *
 * 验证点：第 4 步的写入**不能**落到新会话的 payload 上——要么被 `writeIfCurrent` 拒绝，
 * 要么（若它手里还握着旧 payload 引用）只改到一个已脱离容器的孤立对象，对新会话无副作用。
 */
class SessionScopedStateTest {

    private class FakeGatt(val name: String)

    @Test
    fun staleCallbackWriteIsRejectedAfterNewSessionOpened() {
        val state = SessionScopedState<FakeGatt>()
        val gattA = FakeGatt("A")
        val gattB = FakeGatt("B")

        state.open(gattA, 1L)
        // 旧回调在写之前被"挂起"，手里握着当前 payload 引用（生产里
        // AncsGattClient.onServicesDiscovered 正是用 val p = readIfCurrent(...) { it } 拿 p 后写 p.xxx）：
        val stalePayload = state.readIfCurrent(gattA, 1L) { it }!!

        // 新会话建立：payload 被换成另一个对象，stalePayload 成为脱离容器的孤立引用
        state.open(gattB, 2L)

        // 受控交错 1（复核路径）：旧回调恢复后改走 writeIfCurrent 复核 → 必须被拒绝，块不执行
        var staleWrote = false
        val allowed = state.writeIfCurrent(gattA, 1L) { it.notificationSource = "stale"; staleWrote = true }
        assertFalse("旧会话的迟到写入必须被拒绝", allowed)
        assertFalse("被拒的写入不应执行其块", staleWrote)
        assertNull("被拒的新会话状态不应被污染", state.readIfCurrent(gattB, 2L) { it.notificationSource })

        // 受控交错 2（生产直写路径）：旧回调握着旧 payload 引用直接写入它。
        // 因为 open() 已把 payload 换成新对象，这只会改到孤立的旧对象，不污染新会话：
        stalePayload.notificationSource = "stale-from-ref"
        assertNull(
            "新会话的共享状态不能被旧引用的直写污染",
            state.readIfCurrent(gattB, 2L) { it.notificationSource },
        )

        // 新会话自己的写必须成功，且值不被旧回调污染
        var newWrote = false
        assertTrue(
            "新会话的写入必须被允许",
            state.writeIfCurrent(gattB, 2L) { it.notificationSource = "fresh"; newWrote = true },
        )
        assertTrue(newWrote)
        assertEquals("fresh", state.readIfCurrent(gattB, 2L) { it.notificationSource })
        assertNull(state.readIfCurrent(gattA, 1L) { it.notificationSource })
    }

    @Test
    fun openReplacesPayloadSoStaleReferenceIsDetached() {
        val state = SessionScopedState<FakeGatt>()
        val gattA = FakeGatt("A")

        state.open(gattA, 1L)
        val first = state.readIfCurrent(gattA, 1L) { it }!!
        state.writeIfCurrent(gattA, 1L) { it.notificationSource = "v1" }

        // 同一个 gatt 开新会话（号不同），payload 应被替换
        state.open(gattA, 2L)
        assertNull("旧号不再有效", state.readIfCurrent(gattA, 1L) { it })
        val second = state.readIfCurrent(gattA, 2L) { it }!!
        assertFalse("新 payload 应是空的，不继承旧值", second === first)
        assertNull(state.readIfCurrent(gattA, 2L) { it.notificationSource })
        // 旧引用仍可读写，但已脱离容器
        assertEquals("v1", first.notificationSource)
    }

    @Test
    fun isCurrentReflectsOnlyTheCurrentSession() {
        val state = SessionScopedState<FakeGatt>()
        val gattA = FakeGatt("A")
        val gattB = FakeGatt("B")

        state.open(gattA, 1L)
        assertTrue(state.isCurrent(gattA, 1L))
        assertFalse(state.isCurrent(gattB, 1L))

        state.open(gattB, 2L)
        assertFalse("旧会话已失效", state.isCurrent(gattA, 1L))
        assertTrue(state.isCurrent(gattB, 2L))

        state.close()
        assertFalse(state.isCurrent(gattB, 2L))
    }

    @Test
    fun threadInterleavingStaleWriteIsRejected() {
        val state = SessionScopedState<FakeGatt>()
        val gattA = FakeGatt("A")
        val gattB = FakeGatt("B")
        val newSessionStarted = java.util.concurrent.CountDownLatch(1)

        state.open(gattA, 1L)

        lateinit var writer: Thread
        writer = Thread {
            // 模拟旧回调在"恢复后"才去写；此时新会话必然已经建立
            newSessionStarted.await()
            Thread.sleep(50)
            val allowed = state.writeIfCurrent(gattA, 1L) { it.notificationSource = "stale" }
            assertFalse("跨线程：旧会话迟到写入必须被拒绝", allowed)
        }
        writer.start()

        // 主线程：开新会话
        state.open(gattB, 2L)
        newSessionStarted.countDown()
        state.writeIfCurrent(gattB, 2L) { it.notificationSource = "fresh" }

        writer.join(5_000)
        assertEquals("fresh", state.readIfCurrent(gattB, 2L) { it.notificationSource })
        assertNull(state.readIfCurrent(gattA, 1L) { it.notificationSource })
    }

    @Test
    fun delayedReadyTrueForStaleSessionIsDiscardedWhenNewSessionOpens() {
        // 复刻生产里的延迟投递 setReady(true)：onDescriptorWrite 在订阅完成后 post 一个
        // 「执行那一刻再核 isCurrent」的回调。若旧会话延迟回调执行前新会话已建立，
        // 该回调必须因 isCurrent 失效而被丢弃，不能把新会话的 fetcher 标成 ready。
        val state = SessionScopedState<FakeGatt>()
        val gattA = FakeGatt("A")
        val gattB = FakeGatt("B")
        var readyCalled = false
        state.open(gattA, 1L)
        val delayedSetReadyTrue = { if (state.isCurrent(gattA, 1L)) readyCalled = true }
        // 延迟执行前新会话建立
        state.open(gattB, 2L)
        // 旧会话的延迟回调此刻执行：isCurrent(A) 已失效 → 不得标 ready
        delayedSetReadyTrue()
        assertFalse("旧会话延迟 setReady(true) 不得污染新会话", readyCalled)
        // 新会话自己的延迟 setReady(true) 应生效
        val delayedForB = { if (state.isCurrent(gattB, 2L)) readyCalled = true }
        delayedForB()
        assertTrue("新会话的 setReady(true) 应生效", readyCalled)
    }
}
