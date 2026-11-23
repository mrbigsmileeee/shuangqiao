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
        nextUid = 1000L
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
    fun `identical notifications with distinct uids receive different history ids`() {
        val repository = repository()

        repository.record(resolved(uid = 1L))
        repository.record(resolved(uid = 2L))

        val records = repository.records.value
        assertEquals(2, records.size)
        assertNotEquals(records[0].id, records[1].id)
    }

    @Test
    fun `same uid in different notification instances creates separate records`() {
        val repo = repository()
        repo.record(resolved(uid = 7L, message = "first").copy(notificationInstanceId = "instance-a"))
        repo.record(resolved(uid = 7L, message = "second").copy(notificationInstanceId = "instance-b"))
        assertEquals(2, repo.records.value.size)
        assertTrue(repo.records.value.any { it.body == "first" })
        assertTrue(repo.records.value.any { it.body == "second" })
    }

    @Test
    fun `deleted record mapping does not swallow later notification`() {
        val repo = repository()
        val item = resolved(uid = 7L).copy(notificationInstanceId = "instance-a")
        repo.record(item)
        repo.delete(repo.records.value.single().id)
        repo.record(item)
        assertEquals(1, repo.records.value.size)
    }

    @Test
    fun `cleared history does not swallow later notification`() {
        val repo = repository()
        val item = resolved(uid = 7L).copy(notificationInstanceId = "instance-a")
        repo.record(item)
        repo.clearAll()
        repo.record(item)
        assertEquals(1, repo.records.value.size)
    }
    @Test
    fun `modified event for the same uid merges into one record keeping id and pin`() {
        val repository = repository()

        // iOS 对同一条通知先发 ADDED，再发 MODIFIED 补全正文：必须合并为一条，不能重复入库。
        repository.record(resolved(uid = 7L, message = "", otp = null))
        val firstId = repository.records.value.single().id
        repository.setPinned(firstId, true)

        repository.record(
            resolved(uid = 7L, title = "豆瓣", message = "您的验证码是 975310，请勿泄露", otp = "975310"),
        )

        val record = repository.records.value.single()
        assertEquals(firstId, record.id)
        assertEquals("975310", record.otp)
        assertEquals(HistoryKind.OTP, record.kind)
        assertTrue(record.body.contains("975310"))
        assertTrue(record.pinned)
    }

    @Test
    fun `distinct uids with identical content are both kept`() {
        val repository = repository()

        repository.record(resolved(uid = 100L))
        repository.record(resolved(uid = 101L))

        assertEquals(2, repository.records.value.size)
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
    fun `clear all erases in-memory records and disk persistence`() {
        val repository = repository()
        repository.record(resolved(appId = "com.apple.MobileSMS", otp = "975310"))
        repository.record(resolved(appId = "com.tencent.xin", otp = null))
        assertEquals(2, repository.records.value.size)

        repository.clearAll()

        assertTrue(repository.records.value.isEmpty())

        val restarted = repository()
        restarted.loadFromDisk()
        assertTrue(restarted.records.value.isEmpty())
    }

    @Test
    fun `delete removes a single record and persists the change`() {
        val repository = repository()
        repository.record(resolved(appId = "com.apple.MobileSMS", title = "豆瓣", otp = "975310"))
        repository.record(resolved(appId = "com.tencent.xin", title = "项目群", otp = null))
        val droppedId = repository.records.value.first { it.appIdentifier == "com.tencent.xin" }.id
        val keptId = repository.records.value.first { it.appIdentifier == "com.apple.MobileSMS" }.id

        repository.delete(droppedId)

        assertEquals(listOf(keptId), repository.records.value.map { it.id })
        val restarted = repository()
        restarted.loadFromDisk()
        assertEquals(listOf(keptId), restarted.records.value.map { it.id })
    }

    @Test
    fun `setPinned toggles the pinned flag and persists it`() {
        val repository = repository()
        repository.record(resolved(appId = "com.apple.MobileSMS", title = "豆瓣", otp = "975310"))
        val id = repository.records.value.single().id

        repository.setPinned(id, true)
        assertTrue(repository.records.value.single().pinned)

        val restarted = repository()
        restarted.loadFromDisk()
        assertTrue(restarted.records.value.single().pinned)

        repository.setPinned(id, false)
        assertFalse(repository.records.value.single().pinned)
    }

    @Test
    fun `source resolver uses title first then known label bundle tail and other fallback`() {
        assertEquals("豆瓣", HistorySourceResolver.derive("com.apple.MobileSMS", " 豆瓣 "))
        assertEquals("短信", HistorySourceResolver.derive("com.apple.MobileSMS", ""))
        assertEquals("微信", HistorySourceResolver.derive("com.tencent.xin", ""))
        assertEquals("now", HistorySourceResolver.derive("com.unknown.now", ""))
        assertEquals("其他", HistorySourceResolver.derive("", ""))
    }

    @Test
    fun `persistence failure is reported without leaking notification content`() {
        // H1：HistoryStorage.write 返回 false 时必须通知上层，且失败原因不得包含正文/验证码。
        val unwritable = Files.createTempFile("shuangqiao-blocked-", ".tmp").toFile()
        val failures = mutableListOf<Throwable>()
        val repository = HistoryRepository(
            storage = HistoryStorage(unwritable),
            scope = scope,
            otpCopier = { false },
            clock = clock,
            onPersistenceFailure = { failures += it },
        )

        repository.record(resolved(message = "您的验证码是 246813，请勿泄露"))

        assertEquals(1, failures.size)
        val message = failures.single().message.orEmpty()
        assertFalse(message.contains("246813"))
        assertFalse(message.contains("验证码"))
        // 内存态不受影响：记录仍在列表里，只是磁盘没写成。
        assertEquals(1, repository.records.value.size)
    }

    @Test
    fun `successful persistence does not report a failure`() {
        val failures = mutableListOf<Throwable>()
        val repository = HistoryRepository(
            storage = HistoryStorage(directory),
            scope = scope,
            otpCopier = { false },
            clock = clock,
            onPersistenceFailure = { failures += it },
        )

        repository.record(resolved())

        assertTrue(failures.isEmpty())
    }

    private fun repository(
        copier: (String) -> Boolean = { false },
    ) = HistoryRepository(
        storage = HistoryStorage(directory),
        scope = scope,
        otpCopier = copier,
        clock = clock,
    )

    private var nextUid = 1000L

    private fun resolved(
        appId: String = "com.apple.MobileSMS",
        title: String = "豆瓣",
        subtitle: String = "",
        message: String = "测试通知",
        otp: String? = "246813",
        uid: Long = nextUid++,
    ) = ResolvedAncsNotification(
        notificationUid = uid,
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
