package com.shuangqiao.ancsdetector.bluetooth

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 源码策略：连接身份的**绑定位置**必须正确。
 *
 * 这些不是行为测试（真实 GATT 回调时序无法在 JVM 里造），而是把两轮复审定下来的硬约束钉在源码上，
 * 防止以后有人"顺手"改回更松的写法：
 * 1. 回调只用一次快照读取拿身份，不许再出现 `isActive(gatt)` 后再读全局计数器；
 * 2. 撤销会话时的「核对归属 → 推进号 → 清共享状态」必须整段在同一把锁内（`closeIfCurrent`），
 *    旧 gatt 的收尾不许清掉新会话的特征值与 fetcher 状态；
 * 3. 终态事件（Failed / PairingFailed / Disconnected）必须带**撤销后**的实时号，
 *    否则仓库会把它们判成旧会话事件丢弃，失败就永远排不进重试；
 * 4. 会话登记（`openWith`）必须和 `connectGatt()` 在同一把锁内，不能让早到的回调被当成旧会话。
 */
class AncsGattClientSessionBindingTest {

    private val client = sourceFile(
        "java/com/shuangqiao/ancsdetector/bluetooth/AncsGattClient.kt",
    ).readText()

    @Test
    fun everyCallbackTakesItsIdentityFromOneSnapshotRead() {
        // 三个 GATT 回调都以同一种方式开局：一次读取同时判定活动性与号
        val openings = Regex("val session = sessions\\.snapshotFor\\(gatt\\)\\?\\.id \\?: return")
            .findAll(client)
            .count()
        assertEquals(3, openings)

        // 回调里不再出现"先查活动性、再读号"的写法（KDoc 里作为反例引用不算）
        val offending = client.lines().filter {
            it.contains("val session = sessionSequence") && !it.trimStart().startsWith("*")
        }
        assertTrue("代码里不许再出现现读全局号的写法：$offending", offending.isEmpty())
        assertFalse(client.contains("private var sessionSequence"))
        // isActive 也基于同一快照，不再单独比对 activeGatt
        assertTrue(client.contains("private fun isActive(gatt: BluetoothGatt): Boolean = sessions.snapshotFor(gatt) != null"))
    }

    @Test
    fun revokingAnOldGattCannotWipeTheNewSessionsCharacteristics() {
        val start = client.indexOf("private fun revokeIfCurrent(gatt: BluetoothGatt): Long?")
        assertTrue(start >= 0)
        val end = client.indexOf("private fun closeActiveGatt", start)
        val body = client.substring(start, end)

        // 归属核对、推进号、清共享状态必须在同一个 closeIfCurrent 调用的 lambda 里
        val gateIndex = body.indexOf("sessions.closeIfCurrent(gatt) {")
        val clearIndex = body.indexOf("clearCharacteristics()")
        val detachIndex = body.indexOf("activeGatt = null")
        val readyIndex = body.indexOf("attributeFetcher.setReady(false)")
        assertTrue(gateIndex >= 0)
        assertTrue(clearIndex > gateIndex)
        assertTrue(detachIndex > gateIndex)
        assertTrue(readyIndex > gateIndex)
        // gatt.close() 刻意留在锁外（各调用点自己收尾），不许混进这段原子区间
        assertFalse("gatt.close() 必须在锁外", body.contains("gatt.close()"))
    }

    @Test
    fun terminalEventsCarryThePostRevocationSessionId() {
        // 三处终态收尾都先拿撤销后的实时号，再决定是否发事件
        assertEquals(
            "fail / pairingFailed / 远端断线都必须先 revokeIfCurrent 再发事件",
            3,
            Regex("val liveId = revokeIfCurrent\\(gatt\\)").findAll(client).count(),
        )
        assertEquals(
            "每处都要有「撤销不到我 → 不发事件」的守卫",
            3,
            Regex("if \\(liveId == null\\) \\{").findAll(client).count(),
        )
        // 终态事件用 liveId，不许再用调用方手里那个"收尾之前"的旧号
        assertTrue(client.contains("transition(AncsConnectionState.Failed(message), liveId)"))
        assertTrue(client.contains("transition(AncsConnectionState.PairingFailed, liveId)"))
        assertTrue(
            client.contains(
                "transition(AncsConnectionState.Disconnected(\"remote device closed\", statusCode = status), liveId)",
            ),
        )
        // 收尾前捕获的 session 不许再传给 fail/pairingFailed（那会让仓库丢弃终态事件）
        val staleArgs = Regex("(?:fail|pairingFailed)\\(gatt[^\\n]*?, session\\)").findAll(client).count()
        assertEquals("终态事件不许带收尾前的旧会话号", 0, staleArgs)
    }

