package com.shuangqiao.ancsdetector.history

import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class HistoryStorageTest {
    private lateinit var directory: File

    @Before
    fun setUp() {
        directory = Files.createTempDirectory("shuangqiao-history-").toFile()
    }

    @After
    fun tearDown() {
        directory.deleteRecursively()
    }

    @Test
    fun `write creates a readable data file and leaves no temporary file`() = runBlocking {
        val storage = HistoryStorage(directory)
        val records = listOf(record("new"))

        assertTrue(storage.write(records, revision = 1L))

        assertTrue(storage.dataFile.exists())
        assertFalse(storage.tempFile.exists())
        assertEquals(records, storage.read())
    }

    @Test
    fun `older or equal revisions cannot overwrite the newest snapshot`() = runBlocking {
        val storage = HistoryStorage(directory)
        val old = listOf(record("old"))
        val newest = listOf(record("newest"))

        assertTrue(storage.write(old, revision = 1L))
        assertTrue(storage.write(newest, revision = 2L))
        assertTrue(storage.write(old, revision = 2L))
        assertTrue(storage.write(old, revision = 1L))

        assertEquals(newest, storage.read())
    }

    @Test
    fun `atomic move unsupported falls back and replaces the snapshot`() = runBlocking {
        val storage = HistoryStorage(directory, fileMover = AtomicUnsupportedMover())
        val records = listOf(record("fallback"))

        assertTrue(storage.write(records, revision = 1L))

        assertEquals(records, storage.read())
        assertFalse(storage.tempFile.exists())
        assertFalse(storage.backupFile.exists())
    }

    @Test
    fun `failed fallback restores the previous history`() = runBlocking {
        val initial = HistoryStorage(directory)
        val previous = listOf(record("previous"))
        assertTrue(initial.write(previous, revision = 1L))

        val failing = HistoryStorage(directory, fileMover = FailingFallbackMover())
        val replacement = listOf(record("replacement"))

        assertFalse(failing.write(replacement, revision = 2L))

        assertEquals(previous, failing.read())
        assertFalse(failing.tempFile.exists())
    }

    @Test
    fun `new storage instance restores records written by a previous process instance`() = runBlocking {
        val records = listOf(record("persisted"))
        assertTrue(HistoryStorage(directory).write(records, revision = 1L))

        val restarted = HistoryStorage(directory)

        assertEquals(records, restarted.read())
    }

    private fun record(id: String) = HistoryRecord(
        id = id,
        appIdentifier = "com.example.app",
        source = "来源",
        title = "标题",
        body = "正文",
        otp = null,
        timestampMillis = 1_000L,
    )

    private class AtomicUnsupportedMover : HistoryFileMover {
        override fun atomicReplace(source: Path, target: Path) {
            throw AtomicMoveNotSupportedException(source.toString(), target.toString(), "test")
        }

        override fun replace(source: Path, target: Path) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private class FailingFallbackMover : HistoryFileMover {
        private var failedTempMove = false

        override fun atomicReplace(source: Path, target: Path) {
            throw AtomicMoveNotSupportedException(source.toString(), target.toString(), "test")
        }

        override fun replace(source: Path, target: Path) {
            if (!failedTempMove && source.fileName.toString().endsWith(".tmp") && target.fileName.toString() == HistoryStorage.DATA_FILE_NAME) {
                failedTempMove = true
                throw java.io.IOException("injected fallback failure")
            }
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING)
        }
    }
}
