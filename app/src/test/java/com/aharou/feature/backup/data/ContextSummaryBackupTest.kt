package com.aharou.feature.backup.data

import android.app.Application
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.aharou.feature.agent.data.local.database.AgentDatabase
import com.aharou.feature.agent.data.local.entity.AgentMessageEntity
import com.aharou.feature.agent.data.local.entity.ChatSessionEntity
import com.aharou.feature.agent.data.local.entity.ContextSummaryEntity
import com.aharou.feature.agent.data.local.entity.ContextSummarySourceEntity
import com.aharou.feature.agent.domain.session.summarySourceFingerprint
import com.aharou.feature.backup.domain.AgentMessageDto
import com.aharou.feature.backup.domain.ChatSessionDto
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File

@RunWith(AndroidJUnit4::class)
@Config(application = Application::class)
class ContextSummaryBackupTest {
    @get:Rule val temporary = TemporaryFolder()
    private lateinit var db: AgentDatabase
    private val json = Json { encodeDefaults = true }
    private val original = AgentMessageEntity("source", "s", "USER", "source", 1, isCompacted = true, compactedBySummaryId = "summary")
    private val marker = AgentMessageEntity("marker", "s", "USER", "marker", 2, isCompactionMarker = true)
    private val summary = AgentMessageEntity("summary", "s", "ASSISTANT", "summary", 3, isContextSummary = true)
    private val record = ContextSummaryEntity("summary", "s", "marker")
    private val source = ContextSummarySourceEntity("summary", "source", 0, summarySourceFingerprint(original))

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AgentDatabase::class.java).build()
    }
    @After fun tearDown() { db.close() }

    private fun tar(records: List<ContextSummaryEntity> = listOf(record), sources: List<ContextSummarySourceEntity> = listOf(source), includeSource: Boolean = true): File {
        val file = temporary.newFile()
        TarArchiveOutputStream(file.outputStream()).use { output ->
            fun entry(name: String, value: String) {
                val bytes = value.toByteArray()
                output.putArchiveEntry(TarArchiveEntry(name).apply { size = bytes.size.toLong() })
                output.write(bytes); output.closeArchiveEntry()
            }
            entry(FILE_CONTEXT_SOURCES, sources.joinToString("\n") { json.encodeToString(ContextSummarySourceEntity.serializer(), it) })
            entry("chatSessions.jsonl", json.encodeToString(ChatSessionDto.serializer(), ChatSessionDto("s", "title", 0, 0)))
            entry("messages.jsonl", listOfNotNull(if (includeSource) original else null, marker, summary).joinToString("\n") {
                json.encodeToString(AgentMessageDto.serializer(), AgentMessageDto(it.id, it.sessionId, it.role, it.content, it.timestamp))
            })
            entry(FILE_CONTEXT_SUMMARIES, records.joinToString("\n") { json.encodeToString(ContextSummaryEntity.serializer(), it) })
        }
        return file
    }
    private suspend fun seed() {
        db.chatSessionDao().upsert(ChatSessionEntity("s", "title", 0, 0))
        db.agentMessageDao().insertAll(listOf(original, marker, summary))
    }

    @Test fun shuffledSectionsRestoreSourcesAfterMessages() = runTest {
        seed()
        db.withTransaction { ContextSummaryBackupSection(db).restore(tar(), json) }
        assertEquals(listOf(record), db.contextSummaryDao().records("s"))
        assertEquals(listOf(source), db.contextSummaryDao().sources("s"))
    }

    @Test fun malformedSourceCannotBorrowExistingMessageFromDestination() = runTest {
        seed()
        val result = runCatching { db.withTransaction { ContextSummaryBackupSection(db).restore(tar(includeSource = false), json) } }
        assertTrue(result.isFailure)
        assertTrue(db.contextSummaryDao().records("s").isEmpty())
    }

    @Test fun changedSourceRejectsRestoreAndRollsBackOldMetadata() = runTest {
        seed()
        db.contextSummaryDao().insertRecord(record)
        db.contextSummaryDao().insertSources(listOf(source))
        val result = runCatching { db.withTransaction { ContextSummaryBackupSection(db).restore(tar(sources = listOf(source.copy(fingerprint = "0".repeat(64)))), json) } }
        assertTrue(result.isFailure)
        assertEquals(listOf(record), db.contextSummaryDao().records("s"))
        assertEquals(listOf(source), db.contextSummaryDao().sources("s"))
    }

    @Test fun duplicateAndCyclicSourcesAreRejectedBeforeImport() {
        assertThrows(IllegalArgumentException::class.java) { validateSummaryBackup(listOf(record), listOf(source, source)) }
        val other = ContextSummaryEntity("second", "s", "second-marker")
        assertThrows(IllegalArgumentException::class.java) { validateSummaryBackup(listOf(record, other), listOf(
            source.copy(sourceId = "second"), ContextSummarySourceEntity("second", "summary", 0, "0".repeat(64)))) }
    }

    @Test fun preflightChecksMessageVersionsWithoutUsingDestinationRows() {
        val validator = SummaryBackupValidator()
        validator.sessions(listOf(ChatSessionDto("s", "title", 0, 0)))
        validator.messages(listOf(
            AgentMessageDto(original.id, "s", "USER", "edited", original.timestamp, isCompacted = true, compactedBySummaryId = "summary"),
            AgentMessageDto(marker.id, "s", "USER", marker.content, marker.timestamp, isCompactionMarker = true),
            AgentMessageDto(summary.id, "s", "ASSISTANT", summary.content, summary.timestamp, isContextSummary = true)))
        assertThrows(IllegalArgumentException::class.java) { validator.validate(listOf(record), listOf(source)) }
    }

    @Test fun exportFiltersBySessionAndPreservesOrderAndVersion() = runTest {
        seed()
        db.contextSummaryDao().insertRecord(record)
        db.contextSummaryDao().insertSources(listOf(source))
        val section = ContextSummaryBackupSection(db)
        val records = mutableListOf<ContextSummaryEntity>()
        val sources = mutableListOf<ContextSummarySourceEntity>()
        section.exportRecords(setOf("s")) { records += it }
        section.exportSources(setOf("s")) { sources += it }
        assertEquals(listOf(record), records)
        assertEquals(listOf(source), sources)
        section.exportRecords(setOf("other")) { fail("wrong session") }
    }
}
