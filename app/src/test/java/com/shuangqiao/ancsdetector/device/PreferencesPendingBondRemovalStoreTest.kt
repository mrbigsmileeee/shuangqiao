package com.shuangqiao.ancsdetector.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 待核对解绑记录的落盘格式、逐条容错与「代次不落盘」约束。 */
class PreferencesPendingBondRemovalStoreTest {
    private val preferences = InMemoryStringPreferences()

    private fun store() = PreferencesPendingBondRemovalStore(preferences)

    @Test
    fun `empty store reads back as empty`() {
        assertTrue(store().read().isEmpty())
    }

    @Test
    fun `records round trip with their deferred debt flag`() {
        store().write(
            listOf(
                PendingBondRemoval("AA:BB:CC:DD:EE:FF", wishVersion = 7, deferredReconnect = true),
                PendingBondRemoval("11:22:33:44:55:66", wishVersion = 7, deferredReconnect = false),
            ),
        )

        val restored = store().read()

        assertEquals(2, restored.size)
        assertEquals("AA:BB:CC:DD:EE:FF", restored[0].address)
        assertTrue(restored[0].deferredReconnect)
        assertEquals("11:22:33:44:55:66", restored[1].address)
        assertFalse(restored[1].deferredReconnect)
    }

    @Test
    fun `the uncertain cause and its timestamp survive a round trip`() {
        // fix9 P1-2：两种方向相反的不确定必须能跨进程保留。
        // 丢了成因，重启后就会把「系统还在异步删」当成「删失败」提前收口；
        // 丢了时刻，期限会重新计时，记录因此永远不到期。
        store().write(
            listOf(
                PendingBondRemoval(
                    "AA:BB:CC:DD:EE:FF",
                    0L,
                    deferredReconnect = true,
                    certainty = PendingBondCertainty.AWAITING,
                    uncertainSinceMillis = 1_700_000_000_000L,
                ),
                PendingBondRemoval(
                    "11:22:33:44:55:66",
                    0L,
                    deferredReconnect = true,
                    certainty = PendingBondCertainty.CONTRADICTED,
                ),
            ),
        )

        val restored = store().read()
        val awaiting = restored.first { it.address.startsWith("AA") }
        assertEquals(PendingBondCertainty.AWAITING, awaiting.certainty)
        assertEquals(1_700_000_000_000L, awaiting.uncertainSinceMillis)
        assertEquals(
            PendingBondCertainty.CONTRADICTED,
            restored.first { it.address.startsWith("11") }.certainty,
        )
    }

    @Test
    fun `an old two field record still decodes as a settled one`() {
        // 升级前写下的 `地址|0/1` 不能因为格式变化被整体丢掉。
        preferences.putString("pending_bond_removals", "AA:BB:CC:DD:EE:FF|1")

        val restored = store().read().single()

        assertTrue(restored.deferredReconnect)
        assertEquals(PendingBondCertainty.SETTLED, restored.certainty)
    }

    @Test
    fun `a failed blocking write is reported instead of silently succeeding`() {
        // fix9 P1-4：写失败必须能被上层看见，否则会在「没有恢复依据」的状态下继续删配对。
        val failing = object : StringPreferences {
            override fun getString(key: String): String? = null
            override fun putString(key: String, value: String?) = Unit
            override fun remove(vararg keys: String) = Unit
            override fun putStringBlocking(key: String, value: String?): Boolean = false
        }

        assertFalse(
            PreferencesPendingBondRemovalStore(failing)
                .write(listOf(PendingBondRemoval("AA:BB:CC:DD:EE:FF", 0L, true))),
        )
    }

    @Test
    fun `a successful blocking write reports success`() {
        val recording = RecordingPreferences()

        assertTrue(
            PreferencesPendingBondRemovalStore(recording)
                .write(listOf(PendingBondRemoval("AA:BB:CC:DD:EE:FF", 0L, true))),
        )
    }

    @Test
    fun `writing goes through the blocking path so it survives an immediate kill`() {
        // fix8 P1-4：这条记录的全部价值就是「写完立刻被杀也不丢」，
        // 必须走同步写入而不是异步的 apply()。
        val recording = RecordingPreferences()
        PreferencesPendingBondRemovalStore(recording)
            .write(listOf(PendingBondRemoval("AA:BB:CC:DD:EE:FF", 0L, true)))

        assertEquals(1, recording.blockingWrites)
        assertEquals(0, recording.asyncWrites)
    }

    @Test
    fun `process internal wish version is never persisted`() {
        // 代次是进程内单调量，跨进程复用无意义且会把新意愿误判成旧的。
        store().write(listOf(PendingBondRemoval("AA:BB:CC:DD:EE:FF", wishVersion = 42, deferredReconnect = true)))

        assertEquals(0L, store().read().single().wishVersion)
    }

    @Test
    fun `writing an empty list clears the entry`() {
        store().write(listOf(PendingBondRemoval("AA:BB:CC:DD:EE:FF", 0L, true)))
        store().write(emptyList())

        assertTrue(store().read().isEmpty())
        assertNull(preferences.getString("pending_bond_removals"))
    }

    @Test
    fun `a corrupted record only drops itself`() {
        // 一条脏数据不得抹掉其他设备的欠账，否则用户会永久漏连。
        preferences.putString(
            "pending_bond_removals",
            "AA:BB:CC:DD:EE:FF|1;garbage;|1;11:22:33:44:55:66|0",
        )

        val restored = store().read()

        assertEquals(2, restored.size)
        assertTrue(restored.any { it.address == "AA:BB:CC:DD:EE:FF" && it.deferredReconnect })
        assertTrue(restored.any { it.address == "11:22:33:44:55:66" && !it.deferredReconnect })
    }

    @Test
    fun `duplicate addresses collapse keeping the debt carrying record`() {
        preferences.putString("pending_bond_removals", "AA:BB:CC:DD:EE:FF|0;aa:bb:cc:dd:ee:ff|1")

        val restored = store().read()

        assertEquals(1, restored.size)
        assertTrue(restored.single().deferredReconnect)
    }

    private class InMemoryStringPreferences : StringPreferences {
        private val values = mutableMapOf<String, String?>()

        override fun getString(key: String): String? = values[key]

        override fun putString(key: String, value: String?) {
            values[key] = value
        }

        override fun remove(vararg keys: String) {
            keys.forEach { values.remove(it) }
        }
    }

    /** 只用来观察存储实现到底走了同步写入还是异步写入。 */
    private class RecordingPreferences : StringPreferences {
        var asyncWrites = 0
            private set
        var blockingWrites = 0
            private set

        override fun getString(key: String): String? = null

        override fun putString(key: String, value: String?) {
            asyncWrites += 1
        }

        override fun putStringBlocking(key: String, value: String?): Boolean {
            blockingWrites += 1
            return true
        }

        override fun remove(vararg keys: String) = Unit
    }
}
