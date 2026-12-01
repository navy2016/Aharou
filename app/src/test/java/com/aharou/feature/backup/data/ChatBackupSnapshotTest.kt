package com.aharou.feature.backup.data

import android.app.Application
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.aharou.feature.agent.data.local.dao.AgentMessageDao
import com.aharou.feature.agent.data.local.database.AgentDatabase
import com.aharou.feature.agent.data.local.entity.AgentMessageEntity
import com.aharou.feature.agent.data.local.entity.ChatSessionEntity
import com.aharou.feature.agent.data.local.entity.ContextSummaryEntity
import com.aharou.feature.agent.data.local.entity.ContextSummarySourceEntity
import com.aharou.feature.agent.data.local.entity.SessionExecutionEntity
import com.aharou.feature.agent.domain.execution.ExecutionBinding
import com.aharou.feature.agent.domain.session.MessageArchiveStore
import com.aharou.feature.agent.domain.session.MessagePersistenceUseCase
import com.aharou.feature.agent.domain.session.summarySourceFingerprint
import com.aharou.feature.backup.domain.AgentMessageDto
import com.aharou.feature.backup.domain.BackupMetadata
import com.aharou.feature.backup.domain.ChatSessionDto
import com.aharou.feature.backup.domain.SessionExecutionDto
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File

