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
) {
    private val store = HistoryStore(clock)
    private val revision = AtomicLong(0L)
    private val mutableRecords = MutableStateFlow<List<HistoryRecord>>(emptyList())

    val records: StateFlow<List<HistoryRecord>> = mutableRecords.asStateFlow()

    @Synchronized
    fun record(resolved: ResolvedAncsNotification) {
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
        publishAndPersist()
    }

    fun copyOtp(id: String): Boolean {
        val otp = records.value.firstOrNull { it.id == id }?.otp ?: return false
        return runCatching { otpCopier(otp) }.getOrDefault(false)
    }

    @Synchronized
    fun loadFromDisk() {
        store.replaceAll(storage.read())
        mutableRecords.value = store.snapshot()
    }

    private fun publishAndPersist() {
        val snapshot = store.snapshot()
        mutableRecords.value = snapshot
        val currentRevision = revision.incrementAndGet()
        scope.launch {
            storage.write(snapshot, currentRevision)
        }
    }

    companion object {
        fun fromContext(
            context: Context,
            otpCopier: (String) -> Boolean = { false },
            scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            clock: Clock = SystemClockImpl,
        ): HistoryRepository = HistoryRepository(
            storage = HistoryStorage(File(context.applicationContext.filesDir, "history")),
            scope = scope,
            otpCopier = otpCopier,
            clock = clock,
        )
    }
}
