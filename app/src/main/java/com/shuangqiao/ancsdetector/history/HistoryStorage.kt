package com.shuangqiao.ancsdetector.history

import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

interface HistoryFileMover {
    fun atomicReplace(source: Path, target: Path)
    fun replace(source: Path, target: Path)
}

private object NioHistoryFileMover : HistoryFileMover {
    override fun atomicReplace(source: Path, target: Path) {
        Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    override fun replace(source: Path, target: Path) {
        Files.move(source, target, StandardCopyOption.REPLACE_EXISTING)
    }
}

class HistoryStorage(
    private val directory: File,
    private val fileMover: HistoryFileMover = NioHistoryFileMover,
) {
    internal val dataFile = File(directory, DATA_FILE_NAME)
    internal val tempFile = File(directory, "$DATA_FILE_NAME.tmp")
    internal val backupFile = File(directory, "$DATA_FILE_NAME.bak")

    private val writeMutex = Mutex()
    private var lastWrittenRevision = Long.MIN_VALUE

    suspend fun write(records: List<HistoryRecord>, revision: Long): Boolean = writeMutex.withLock {
        if (revision <= lastWrittenRevision) return@withLock true
        if (!directory.exists() && !directory.mkdirs()) return@withLock false

        tempFile.delete()
        val encoded = runCatching { HistorySerializer.encode(records) }.getOrElse { return@withLock false }
        val wroteTemp = runCatching {
            FileOutputStream(tempFile).use { output ->
                output.write(encoded)
                output.flush()
                output.fd.sync()
            }
        }.isSuccess
        if (!wroteTemp) {
            tempFile.delete()
            return@withLock false
        }

        val replaced = try {
            fileMover.atomicReplace(tempFile.toPath(), dataFile.toPath())
            backupFile.delete()
            true
        } catch (_: AtomicMoveNotSupportedException) {
            fallbackReplace()
        } catch (_: Exception) {
            false
        } finally {
            tempFile.delete()
        }

        if (replaced) lastWrittenRevision = revision
        replaced
    }

    fun read(): List<HistoryRecord> {
        val primary = when {
            dataFile.isFile -> dataFile
            backupFile.isFile -> backupFile
            else -> return emptyList()
        }
        val primaryBytes = runCatching { primary.readBytes() }.getOrNull() ?: return emptyList()
        val decoded = HistorySerializer.decode(primaryBytes)
        if (decoded.isNotEmpty() || primaryBytes.size == EMPTY_FILE_SIZE || primary == backupFile) {
            return decoded
        }

        return if (backupFile.isFile) {
            runCatching { HistorySerializer.decode(backupFile.readBytes()) }.getOrDefault(emptyList())
        } else {
            emptyList()
        }
    }

    private fun fallbackReplace(): Boolean {
        var movedOldToBackup = false
        return try {
            if (backupFile.exists()) backupFile.delete()
            if (dataFile.exists()) {
                fileMover.replace(dataFile.toPath(), backupFile.toPath())
                movedOldToBackup = true
            }
            fileMover.replace(tempFile.toPath(), dataFile.toPath())
            backupFile.delete()
            true
        } catch (_: Exception) {
            if (movedOldToBackup && backupFile.exists()) {
                runCatching {
                    if (dataFile.exists()) dataFile.delete()
                    fileMover.replace(backupFile.toPath(), dataFile.toPath())
                }
            }
            false
        }
    }

    companion object {
        const val DATA_FILE_NAME = "otp_history_v1"
        private const val EMPTY_FILE_SIZE = 9
    }
}