@RunWith(AndroidJUnit4::class)
@Config(application = Application::class)
class ChatBackupSnapshotTest {
    @get:Rule val folder = TemporaryFolder()
    private lateinit var db: AgentDatabase
    private lateinit var archives: MessageArchiveStore
    private lateinit var cache: File
    private val json = Json { encodeDefaults = true }
    private val dao get() = db.agentMessageDao()
    private val record = ContextSummaryEntity("summary", "s", "marker")

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AgentDatabase::class.java).build()
        archives = MessageArchiveStore(File(folder.root, "archives"))
        cache = folder.newFolder("cache")
    }

    @After fun tearDown() { db.close() }

    private suspend fun seedSummary(content: String = "source") {
        db.chatSessionDao().upsert(ChatSessionEntity("s", "chat", 1, 1, workspacePath = "/project", executionBindingRequired = true))
        val source = archives.prepareForStorage(AgentMessageEntity("source", "s", "USER", content, 1,
            isCompacted = true, compactedBySummaryId = "summary"))
        dao.insertAll(listOf(source, AgentMessageEntity("marker", "s", "USER", "marker", 2, isCompactionMarker = true),
            AgentMessageEntity("summary", "s", "ASSISTANT", "handoff", 3, isContextSummary = true)))
        db.contextSummaryDao().insertRecord(record)
        db.contextSummaryDao().insertSources(listOf(ContextSummarySourceEntity("summary", "source", 0, summarySourceFingerprint(source))))
        db.sessionExecutionDao().insert(SessionExecutionEntity.from("s", ExecutionBinding("execution", "/project", "/tree", "local", "LOCAL_PROOT")))
    }

    private suspend fun bytes(snapshot: ChatBackupSnapshot, store: MessageArchiveStore = archives): ByteArray {
        snapshot.restoreArchives(store)
        val output = ByteArrayOutputStream()
        TarArchiveOutputStream(output).use { tar ->
            val metadata = json.encodeToString(BackupMetadata.serializer(), BackupMetadata(83, createdAt = 0)).toByteArray()
            tar.putArchiveEntry(TarArchiveEntry("metadata.json").apply { size = metadata.size.toLong() })
            tar.write(metadata)
            tar.closeArchiveEntry()
            snapshot.writeTo(tar)
        }
        return output.toByteArray()
    }

    private suspend fun <T> rows(bytes: ByteArray, name: String, serializer: KSerializer<T>): List<T> {
        val result = mutableListOf<T>()
        TarArchiveInputStream(bytes.inputStream()).use { tar ->
            var entry = tar.nextEntry
            while (entry != null) {
                if (entry.name == name) readBackupJsonl(tar, json, serializer) { result.addAll(it) }
                entry = tar.nextEntry
            }
        }
        return result
    }

    private suspend fun preflight(bytes: ByteArray) {
        val source = ByteArrayInputStream(bytes)
        TarSource(TarArchiveInputStream(source), null, source).use {
            BackupRestorePlan.prepare(it, folder.newFolder(), json) { version -> assertEquals(83, version) }
        }
    }

    @Test fun sourceEditAfterCaptureCannotMixNewHistoryWithOldSummarySources() = runTest {
        seedSummary()
        ChatBackupSnapshot.capture(db, dao, cache, json, "s").use { snapshot ->
            MessagePersistenceUseCase(dao, db, archives).updateContent("source", "changed")
            assertTrue(db.contextSummaryDao().records("s").isEmpty())
            val bytes = bytes(snapshot)
            preflight(bytes)
            assertEquals(listOf(record), rows(bytes, FILE_CONTEXT_SUMMARIES, ContextSummaryEntity.serializer()))
            assertEquals("source", rows(bytes, "messages.jsonl", AgentMessageDto.serializer()).first { it.id == "source" }.content)
        }
        assertTrue(cache.listFiles().orEmpty().isEmpty())
    }

    @Test fun compactionAfterCaptureDoesNotAddFutureSummaryMetadata() = runTest {
        seedSummary()
        MessagePersistenceUseCase(dao, db, archives).updateContent("source", "before")
        ChatBackupSnapshot.capture(db, dao, cache, json).use { snapshot ->
            val source = dao.getMessageById("source")!!.copy(isCompacted = true, compactedBySummaryId = "summary")
            db.withTransaction {
                dao.insertAll(listOf(source, AgentMessageEntity("marker", "s", "USER", "marker", 2, isCompactionMarker = true),
                    AgentMessageEntity("summary", "s", "ASSISTANT", "new summary", 3, isContextSummary = true)))
                db.contextSummaryDao().insertRecord(record)
                db.contextSummaryDao().insertSources(listOf(ContextSummarySourceEntity("summary", "source", 0, summarySourceFingerprint(source))))
            }
            val bytes = bytes(snapshot)
            preflight(bytes)
            assertTrue(rows(bytes, FILE_CONTEXT_SUMMARIES, ContextSummaryEntity.serializer()).isEmpty())
            val exported = rows(bytes, "messages.jsonl", AgentMessageDto.serializer())
            assertEquals("before", exported.single().content)
            assertFalse(exported.single().isCompacted)
        }
    }

    @Test fun pagedCaptureHoldsOneDatabaseVersionUntilAllSectionsAreSaved() = runTest {
        seedSummary()
        dao.insertAll((1..505).map { AgentMessageEntity("tail-$it", "s", "USER", "old-$it", 10L + it) })
        val firstPage = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var pages = 0
        val paged = object : AgentMessageDao by dao {
            override suspend fun getPageAfter(lastTimestamp: Long, lastId: String, limit: Int): List<AgentMessageEntity> {
                val rows = dao.getPageAfter(lastTimestamp, lastId, limit)
                if (pages++ == 0) { firstPage.complete(Unit); release.await() }
                return rows
            }
        }
        val capturing = async { ChatBackupSnapshot.capture(db, paged, cache, json) }
        firstPage.await()
        val attempted = CompletableDeferred<Unit>()
        val editing = async {
            attempted.complete(Unit)
            dao.updateMessageContent("tail-505", "new")
        }
        try {
            attempted.await()
            runCurrent()
            assertFalse(editing.isCompleted)
        } finally { release.complete(Unit) }
        capturing.await().use { snapshot ->
            editing.await()
            val bytes = bytes(snapshot)
            preflight(bytes)
            assertTrue(pages >= 3)
            assertEquals("old-505", rows(bytes, "messages.jsonl", AgentMessageDto.serializer()).first { it.id == "tail-505" }.content)
            assertEquals("new", dao.getMessageById("tail-505")!!.content)
        }
    }

    @Test fun archiveReadRunsAfterTheDatabaseSnapshotTransaction() = runTest {
        seedSummary("long-source".repeat(20_000))
        val store = mockk<MessageArchiveStore>()
        val requested = CompletableDeferred<Unit>()
        val writer = async {
            requested.await()
            dao.insert(AgentMessageEntity("later", "s", "USER", "later", 99))
        }
        coEvery { store.restore(any()) } coAnswers {
            requested.complete(Unit)
            writer.await()
            archives.restore(firstArg())
        }
        ChatBackupSnapshot.capture(db, dao, cache, json, "s").use { snapshot ->
            val bytes = bytes(snapshot, store)
            preflight(bytes)
            assertNotNull(dao.getMessageById("later"))
            assertTrue(rows(bytes, "messages.jsonl", AgentMessageDto.serializer()).none { it.id == "later" })
        }
    }

    @Test fun missingRequiredArchiveFailsWithoutExportingInconsistentSummary() = runTest {
        seedSummary("large".repeat(50_000))
        ChatBackupSnapshot.capture(db, dao, cache, json).use { snapshot ->
            archives.deleteMessage("s", "source")
            assertTrue(runCatching { bytes(snapshot) }.exceptionOrNull() is ChatBackupSourceUnavailable)
        }
        assertTrue(cache.listFiles().orEmpty().isEmpty())
    }

    @Test fun ordinaryMissingArchiveKeepsTheExistingIncompletePreview() = runTest {
        db.chatSessionDao().upsert(ChatSessionEntity("s", "chat", 1, 1))
        dao.insert(archives.prepareForStorage(AgentMessageEntity("ordinary", "s", "USER", "large".repeat(50_000), 1)))
        ChatBackupSnapshot.capture(db, dao, cache, json).use { snapshot ->
            archives.deleteMessage("s", "ordinary")
            val bytes = bytes(snapshot)
            preflight(bytes)
            assertTrue(rows(bytes, "messages.jsonl", AgentMessageDto.serializer()).single().content.contains(MessageArchiveStore.UNAVAILABLE_MARKER))
        }
    }

    @Test fun cancelledCaptureDeletesOnlyItsOwnTemporarySnapshot() = runTest {
        seedSummary()
        val existing = File(cache, "keep").apply { writeText("keep") }
        val cancelled = object : AgentMessageDao by dao {
            override suspend fun getPageAfter(lastTimestamp: Long, lastId: String, limit: Int): List<AgentMessageEntity> {
                throw CancellationException("capture cancelled")
            }
        }
        assertTrue(runCatching { ChatBackupSnapshot.capture(db, cancelled, cache, json) }.exceptionOrNull() is CancellationException)
        assertEquals(listOf(existing), cache.listFiles().orEmpty().toList())
        assertEquals(1, db.contextSummaryDao().records("s").size)
    }

    @Test fun archiveCancellationPropagatesAndClosesTheSnapshot() = runTest {
        seedSummary()
        val cancelled = mockk<MessageArchiveStore>()
        coEvery { cancelled.restore(any()) } throws CancellationException("archive cancelled")
        val result = runCatching { ChatBackupSnapshot.capture(db, dao, cache, json).use { bytes(it, cancelled) } }
        assertTrue(result.exceptionOrNull() is CancellationException)
        assertTrue(cache.listFiles().orEmpty().isEmpty())
    }

    @Test fun staleCleanupPreservesActiveSnapshotsAndUnrelatedCache() = runTest {
        seedSummary()
        val stale = File(cache, "chat-backup-stale").apply { mkdirs() }
        File(stale, "messages.jsonl").writeText("old")
        val unrelated = File(cache, "other-cache").apply { mkdirs() }
        ChatBackupSnapshot.capture(db, dao, cache, json).use { snapshot ->
            ChatBackupSnapshot.cleanupStale(cache)
            assertFalse(stale.exists())
            assertTrue(unrelated.isDirectory)
            preflight(bytes(snapshot))
        }
        assertEquals(listOf(unrelated), cache.listFiles().orEmpty().toList())
    }

    @Test fun summarySourcesAcrossPagesPreserveOrderAndCompleteCoverage() = runTest {
        seedSummary()
        val additional = (1..505).map { AgentMessageEntity("source-$it", "s", "USER", "material-$it", 10L + it,
            isCompacted = true, compactedBySummaryId = "summary") }
        dao.insertAll(additional)
        db.contextSummaryDao().insertSources(additional.mapIndexed { index, row ->
            ContextSummarySourceEntity("summary", row.id, index + 1, summarySourceFingerprint(row))
        })
        ChatBackupSnapshot.capture(db, dao, cache, json).use { snapshot ->
            val bytes = bytes(snapshot)
            preflight(bytes)
            val exported = rows(bytes, FILE_CONTEXT_SOURCES, ContextSummarySourceEntity.serializer())
            assertEquals((0..505).toList(), exported.map { it.position })
            assertEquals(506, exported.map { it.sourceId }.distinct().size)
        }
    }

    @Test fun corruptedRequiredArchiveCannotPassUsingItsStoredDigest() = runTest {
        seedSummary("large".repeat(50_000))
        ChatBackupSnapshot.capture(db, dao, cache, json).use { snapshot ->
            File(folder.root, "archives").walkTopDown().single { it.isFile }.appendText("corrupt")
            assertTrue(runCatching { bytes(snapshot) }.exceptionOrNull() is ChatBackupSourceUnavailable)
        }
    }

    @Test fun singleSessionCaptureKeepsItsBindingAndExcludesOtherSessions() = runTest {
        seedSummary()
        db.chatSessionDao().upsert(ChatSessionEntity("other", "other", 1, 1))
        dao.insert(AgentMessageEntity("foreign", "other", "USER", "foreign", 1))
        ChatBackupSnapshot.capture(db, dao, cache, json, "s").use { snapshot ->
            val bytes = bytes(snapshot)
            preflight(bytes)
            assertEquals(listOf("s"), rows(bytes, "chatSessions.jsonl", ChatSessionDto.serializer()).map { it.id })
            assertEquals(listOf("s"), rows(bytes, FILE_EXECUTIONS, SessionExecutionDto.serializer()).map { it.sessionId })
            assertTrue(rows(bytes, "messages.jsonl", AgentMessageDto.serializer()).none { it.id == "foreign" })
        }
    }
}
