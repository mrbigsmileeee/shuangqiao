package com.shuangqiao.ancsdetector.privacy

import com.shuangqiao.ancsdetector.history.Clock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class OtpVisibilityPolicyTest {
    private class FakeClock(var now: Long = 0L) : Clock {
        override fun nowMillis(): Long = now
    }

    private val clock = FakeClock()
    private val policy = OtpVisibilityPolicy(clock)

    @Test
    fun `defaults to masked placeholder when privacy is enabled`() {
        assertEquals(OtpVisibilityPolicy.MASKED_PLACEHOLDER, policy.displayText("123456", privacyEnabled = true))
    }

    @Test
    fun `manual reveal shows plaintext for five seconds then masks again`() {
        policy.reveal(OtpVisibilityPolicy.LATEST_KEY)
        clock.now += 4_999
        assertEquals("123456", policy.displayText("123456", privacyEnabled = true))
        clock.now += 1
        assertEquals(OtpVisibilityPolicy.MASKED_PLACEHOLDER, policy.displayText("123456", privacyEnabled = true))
    }

    @Test
    fun `disabled privacy always shows plaintext`() {
        assertEquals("123456", policy.displayText("123456", privacyEnabled = false))
        policy.reveal("row")
        assertEquals("654321", policy.displayText("654321", privacyEnabled = false, key = "row"))
    }

    @Test
    fun `null and blank otp are returned unchanged`() {
        assertNull(policy.displayText(null, privacyEnabled = true))
        assertEquals("", policy.displayText("", privacyEnabled = true))
    }

    @Test
    fun `reveal duration is injectable`() {
        val quick = OtpVisibilityPolicy(clock, revealDurationMillis = 1_000L)
        quick.reveal("row")
        clock.now += 999
        assertEquals("123456", quick.displayText("123456", privacyEnabled = true, key = "row"))
        clock.now += 1
        assertEquals(OtpVisibilityPolicy.MASKED_PLACEHOLDER, quick.displayText("123456", privacyEnabled = true, key = "row"))
    }

    @Test
    fun `history row reveals on first expansion and masks after the window`() {
        assertEquals(
            OtpVisibilityPolicy.MASKED_PLACEHOLDER,
            policy.displayTextForRow("id-1", "123456", expanded = false, privacyEnabled = true),
        )
        assertEquals(
            "123456",
            policy.displayTextForRow("id-1", "123456", expanded = true, privacyEnabled = true),
        )
        clock.now += 5_000
        assertEquals(
            OtpVisibilityPolicy.MASKED_PLACEHOLDER,
            policy.displayTextForRow("id-1", "123456", expanded = true, privacyEnabled = true),
        )
    }

    @Test
    fun `collapsing and re-expanding a row starts a new window`() {
        policy.displayTextForRow("id-1", "123456", expanded = true, privacyEnabled = true)
        clock.now += 6_000
        assertEquals(
            OtpVisibilityPolicy.MASKED_PLACEHOLDER,
            policy.displayTextForRow("id-1", "123456", expanded = true, privacyEnabled = true),
        )
        assertEquals(
            OtpVisibilityPolicy.MASKED_PLACEHOLDER,
            policy.displayTextForRow("id-1", "123456", expanded = false, privacyEnabled = true),
        )
        assertEquals(
            "123456",
            policy.displayTextForRow("id-1", "123456", expanded = true, privacyEnabled = true),
        )
    }

    @Test
    fun `millis until next mask reports remaining window and clears after expiry`() {
        assertNull(policy.millisUntilNextMask())
        policy.reveal("row")
        clock.now += 2_000
        assertEquals(3_000L, policy.millisUntilNextMask())
        clock.now += 3_000
        assertNull(policy.millisUntilNextMask())
    }

    @Test
    fun `reveal state is tracked per key`() {
        policy.reveal("row")
        assertFalse(policy.isRevealed(OtpVisibilityPolicy.LATEST_KEY))
        assertEquals(
            OtpVisibilityPolicy.MASKED_PLACEHOLDER,
            policy.displayText("123456", privacyEnabled = true, key = OtpVisibilityPolicy.LATEST_KEY),
        )
        assertEquals("123456", policy.displayText("123456", privacyEnabled = true, key = "row"))
    }

    @Test
    fun `clear hides every key`() {
        policy.reveal(OtpVisibilityPolicy.LATEST_KEY)
        policy.reveal("row")
        policy.clear()
        assertEquals(
            OtpVisibilityPolicy.MASKED_PLACEHOLDER,
            policy.displayText("123456", privacyEnabled = true, key = OtpVisibilityPolicy.LATEST_KEY),
        )
        assertEquals(
            OtpVisibilityPolicy.MASKED_PLACEHOLDER,
            policy.displayText("123456", privacyEnabled = true, key = "row"),
        )
    }
}