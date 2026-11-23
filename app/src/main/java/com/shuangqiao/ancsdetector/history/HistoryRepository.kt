package com.shuangqiao.ancsdetector.history

import android.content.Context
import com.shuangqiao.ancsdetector.ancs.ResolvedAncsNotification
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class HistoryRepository(
    private val storage: HistoryStorage,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val otpCopier: (String) -> Boolean = { false },
    private val clock: Clock = SystemClockImpl,
    /**
     * 历史持久化失败时的观察回调（H1 修复）。
     *
     * [HistoryStorage.write] 返回 false（目录创建失败 / 编码失败 / 临时文件写入失败 /
     * 原子替换失败）或协程内部抛异常时触发，供上层做「保存失败」提示或健康上报。
     * 回调只携带失败原因，**绝不携带通知正文 / 验证码**（隐私契约 #11/#15）。
     */
    private val onPersistenceFailure: (Throwable) -> Unit = {},
) {
    private val store = HistoryStore(clock)
    private val revision = AtomicLong(0L)
    private val mutableRecords = MutableStateFlow<List<HistoryRecord>>(emptyList())

    /**
     * 最近一次解析成功的通知实例标识 → 已入库记录的 id，用于把 iOS 对同一条通知的
     * ADDED→MODIFIED 补全事件合入同一条历史（避免重复记录）；超过 [DEDUP_WINDOW]
     * 个不同通知实例后淘汰最旧的，防止无限增长。
     */
    private val instanceToRecordId = LinkedHashMap<String, String>()
    private val instanceOrder = ArrayDeque<String>()

    val records: StateFlow<List<HistoryRecord>> = mutableRecords.asStateFlow()

    @Synchronized
    fun record(resolved: ResolvedAncsNotification) {
        // ANCS UIDs are not stable across notification lifetimes or sessions.
        // Legacy callers without an instance ID retain their previous per-UID behavior.
        val key = if (resolved.notificationInstanceId.isNotBlank()) {
            "instance:${resolved.notificationInstanceId}"
        } else {
            "legacy:${resolved.notificationUid}"
        }
        val duplicateId = instanceToRecordId[key]
        if (duplicateId != null) {
            val existing = store.snapshot().firstOrNull { it.id == duplicateId }
            if (existing != null) {
                store.delete(duplicateId)
                store.add(
                    existing.copy(
                        appIdentifier = resolved.appIdentifier,
                        source = HistorySourceResolver.derive(resolved.appIdentifier, resolved.title),
                        title = resolved.title,
                        body = listOf(resolved.subtitle, resolved.message)
                            .filter { it.isNotBlank() }
                            .joinToString("\n"),
                        otp = resolved.otp,
                        kind = HistoryKind.fromOtp(resolved.otp),
                    ),
                )
                publishAndPersist()
                return
            }
            // The record can have been deleted, expired or evicted from the bounded store.
            instanceToRecordId.remove(key)
            instanceOrder.remove(key)
        }

        val record = HistoryRecord(
            appIdentifier = resolved.appIdentifier,
            source = HistorySourceResolver.derive(resolved.appIdentifier, resolved.title),
            title = resolved.title,
            body = listOf(resolved.subtitle, resolved.message)
                .filter { it.isNotBlank() }
                .joinToString("\n"),
            otp = resolved.otp,
            timestampMillis = clock.nowMillis(),
        )
        store.add(record)
        rememberInstance(key, record.id)
        publishAndPersist()
    }

    private fun rememberInstance(key: String, recordId: String) {
        instanceToRecordId[key] = recordId
        instanceOrder.addLast(key)
        while (instanceOrder.size > DEDUP_WINDOW) {
            val oldest = instanceOrder.removeFirst()
            instanceToRecordId.remove(oldest)
        }
    }
    fun copyOtp(id: String): Boolean {
        val otp = records.value.firstOrNull { it.id == id }?.otp ?: return false
        return runCatching { otpCopier(otp) }.getOrDefault(false)
    }

    /** 删除单条历史记录并持久化（手势「删除」按钮调用）。 */
    @Synchronized
    fun delete(id: String) {
        val keys = instanceToRecordId.filterValues { it == id }.keys.toList()
        keys.forEach { key -> instanceToRecordId.remove(key); instanceOrder.remove(key) }
        store.delete(id)
        publishAndPersist()
    }

    /** 切换单条记录的置顶（固定）状态并持久化（手势「置顶」按钮调用）。 */
    @Synchronized
    fun setPinned(id: String, pinned: Boolean) {
        store.setPinned(id, pinned)
        publishAndPersist()
    }

    /** 清空此项目的全部历史通知消息（含持久化）。 */
    @Synchronized
    fun clearAll() {
        instanceToRecordId.clear()
        instanceOrder.clear()
        store.clearAll()
        publishAndPersist()
    }

    @Synchronized
    fun loadFromDisk() {
        instanceToRecordId.clear()
        instanceOrder.clear()
        store.replaceAll(storage.read())
        mutableRecords.value = store.snapshot()
    }

    private fun publishAndPersist() {
        val snapshot = store.snapshot()
        mutableRecords.value = snapshot
        val currentRevision = revision.incrementAndGet()
        scope.launch {
            val success = runCatching { storage.write(snapshot, currentRevision) }.getOrDefault(false)
            if (!success) {
                onPersistenceFailure(IllegalStateException("History persistence write failed at revision $currentRevision"))
            }
        }
    }

    companion object {
        /** UID→记录去重映射保留的最近 UID 数量上限。 */
        internal const val DEDUP_WINDOW = 64

        fun fromContext(
            context: Context,
            otpCopier: (String) -> Boolean = { false },
            scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            clock: Clock = SystemClockImpl,
            onPersistenceFailure: (Throwable) -> Unit = {},
        ): HistoryRepository = HistoryRepository(
            storage = HistoryStorage(File(context.applicationContext.filesDir, "history")),
            scope = scope,
            otpCopier = otpCopier,
            clock = clock,
            onPersistenceFailure = onPersistenceFailure,
        )
    }
}
