package com.shuangqiao.ancsdetector.history

import com.shuangqiao.ancsdetector.ancs.ResolvedAncsNotification
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class HistoryRepositoryTest {
    private lateinit var directory: File
    private lateinit var scope: CoroutineScope
    private val clock = FixedClock(123_456L)

    @Before
    fun setUp() {
        directory = Files.createTempDirectory("shuangqiao-repository-").toFile()
        scope = CoroutineScope(Job() + Dispatchers.Unconfined)
    }

    @After
    fun tearDown() {
        scope.cancel()
        directory.deleteRecursively()
    }

    @Test
    fun `records an otp and exposes it through state flow`() {
        val repository = repository()

        repository.record(resolved(otp = "246813"))

        val record = repository.records.value.single()
        assertEquals("246813", record.otp)
        assertEquals(HistoryKind.OTP, record.kind)
        assertEquals(clock.nowMillis(), record.timestampMillis)
    }

    @Test
    fun `records ordinary sms and unknown apps instead of filtering them out`() {
        val repository = repository()

        repository.record(resolved(appId = "com.apple.MobileSMS", title = "10086", otp = null))
        repository.record(resolved(appId = "com.douban.frodo", title = "豆瓣", otp = "135790"))

        assertEquals(2, repository.records.value.size)
        assertTrue(repository.records.value.any { it.appIdentifier == "com.apple.MobileSMS" && it.kind == HistoryKind.MESSAGE })
        assertEquals("豆瓣", repository.records.value.first { it.appIdentifier == "com.douban.frodo" }.source)
    }

    @Test
    fun `combines subtitle and message into the stored body`() {
        val repository = repository()

        repository.record(resolved(subtitle = "副标题", message = "完整正文"))

        assertEquals("副标题\n完整正文", repository.records.value.single().body)
    }

    @Test
    fun `identical notifications receive different uuid history ids`() {
        val repository = repository()
        val notification = resolved()

        repository.record(notification)
        repository.record(notification)

        val records = repository.records.value
        assertEquals(2, records.size)
        assertNotEquals(records[0].id, records[1].id)
    }

    @Test
    fun `copy otp uses injected copier and missing ids do not invoke it`() {
        var copied: String? = null
        var calls = 0
        val repository = repository { value ->
            calls += 1
            copied = value
            true
        }
        repository.record(resolved(otp = "864209"))
        val id = repository.records.value.single().id

        assertTrue(repository.copyOtp(id))
        assertEquals("864209", copied)
        assertEquals(1, calls)
        assertFalse(repository.copyOtp("missing"))
        assertEquals(1, calls)
    }

    @Test
    fun `default copier is a safe no op and messages without otp cannot be copied`() {
        val repository = repository()
        repository.record(resolved(otp = "246813"))
        val otpId = repository.records.value.single().id
        repository.record(resolved(appId = "com.tencent.xin", otp = null))
        val messageId = repository.records.value.first { it.otp == null }.id

        assertFalse(repository.copyOtp(otpId))
        assertFalse(repository.copyOtp(messageId))
    }

    @Test
    fun `persisted records load into a new repository instance`() {
        val first = repository()
        first.record(resolved(appId = "com.apple.MobileSMS", title = "豆瓣", otp = "975310"))
        first.record(resolved(appId = "com.tencent.xin", title = "项目群", otp = null))

        val restarted = repository()
        restarted.loadFromDisk()

        assertEquals(2, restarted.records.value.size)
        assertEquals(setOf("豆瓣", "项目群"), restarted.records.value.map { it.source }.toSet())
    }

    @Test
    fun `source resolver uses title first then known label bundle tail and other fallback`() {
        assertEquals("豆瓣", HistorySourceResolver.derive("com.apple.MobileSMS", " 豆瓣 "))
        assertEquals("短信", HistorySourceResolver.derive("com.apple.MobileSMS", ""))
        assertEquals("微信", HistorySourceResolver.derive("com.tencent.xin", ""))
        assertEquals("now", HistorySourceResolver.derive("com.unknown.now", ""))
        assertEquals("其他", HistorySourceResolver.derive("", ""))
    }

    private fun repository(
        copier: (String) -> Boolean = { false },
    ) = HistoryRepository(
        storage = HistoryStorage(directory),
        scope = scope,
        otpCopier = copier,
        clock = clock,
    )

    private fun resolved(
        appId: String = "com.apple.MobileSMS",
        title: String = "豆瓣",
        subtitle: String = "",
        message: String = "测试通知",
        otp: String? = "246813",
    ) = ResolvedAncsNotification(
        notificationUid = 1L,
        appIdentifier = appId,
        title = title,
        subtitle = subtitle,
        message = message,
        otp = otp,
    )

    private class FixedClock(private val value: Long) : Clock {
        override fun nowMillis(): Long = value
    }
}