    @Test
    fun sessionIsRegisteredInsideTheSameLockAsGattCreation() {
        val connectStart = client.indexOf("fun connect(device: BluetoothDevice, autoConnect: Boolean = false)")
        assertTrue(connectStart >= 0)
        val connectEnd = client.indexOf("fun disconnect()", connectStart)
        val body = client.substring(connectStart, connectEnd)

        // 创建与登记同锁：openWith { ... connectGatt ... activeGatt = created ... }，之后才发 Connecting
        val openIndex = body.indexOf("sessions.openWith(")
        val createIndex = body.indexOf("device.connectGatt(")
        val attachIndex = body.indexOf("activeGatt = created")
        val transitionIndex = body.indexOf("transition(AncsConnectionState.Connecting")
        assertTrue(openIndex >= 0)
        assertTrue(createIndex > openIndex)
        assertTrue(attachIndex > createIndex)
        assertTrue(transitionIndex > attachIndex)
        // lambda 必须在发 Connecting 之前闭合：登记完成才允许把这条会话告诉仓库
        assertTrue(body.substring(attachIndex, transitionIndex).contains("}"))
        // 不再有"先 connectGatt 返回值、再登记"的旧写法
        assertEquals(0, Regex("sessions\\.open\\(gatt\\)").findAll(body).count())
    }

    @Test
    fun sharedStateIsBoundToTheSessionAndGuardedOnEveryWrite() {
        // 四个共享字段（notificationSource/dataSource/controlPoint/subscriptionPlan）已收进
        // SessionScopedState，不再有顶层的可变字段。
        assertFalse(client.contains("private var subscriptionPlan"))
        assertFalse(client.contains("private var notificationSource"))
        assertTrue(client.contains("private val sessionState = SessionScopedState<BluetoothGatt>()"))

        // 会话专属状态与"登记会话"在同一把锁内绑定（openWith 的 onOpened 里 open）
        assertTrue(client.contains("onOpened = { sessionState.open(it.gatt, it.id); readyGeneration++ }"))

        // onServicesDiscovered 与 onDescriptorWrite 在进入主体前，都先 readIfCurrent 复核会话身份；
        // 旧回调迟到时返回 null 直接丢弃，不会写进新会话的共享状态。
        assertEquals(
            "两个写共享状态的回调都要先 readIfCurrent(gatt, session) 复核",
            2,
            Regex("val p = sessionState\\.readIfCurrent\\(gatt, session\\) \\{ it \\} \\?: return").findAll(client).count(),
        )

        // setReady(true) 是延迟投递：执行那一刻还要再核一次，避免旧回调把 fetcher 标成 ready
        assertTrue(
            client.contains("if (sessionState.isCurrent(gatt, session)) attributeFetcher.setReady(true)"),
        )

        // clearCharacteristics 清空的是会话专属状态（sessionState.close()），不再逐项置 null 顶层字段
        val clearStart = client.indexOf("private fun clearCharacteristics()")
        assertTrue(clearStart >= 0)
        val clearEnd = client.indexOf("private fun writeControlPoint", clearStart)
        val clearBody = client.substring(clearStart, clearEnd)
        assertTrue(clearBody.contains("sessionState.close()"))
        assertFalse(clearBody.contains("notificationSource = null"))
        assertFalse(clearBody.contains("subscriptionPlan = null"))
    }

    @Test
    fun delayedSetReadyFalseIsAlsoGuardedAgainstStaleSessions() {
        // setReady(true) 已用 isCurrent 复核（上一条测试锁定）。setReady(false) 在会话撤销/关闭时
        // 延迟投递，也必须复核「自撤销后没有新会话打开」，否则共享的 attributeFetcher 会被旧会话
        // 的收尾误标成未就绪。生产用 readyGeneration 代次判据。
        val count = Regex("if \\(readyGeneration == gen\\) attributeFetcher\\.setReady\\(false\\)")
            .findAll(client).count()
        assertEquals("撤销/关闭两处延迟 setReady(false) 都必须经代次复核", 2, count)
        // 代次在每次会话 open（onOpened）时自增，作为「有新会话打开」的判据
        assertTrue(
            client.contains("onOpened = { sessionState.open(it.gatt, it.id); readyGeneration++ }"),
        )
    }

    private fun sourceFile(relativePath: String): File {
        val moduleRelative = File("src/main/$relativePath")
        return if (moduleRelative.exists()) moduleRelative else File("app/src/main/$relativePath")
    }
}
