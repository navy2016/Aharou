package com.aharou.feature.backup.data

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.aharou.feature.agent.data.local.dao.AgentMessageDao
import com.aharou.feature.agent.data.local.database.AgentDatabase
import com.aharou.feature.agent.data.local.entity.AgentMessageEntity
import com.aharou.feature.agent.domain.session.MessageArchiveStore
import com.aharou.feature.backup.domain.AgentMessageDto
import com.aharou.feature.backup.domain.BackupMetadata
import com.aharou.feature.backup.domain.BackupOptions
import com.aharou.feature.agent.data.local.entity.ContextSummaryEntity
import com.aharou.feature.agent.data.local.entity.ContextSummarySourceEntity
import com.aharou.feature.agent.domain.session.ContextSummaryStore
import com.aharou.feature.agent.domain.session.summarySourceFingerprint
import com.aharou.feature.settings.data.repository.GeneralSettingsRepository
import com.aharou.feature.settings.data.repository.SyncSettingsSnapshot
import com.aharou.feature.backup.domain.BackupSnapshot
import com.aharou.feature.backup.domain.ChatSessionDto
import com.aharou.feature.backup.domain.SessionExecutionDto
import com.aharou.feature.agent.data.local.entity.ChatSessionEntity
import com.aharou.feature.agent.data.local.entity.SessionExecutionEntity
import com.aharou.feature.agent.domain.execution.ExecutionBinding
import com.aharou.feature.backup.domain.ProviderConflictStrategy
import com.aharou.feature.backup.domain.ProviderDto
import com.aharou.feature.settings.data.local.entity.AIProviderEntity
import com.aharou.feature.workspace.data.repository.WorkspaceRepository
import com.aharou.feature.workspace.domain.model.Workspace
import com.aharou.feature.workspace.domain.model.WorkspaceType
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class BackupManagerRestoreTest {
    private lateinit var context: Context
    private lateinit var database: AgentDatabase
    private lateinit var workspaces: WorkspaceRepository
    private lateinit var settings: BackupRestoreSettings
    private lateinit var workspace: File
    private lateinit var name: String
    private val json = Json { encodeDefaults = true }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        database = Room.inMemoryDatabaseBuilder(context, AgentDatabase::class.java).allowMainThreadQueries().build()
        name = "restore-${UUID.randomUUID()}"
        workspace = File(context.filesDir, "projects/$name").apply { mkdirs() }
        workspaces = mockk(relaxed = true)
        every { workspaces.workspaces } returns MutableStateFlow(emptyList())
        every { workspaces.planLocalBackupWorkspace(any(), any()) } answers {
            val candidate = firstArg<String>()
            Workspace(candidate, File(context.filesDir, "projects/$candidate").path, WorkspaceType.INTERNAL)
        }
        settings = mockk(relaxed = true)
        coEvery { settings.apply(any(), any()) } returns Unit
    }

    @After
    fun tearDown() {
        database.close()
        workspace.deleteRecursively()
    }

    private fun manager(messages: AgentMessageDao = database.agentMessageDao(),
        general: GeneralSettingsRepository = mockk(relaxed = true)) = BackupManagerImpl(
        context = context,
        aiProviderDao = database.aiProviderDao(),
        remoteConnectionDao = database.remoteConnectionDao(),
        chatSessionDao = database.chatSessionDao(),
        agentMessageDao = messages,
        messageArchiveStore = MessageArchiveStore(File(context.filesDir, "message-archive")),
        todoItemDao = database.todoItemDao(),
        mcpConfigRepository = mockk(relaxed = true),
        mcpManager = mockk(relaxed = true),
        permissionRulesRepository = mockk(relaxed = true),
        themeSettingsRepository = mockk(relaxed = true),
        keepaliveSettingsRepository = mockk(relaxed = true),
        screenOnSettingsRepository = mockk(relaxed = true),
        agentSoundSettingsRepository = mockk(relaxed = true),
        generalSettingsRepository = general,
        logSettingsRepository = mockk(relaxed = true),
        visionModelSettingsRepository = mockk(relaxed = true),
        compactionModelSettingsRepository = mockk(relaxed = true),
        syncSettingsRepository = mockk(relaxed = true) { every { snapshot() } returns SyncSettingsSnapshot("", true, 5) },
        workspaceRepository = workspaces,
        database = database,
        restoreSettings = settings
    )

    private fun metadata() = json.encodeToString(BackupMetadata.serializer(), BackupMetadata(80, createdAt = 0))
    private fun session() = ChatSessionDto("session", "restored", 1, 1, workspace.path)
    private fun sessionLine() = json.encodeToString(ChatSessionDto.serializer(), session())

    private fun archive(vararg entries: Pair<String, String>): ByteArray {
        val output = ByteArrayOutputStream()
        GzipCompressorOutputStream(output).use { gzip ->
            TarArchiveOutputStream(gzip).use { tar ->
                tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_GNU)
                entries.forEach { (path, text) ->
                    val bytes = text.toByteArray(Charsets.UTF_8)
                    tar.putArchiveEntry(TarArchiveEntry(path).apply { size = bytes.size.toLong() })
                    tar.write(bytes)
                    tar.closeArchiveEntry()
                }
            }
        }
        return output.toByteArray()
    }

    @Test
    fun badLastJsonLineLeavesDatabaseAndFilesUntouched() = runBlocking {
        val target = File(workspace, "file.txt").apply { writeText("original") }
        val validRows = (1..500).joinToString("\n") { index ->
            json.encodeToString(ChatSessionDto.serializer(), session().copy(id = "s$index"))
        }
        val input = archive(
            "metadata.json" to metadata(), "workspaces/$name/file.txt" to "new",
            "chatSessions.jsonl" to "$validRows\n{broken"
        )
        assertTrue(manager().import(input.inputStream(), null).isFailure)
        assertTrue(database.chatSessionDao().getAllOnce().isEmpty())
        assertEquals("original", target.readText())
        coVerify(exactly = 0) { settings.apply(any(), any()) }
    }

    @Test
    fun badGzipTrailerLeavesDatabaseUntouched() = runBlocking {
        val input = archive("metadata.json" to metadata(), "chatSessions.jsonl" to sessionLine())
        input[input.size - 8] = (input[input.size - 8].toInt() xor 1).toByte()
        assertTrue(manager().import(input.inputStream(), null).isFailure)
        assertTrue(database.chatSessionDao().getAllOnce().isEmpty())
        coVerify(exactly = 0) { settings.apply(any(), any()) }
    }

    @Test
    fun missingMetadataLeavesWorkspaceUntouched() = runBlocking {
        val target = File(workspace, "file.txt").apply { writeText("original") }
        assertTrue(manager().import(archive("workspaces/$name/file.txt" to "new").inputStream(), null).isFailure)
        assertEquals("original", target.readText())
    }

    @Test
    fun databaseWriteFailureRollsBackEarlierRowsAndFiles() = runBlocking {
        val target = File(workspace, "file.txt").apply { writeText("original") }
        val actual = database.agentMessageDao()
        val failing = object : AgentMessageDao by actual {
            override suspend fun insertAll(messages: List<AgentMessageEntity>) { throw IOException("injected DAO failure") }
        }
        val message = json.encodeToString(AgentMessageDto.serializer(), AgentMessageDto("m", "session", "USER", "hello", 1))
        val input = archive("metadata.json" to metadata(), "workspaces/$name/file.txt" to "new",
            "chatSessions.jsonl" to sessionLine(), "messages.jsonl" to message)
        assertTrue(manager(failing).import(input.inputStream(), null).isFailure)
        assertTrue(database.chatSessionDao().getAllOnce().isEmpty())
        assertEquals("original", target.readText())
    }

    @Test
    fun settingsFailureRollsBackDatabaseFilesAndRegisteredSettingUndo() = runBlocking {
        var setting = "original"
        coEvery { settings.apply(any(), any()) } coAnswers {
            val changes = secondArg<BackupRestoreChanges>()
            changes.record { setting = "original" }
            setting = "restored"
            throw IOException("injected settings failure")
        }
        val target = File(workspace, "file.txt").apply { writeText("original") }
        val input = archive("metadata.json" to metadata(), "workspaces/$name/file.txt" to "new",
            "chatSessions.jsonl" to sessionLine())
        assertTrue(manager().import(input.inputStream(), null).isFailure)
        assertTrue(database.chatSessionDao().getAllOnce().isEmpty())
        assertEquals("original", target.readText())
        assertEquals("original", setting)
    }

    @Test
    fun cancellationDoesNotCommitAndRunsCompensation() = runBlocking {
        coEvery { settings.apply(any(), any()) } throws CancellationException("cancel restore")
        val target = File(workspace, "file.txt").apply { writeText("original") }
        val input = archive("metadata.json" to metadata(), "workspaces/$name/file.txt" to "new",
            "chatSessions.jsonl" to sessionLine())
        var cancelled = false
        try { manager().import(input.inputStream(), null).getOrThrow() } catch (_: CancellationException) { cancelled = true }
        assertTrue(cancelled)
        assertEquals("original", target.readText())
        assertTrue(database.chatSessionDao().getAllOnce().isEmpty())
    }

    private fun execution(id: String = "session", parentId: String? = id, state: String = "ready") = SessionExecutionDto(
        id, ExecutionBinding("execution-$id", workspace.path, "/trees/$id", "builtin-alpine", "LOCAL_PROOT",
            isolation = "worktree", branch = "aharou/task", baseCommit = "a".repeat(40),
            gitRepositoryRoot = workspace.path, gitCommonDir = "${workspace.path}/.git",
            ready = state == "ready", preparationState = state),
        1, "[]", if (id.startsWith("pipeline:")) "pipeline" else "session", parentId)

    private fun executionLine(dto: SessionExecutionDto) = json.encodeToString(SessionExecutionDto.serializer(), dto)

    @Test
    fun executionSectionBeforeSessionsRestoresOwnershipAndInterruptsPreparation() = runBlocking {
        val dto = execution("pipeline:one", "session", "preparing")
        val input = archive("metadata.json" to metadata(), FILE_EXECUTIONS to executionLine(dto), "chatSessions.jsonl" to sessionLine())
        assertTrue(manager().import(input.inputStream(), null).isSuccess)
        val row = requireNotNull(database.sessionExecutionDao().get(dto.sessionId))
        assertEquals("session", row.ownerSessionId)
        assertEquals("pipeline", row.ownerKind)
        assertEquals("interrupted", row.state)
        assertEquals(dto.execution.executionRoot, row.executionRoot)
        assertEquals(dto.writePaths, row.writePaths)
    }

    @Test
    fun importedExecutionRequiresItsOriginalEnvironmentInsteadOfFallingBackToProject() = runBlocking {
        val dto = execution()
        val input = archive("metadata.json" to metadata(), "chatSessions.jsonl" to sessionLine(), FILE_EXECUTIONS to executionLine(dto))
        assertTrue(manager().import(input.inputStream(), null).isSuccess)
        val row = requireNotNull(database.sessionExecutionDao().get("session"))
        assertEquals(dto.execution.executionRoot, row.executionRoot)
        assertEquals(dto.execution.gitCommonDir, row.gitCommonDir)
        assertTrue(requireNotNull(database.chatSessionDao().getById("session")).executionBindingRequired)
    }

    @Test
    fun oldBackupPreservesExistingExecutionRequirementAndBinding() = runBlocking {
        val dto = execution()
        val row = SessionExecutionEntity.from("session", dto.execution).copy(createdAt = dto.createdAt, writePaths = dto.writePaths)
        database.chatSessionDao().upsert(ChatSessionEntity("session", "local", 1, 1, workspacePath = workspace.path, executionBindingRequired = true))
        database.sessionExecutionDao().insert(row)
        assertTrue(manager().import(archive("metadata.json" to metadata(), "chatSessions.jsonl" to sessionLine()).inputStream(), null).isSuccess)
        assertEquals(row, database.sessionExecutionDao().get("session"))
        assertTrue(requireNotNull(database.chatSessionDao().getById("session")).executionBindingRequired)
    }

    @Test
    fun oldBackupCannotClearAMissingButRequiredBinding() = runBlocking {
        database.chatSessionDao().upsert(ChatSessionEntity("session", "local", 1, 1, workspacePath = workspace.path, executionBindingRequired = true))
        assertTrue(manager().import(archive("metadata.json" to metadata(), "chatSessions.jsonl" to sessionLine()).inputStream(), null).isSuccess)
        assertTrue(requireNotNull(database.chatSessionDao().getById("session")).executionBindingRequired)
        assertEquals(null, database.sessionExecutionDao().get("session"))
    }

    @Test
    fun missingPipelineParentRollsBackImportedSessions() = runBlocking {
        val input = archive("metadata.json" to metadata(), "chatSessions.jsonl" to sessionLine(),
            FILE_EXECUTIONS to executionLine(execution("pipeline:one", "missing")))
        assertTrue(manager().import(input.inputStream(), null).isFailure)
        assertTrue(database.chatSessionDao().getAllOnce().isEmpty())
        assertTrue(database.sessionExecutionDao().page("", 100).isEmpty())
    }

    @Test
    fun conflictingExecutionCannotReplaceExistingBindingOrCommitSessionChanges() = runBlocking {
        val original = ChatSessionEntity("session", "local", 1, 1, workspacePath = workspace.path, executionBindingRequired = true)
        database.chatSessionDao().upsert(original)
        val dto = execution()
        val row = SessionExecutionEntity.from("session", dto.execution.copy(id = "local-execution"))
        database.sessionExecutionDao().insert(row)
        val input = archive("metadata.json" to metadata(), "chatSessions.jsonl" to sessionLine(), FILE_EXECUTIONS to executionLine(dto))
        assertTrue(manager().import(input.inputStream(), null).isFailure)
        assertEquals(row, database.sessionExecutionDao().get("session"))
        assertEquals(original, database.chatSessionDao().getById("session"))
    }

    @Test
    fun sharedExecutionIdentityCannotBeImportedWithDifferentDirectories() = runBlocking {
        val original = execution()
        val conflicting = execution("pipeline:one", "session").copy(execution = original.execution.copy(executionRoot = "/another-tree"))
        val input = archive("metadata.json" to metadata(), "chatSessions.jsonl" to sessionLine(),
            FILE_EXECUTIONS to "${executionLine(original)}\n${executionLine(conflicting)}")
        assertTrue(manager().import(input.inputStream(), null).isFailure)
        assertTrue(database.chatSessionDao().getAllOnce().isEmpty())
        assertTrue(database.sessionExecutionDao().page("", 100).isEmpty())
    }

    @Test
    fun duplicateExecutionOwnerIsRejectedBeforeWorkspaceWrites() = runBlocking {
        val target = File(workspace, "file.txt").apply { writeText("original") }
        val line = executionLine(execution())
        val input = archive("metadata.json" to metadata(), "workspaces/$name/file.txt" to "new",
            "chatSessions.jsonl" to sessionLine(), FILE_EXECUTIONS to "$line\n$line")
        assertTrue(manager().import(input.inputStream(), null).isFailure)
        assertEquals("original", target.readText())
        assertTrue(database.chatSessionDao().getAllOnce().isEmpty())
    }

    @Test
    fun legacyPipelineWithoutParentRemainsUnownedAfterImport() = runBlocking {
        val dto = execution("pipeline:old", null, "interrupted")
        val input = archive("metadata.json" to metadata(), "chatSessions.jsonl" to sessionLine(), FILE_EXECUTIONS to executionLine(dto))
        assertTrue(manager().import(input.inputStream(), null).isSuccess)
        assertEquals(null, database.sessionExecutionDao().get(dto.sessionId)?.ownerSessionId)
        assertTrue(database.sessionExecutionDao().pipelines("session").isEmpty())
    }

    @Test
    fun singleSessionExportRoundTripsItsOwnPipelineAndExcludesOtherOwners() = runBlocking {
        val parent = ChatSessionEntity("session", "local", 1, 1, workspacePath = workspace.path, executionBindingRequired = true)
        database.chatSessionDao().upsert(parent)
        val own = execution()
        val pipeline = execution("pipeline:mine", "session")
        val other = execution("pipeline:other", "other")
        listOf(own, pipeline, other).forEach { dto ->
            database.sessionExecutionDao().insert(SessionExecutionEntity.from(dto.sessionId, dto.execution).copy(
                createdAt = dto.createdAt, writePaths = dto.writePaths, ownerKind = dto.ownerKind, ownerSessionId = dto.ownerSessionId))
        }
        val bytes = ByteArrayOutputStream()
        manager().exportSession(parent.id, bytes)
        database.clearAllTables()
        assertTrue(manager().import(bytes.toByteArray().inputStream(), null).isSuccess)
        assertEquals(setOf("session", "pipeline:mine"), database.sessionExecutionDao().page("", 100).map { it.sessionId }.toSet())
        assertTrue(requireNotNull(database.chatSessionDao().getById("session")).executionBindingRequired)
        assertEquals("session", database.sessionExecutionDao().get("pipeline:mine")?.ownerSessionId)
    }

    @Test
    fun backupExportKeepsUnownedPipelineMetadataWithoutAssigningAParent() = runBlocking {
        val dto = execution("pipeline:old", null, "failed")
        database.sessionExecutionDao().insert(SessionExecutionEntity.from(dto.sessionId, dto.execution, "failed").copy(
            createdAt = dto.createdAt, writePaths = dto.writePaths, ownerKind = dto.ownerKind, ownerSessionId = null))
        val exported = mutableListOf<SessionExecutionDto>()
        ExecutionBackupSection(database).export(emptySet(), includeUnowned = true) { exported += it }
        assertEquals(listOf(dto), exported)
    }

    @Test
    fun cancellationAfterExecutionRestoreRollsBackBindingAndRequiredFlag() = runBlocking {
        coEvery { settings.apply(any(), any()) } throws CancellationException("cancel after execution restore")
        val input = archive("metadata.json" to metadata(), "chatSessions.jsonl" to sessionLine(), FILE_EXECUTIONS to executionLine(execution()))
        var cancelled = false
        try { manager().import(input.inputStream(), null).getOrThrow() } catch (_: CancellationException) { cancelled = true }
        assertTrue(cancelled)
        assertEquals(null, database.sessionExecutionDao().get("session"))
        assertEquals(null, database.chatSessionDao().getById("session"))
    }

    @Test
    fun restoringRemoteBindingRemapsOnlyLogicalProjectAndKeepsRemoteIdentity() = runBlocking {
        val source = execution().let { it.copy(execution = it.execution.copy(projectRoot = "/source/$name",
            executionRoot = "/remote/trees/one", projectExecutionRoot = "/remote/project", mode = "REMOTE_SSH",
            profileId = "ssh-profile", sshIdentity = "remote-identity", gitCommonDir = "/remote/project/.git")) }
        val sourceSession = json.encodeToString(ChatSessionDto.serializer(), session().copy(workspacePath = source.execution.projectRoot))
        val input = archive("metadata.json" to metadata(), "chatSessions.jsonl" to sourceSession, FILE_EXECUTIONS to executionLine(source))
        assertTrue(manager().import(input.inputStream(), null).isSuccess)
        val row = requireNotNull(database.sessionExecutionDao().get("session"))
        assertEquals(workspace.path, row.projectRoot)
        assertEquals("/remote/trees/one", row.executionRoot)
        assertEquals("/remote/project", row.projectExecutionRoot)
        assertEquals("remote-identity", row.sshIdentity)
        assertEquals("ssh-profile", row.profileId)
    }

    @Test
    fun singleSessionExportRoundTripsSummarySourcesAndArchivedOriginal() = runBlocking {
        database.chatSessionDao().upsert(ChatSessionEntity("session", "local", 1, 1, workspacePath = workspace.path))
        val store = MessageArchiveStore(File(context.filesDir, "message-archive"))
        val original = AgentMessageEntity("source", "session", "USER", "source".repeat(50_000), 10,
            isCompacted = true, compactedBySummaryId = "summary")
        val stored = store.prepareForStorage(original)
        database.agentMessageDao().insertAll(listOf(stored,
            AgentMessageEntity("marker", "session", "USER", "marker", 20, isCompactionMarker = true),
            AgentMessageEntity("summary", "session", "ASSISTANT", "summary", 21, isContextSummary = true)))
        val summary = com.aharou.feature.agent.data.local.entity.ContextSummaryEntity("summary", "session", "marker")
        val source = com.aharou.feature.agent.data.local.entity.ContextSummarySourceEntity("summary", "source", 0,
            com.aharou.feature.agent.domain.session.summarySourceFingerprint(stored))
        database.contextSummaryDao().insertRecord(summary)
        database.contextSummaryDao().insertSources(listOf(source))
        val bytes = ByteArrayOutputStream()
        manager().exportSession("session", bytes)
        database.clearAllTables()
        assertTrue(manager().import(bytes.toByteArray().inputStream(), null).isSuccess)
        assertEquals(listOf(summary), database.contextSummaryDao().records("session"))
        assertEquals(listOf(source), database.contextSummaryDao().sources("session"))
        assertEquals(original.content, store.restore(requireNotNull(database.agentMessageDao().getMessageById("source"))).content)
    }

    private suspend fun seedNestedHistory(id: String) {
        database.chatSessionDao().upsert(ChatSessionEntity(id, id, 1, 1, workspacePath = workspace.path, executionBindingRequired = true))
        database.todoItemDao().upsert(com.aharou.feature.agent.data.local.entity.TodoItemEntity("$id-todo", id, "pending", createdAt = 1, updatedAt = 1))
        val archives = MessageArchiveStore(File(context.filesDir, "message-archive"))
        val source = archives.prepareForStorage(AgentMessageEntity("$id-source", id, "USER", "original".repeat(30_000), 10,
            isCompacted = true, compactedBySummaryId = "$id-s1"))
        val marker = AgentMessageEntity("$id-m1", id, "USER", "marker", 20, isCompactionMarker = true,
            isCompacted = true, compactedBySummaryId = "$id-s2")
        val first = AgentMessageEntity("$id-s1", id, "ASSISTANT", "first summary", 21, isContextSummary = true,
            isCompacted = true, compactedBySummaryId = "$id-s2")
        database.agentMessageDao().insertAll(listOf(source, marker, first,
            AgentMessageEntity("$id-m2", id, "USER", "marker", 30, isCompactionMarker = true),
            AgentMessageEntity("$id-s2", id, "ASSISTANT", "second summary", 31, isContextSummary = true)))
        database.contextSummaryDao().insertRecord(ContextSummaryEntity("$id-s1", id, marker.id))
        database.contextSummaryDao().insertRecord(ContextSummaryEntity("$id-s2", id, "$id-m2"))
        database.contextSummaryDao().insertSources(listOf(
            ContextSummarySourceEntity("$id-s1", source.id, 0, summarySourceFingerprint(source)),
            ContextSummarySourceEntity("$id-s2", marker.id, 0, summarySourceFingerprint(marker)),
            ContextSummarySourceEntity("$id-s2", first.id, 1, summarySourceFingerprint(first))))
        val binding = execution(id)
        database.sessionExecutionDao().insert(SessionExecutionEntity.from(id, binding.execution).copy(writePaths = binding.writePaths))
        val pipeline = execution("pipeline:$id", id)
        database.sessionExecutionDao().insert(SessionExecutionEntity.from(pipeline.sessionId, pipeline.execution).copy(
            ownerKind = "pipeline", ownerSessionId = id, writePaths = "null"))
    }

    private val chatOptions = BackupOptions(providers = false, remoteConnections = false, mcpServers = false,
        permissionRules = false, appSettings = false, projectMemory = false)

    @Test
    fun fullBackupRoundTripsNestedSummariesOwnersAndConfiguredDeadline() = runBlocking {
        for (deadline in listOf(0, 600)) {
            database.clearAllTables()
            seedNestedHistory("one")
            seedNestedHistory("two")
            val general = mockk<GeneralSettingsRepository>(relaxed = true)
            coEvery { general.compactionTimeoutSec() } returns deadline
            val bytes = ByteArrayOutputStream()
            manager(general = general).export(null, chatOptions.copy(appSettings = true), bytes)
            database.clearAllTables()
            var applied: BackupMetadata? = null
            coEvery { settings.apply(any(), any()) } answers { applied = firstArg() }
            val restored = manager().import(bytes.toByteArray().inputStream(), null)
            assertTrue(restored.exceptionOrNull()?.toString(), restored.isSuccess)
            assertEquals(deadline, applied!!.compactionTimeoutSec)
            assertTrue(applied!!.includesAppSettings)
            for (id in listOf("one", "two")) {
                assertTrue(database.chatSessionDao().getById(id)!!.executionBindingRequired)
                assertEquals(execution(id).execution, database.sessionExecutionDao().get(id)!!.binding())
                assertEquals(id, database.sessionExecutionDao().get("pipeline:$id")!!.ownerSessionId)
                assertEquals(2, database.contextSummaryDao().records(id).size)
                assertEquals("$id-todo", database.todoItemDao().getBySessionOnce(id).single().id)
                assertFalse(ContextSummaryStore(database).repair(id))
                val source = requireNotNull(database.agentMessageDao().getMessageById("$id-source"))
                assertEquals("original".repeat(30_000), MessageArchiveStore(File(context.filesDir, "message-archive")).restore(source).content)
            }
        }
    }

    @Test
    fun cancellationAfterMixedHistoryRestoreRollsBackBindingsSummariesAndSettings() = runBlocking {
        seedNestedHistory("one")
        seedNestedHistory("two")
        val bytes = ByteArrayOutputStream()
        manager().export(null, chatOptions, bytes)
        database.clearAllTables()
        database.chatSessionDao().upsert(ChatSessionEntity("existing", "keep", 1, 1))
        var seconds = 120
        coEvery { settings.apply(any(), any()) } coAnswers {
            assertEquals(2, database.contextSummaryDao().records("one").size)
            assertEquals("two", database.sessionExecutionDao().get("pipeline:two")!!.ownerSessionId)
            val changes = secondArg<BackupRestoreChanges>()
            changes.record { seconds = 120 }
            seconds = 0
            throw CancellationException("cancel after mixed sections")
        }
        val result = runCatching { manager().import(bytes.toByteArray().inputStream(), null).getOrThrow() }
        assertTrue(result.exceptionOrNull() is CancellationException)
        assertEquals(120, seconds)
        assertEquals(listOf("existing"), database.chatSessionDao().getAllOnce().map { it.id })
        assertTrue(database.sessionExecutionDao().page("", 100).isEmpty())
        assertTrue(database.contextSummaryDao().records("one").isEmpty())
        assertTrue(database.contextSummaryDao().sources("two").isEmpty())
        assertTrue(database.todoItemDao().getAllOnce().isEmpty())
    }

    @Test
    fun outputFailureReleasesTheChatSnapshotAndKeepsTheOriginalHistory() = runBlocking {
        seedNestedHistory("session")
        val output = object : java.io.OutputStream() {
            override fun write(value: Int) { throw IOException("output failed") }
        }
        assertTrue(runCatching { manager().export(null, chatOptions, output) }.exceptionOrNull() is IOException)
        assertTrue(context.cacheDir.listFiles().orEmpty().none { it.name.startsWith("chat-backup-") })
        assertEquals(2, database.contextSummaryDao().records("session").size)
        assertTrue(database.chatSessionDao().getById("session")!!.executionBindingRequired)
    }

    @Test
    fun missingSummaryArchiveFailsBeforeWritingSingleSessionOutput() = runBlocking {
        seedNestedHistory("session")
        MessageArchiveStore(File(context.filesDir, "message-archive")).deleteMessage("session", "session-source")
        val output = ByteArrayOutputStream()
        assertTrue(runCatching { manager().exportSession("session", output) }.exceptionOrNull() is IOException)
        assertEquals(0, output.size())
        assertTrue(context.cacheDir.listFiles().orEmpty().none { it.name.startsWith("chat-backup-") })
    }

    @Test
    fun duplicateSummarySectionIsRejectedBeforeWorkspaceWrites() = runBlocking {
        val target = File(workspace, "file.txt").apply { writeText("original") }
        val input = archive("metadata.json" to metadata(), "workspaces/$name/file.txt" to "new",
            FILE_CONTEXT_SUMMARIES to "", FILE_CONTEXT_SUMMARIES to "", FILE_CONTEXT_SOURCES to "")
        assertTrue(manager().import(input.inputStream(), null).isFailure)
        assertEquals("original", target.readText())
    }

    @Test
    fun legacySnapshotHonorsAllProviderConflictStrategies() = runBlocking {
        val provider = ProviderDto("provider", "imported", "OPENAI", "", "https://example.invalid", "model")
        val snapshot = BackupSnapshot(80, createdAt = 0, providers = listOf(provider))
        val input = archive("snapshot.json" to json.encodeToString(BackupSnapshot.serializer(), snapshot))
        ProviderConflictStrategy.entries.forEach { strategy ->
            database.clearAllTables()
            database.aiProviderDao().insertProvider(AIProviderEntity("provider", "local", "OPENAI", "",
                baseUrl = "https://local.invalid", defaultModel = "model"))
            assertTrue(manager().import(input.inputStream(), null, providerConflict = strategy).isSuccess)
            val rows = database.aiProviderDao().getAllProvidersOnce()
            when (strategy) {
                ProviderConflictStrategy.KEEP_LOCAL -> assertEquals("local", rows.single().name)
                ProviderConflictStrategy.OVERWRITE -> assertEquals("imported", rows.single().name)
                ProviderConflictStrategy.KEEP_BOTH -> {
                    assertEquals(2, rows.size)
                    assertTrue(rows.any { it.id != "provider" })
                }
            }
        }
    }
}
