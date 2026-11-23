package com.shuangqiao.ancsdetector.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 待核对线索的编码/解码：单条损坏不得抹掉其它设备，写失败必须如实返回。 */
class PreferencesPairingVerificationClueStoreTest {

    private class FakeStringPreferences : StringPreferences {
        val values = mutableMapOf<String, String?>()
        var writesSucceed = true

        override fun getString(key: String): String? = values[key]

        override fun putString(key: String, value: String?) {
            values[key] = value
        }

        override fun remove(vararg keys: String) {
            keys.forEach { values.remove(it) }
        }

        override fun putStringBlocking(key: String, value: String?): Boolean {
            if (!writesSucceed) return false
            values[key] = value
            return true
        }
    }

    @Test
    fun `round trip keeps address timing and bond none evidence`() {
        val store = PreferencesPairingVerificationClueStore(FakeStringPreferences())
        val clue = PairingVerificationClue(
            address = "AA:BB:CC:DD:EE:FF",
            wishVersion = 42L,
            firstObservedMillis = 1_000L,
            lastCheckedMillis = 5_000L,
            checks = 3,
            bondNoneObserved = true,
        )

        assertTrue(store.write(listOf(clue)))
        val restored = store.read().single()

        assertEquals(clue.address, restored.address)
        assertEquals(clue.firstObservedMillis, restored.firstObservedMillis)
        assertEquals(clue.lastCheckedMillis, restored.lastCheckedMillis)
        assertEquals(clue.checks, restored.checks)
        assertTrue(restored.bondNoneObserved)
        // 代次不落盘：恢复时由仓库用当前代次重新锚定。
        assertEquals(0L, restored.wishVersion)
    }

    @Test
    fun `corrupted record only drops itself`() {
        val prefs = FakeStringPreferences()
        prefs.values["pairing_verification_clues"] =
            "AA:BB:CC:DD:EE:FF|1000|2000|1|1;garbage;11:22:33:44:55:66|3000|4000|0|0"
        val store = PreferencesPairingVerificationClueStore(prefs)

        val restored = store.read()

        assertEquals(2, restored.size)
        assertEquals(listOf("AA:BB:CC:DD:EE:FF", "11:22:33:44:55:66"), restored.map { it.address })
    }

    @Test
    fun `duplicate address keeps the strong evidence`() {
        val prefs = FakeStringPreferences()
        prefs.values["pairing_verification_clues"] =
            "AA:BB:CC:DD:EE:FF|1000|0|0|0;AA:BB:CC:DD:EE:FF|2000|0|0|1"
        val store = PreferencesPairingVerificationClueStore(prefs)

        val restored = store.read().single()

        assertTrue(restored.bondNoneObserved)
    }

    @Test
    fun `missing key reads as empty and empty write clears it`() {
        val prefs = FakeStringPreferences()
        val store = PreferencesPairingVerificationClueStore(prefs)

        assertEquals(emptyList<PairingVerificationClue>(), store.read())

        assertTrue(store.write(listOf(PairingVerificationClue(address = "AA:BB:CC:DD:EE:FF"))))
        assertTrue(store.write(emptyList()))
        assertNull(prefs.values["pairing_verification_clues"])
    }

    @Test
    fun `write failure is reported to the caller`() {
        val prefs = FakeStringPreferences().apply { writesSucceed = false }
        val store = PreferencesPairingVerificationClueStore(prefs)

        assertEquals(false, store.write(listOf(PairingVerificationClue(address = "AA:BB:CC:DD:EE:FF"))))
    }
}
