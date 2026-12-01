package com.aharou.feature.agent.domain.session

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.aharou.feature.agent.data.local.database.AgentDatabase
import com.aharou.feature.agent.data.local.entity.AgentMessageEntity
import com.aharou.feature.agent.data.local.entity.ChatSessionEntity
import com.aharou.feature.agent.data.local.entity.SessionExecutionEntity
import com.aharou.feature.agent.domain.execution.ExecutionBinding
import com.aharou.feature.agent.domain.execution.SessionExecutionRepository
import com.aharou.feature.agent.domain.subagent.SubAgentWriteLease
import com.aharou.feature.agent.presentation.MessageRole
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.test.runTest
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
class ContextMessageMutationsTest {
    @get:Rule val folder = TemporaryFolder()
    private lateinit var db: AgentDatabase
    private lateinit var persistence: MessagePersistenceUseCase
    private lateinit var store: ContextSummaryStore
    private lateinit var archives: MessageArchiveStore
    private val dao get() = db.agentMessageDao()
    private fun row(id: String, time: Long, role: String = "USER") = AgentMessageEntity(id, "s", role, id, time)

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AgentDatabase::class.java).build()
        archives = MessageArchiveStore(File(folder.root, "archive"))
        persistence = MessagePersistenceUseCase(dao, db, archives)
        store = ContextSummaryStore(db)
    }
    @After fun tearDown() { db.close() }
    private suspend fun seed() {
        db.chatSessionDao().upsert(ChatSessionEntity("s", "title", 0, 0))
        dao.insertAll(listOf(row("user", 10), row("active", 20, "ASSISTANT").copy(variantGroupId = "g"),
            row("inactive", 30, "ASSISTANT").copy(variantGroupId = "g", variantIndex = 1, isContextExcluded = true), row("tail", 100)))
        val snapshot = requireNotNull(store.capture("s", listOf("user", "active"), "tail"))
        assertTrue(store.commit(snapshot, listOf(row("marker", 98).copy(isCompactionMarker = true),
            row("summary", 99, "ASSISTANT").copy(isContextSummary = true))))
    }

    @Test fun oldTurnCannotPersistAfterSourceMutation() = runTest {
        seed()
        val version = persistence.mutationVersion("s")
        persistence.updateContent("user", "new goal")
        kotlinx.coroutines.withContext(HistoryMutationContext("s", version)) {
            persistence.persist("s", com.aharou.feature.agent.presentation.MessageRole.ASSISTANT, "old response", id = "late")
        }
        assertNull(dao.getMessageById("late"))
        kotlinx.coroutines.withContext(HistoryMutationContext("s", persistence.mutationVersion("s"))) {
            persistence.persist("s", com.aharou.feature.agent.presentation.MessageRole.ASSISTANT, "current response", id = "current")
        }
        assertEquals("current response", dao.getMessageById("current")!!.content)
    }

    @Test fun regenerationAcrossSummaryBoundaryRestoresItsUserSource() = runTest {
        seed()
        persistence.updateVariants("s", setOf("user")) { rows ->
            rows.filter { it.id == "active" }.map { it.copy(isContextExcluded = true) }
        }
        assertNull(dao.getMessageById("summary"))
        assertFalse(dao.getMessageById("user")!!.isCompacted)
        assertTrue(dao.getMessageById("active")!!.isContextExcluded)
    }

    @Test fun editingTailPreservesEarlierSummary() = runTest {
        seed()
        persistence.updateContent("tail", "new tail")
        assertNotNull(dao.getMessageById("summary"))
        assertEquals("new tail", dao.getMessageById("tail")!!.content)
    }

    @Test fun editingSourceRestoresItsOriginalContext() = runTest {
        seed()
        persistence.updateContent("user", "new goal")
        assertNull(dao.getMessageById("summary"))
        assertFalse(dao.getMessageById("active")!!.isCompacted)
        assertEquals("new goal", dao.getMessageById("user")!!.content)
    }

    @Test fun selectingAnotherVariantInvalidatesSummaryOfPreviousAnswer() = runTest {
        seed()
        assertEquals(1, persistence.selectVariant("s", "g", 1))
        assertNull(dao.getMessageById("summary"))
        assertTrue(dao.getMessageById("active")!!.isContextExcluded)
        assertFalse(dao.getMessageById("inactive")!!.isContextExcluded)
    }

    @Test fun deletingUnusedVariantPreservesSelectionAndSummary() = runTest {
        seed()
        assertEquals(0, persistence.deleteVariant("s", "g", 1))
        assertNotNull(dao.getMessageById("summary"))
        assertFalse(dao.getMessageById("active")!!.isContextExcluded)
        assertNull(dao.getMessageById("inactive"))
    }

    @Test fun deletingActiveVariantInvalidatesSummaryAndChoosesRemainingAnswer() = runTest {
        seed()
        assertEquals(0, persistence.deleteVariant("s", "g", 0))
        assertNull(dao.getMessageById("summary"))
        assertFalse(dao.getMessageById("inactive")!!.isContextExcluded)
        assertNull(dao.getMessageById("active"))
    }

    @Test fun conversationRewindInTailKeepsSummary() = runTest {
        seed()
        persistence.rewindConversation("s", 100)
        assertNotNull(dao.getMessageById("summary"))
        assertNull(dao.getMessageById("tail"))
        assertTrue(dao.getMessageById("user")!!.isCompacted)
    }

    @Test fun legacySummaryWithoutMarkerHasStableReplayIdentity() = runTest {
        db.chatSessionDao().upsert(ChatSessionEntity("s", "title", 0, 0))
        dao.insert(row("legacy-summary", 10, "ASSISTANT").copy(isContextSummary = true))
        val first = persistence.buildHistory("s", "[running]")
        persistence.invalidateHistory("s")
        val second = persistence.buildHistory("s", "[running]")
        assertEquals(first, second)
        assertEquals(com.aharou.feature.agent.domain.model.contextSummaryMarkerId("legacy-summary"),
            (first.first() as com.aharou.feature.agent.domain.model.AgentMessage.UserMessage).id)
    }

    private val execution = ExecutionBinding("execution", "/project", "/trees/one", "local", "LOCAL_PROOT",
        isolation = ExecutionBinding.WORKTREE, branch = "task", baseCommit = "a".repeat(40), gitCommonDir = "/project/.git")

    private suspend fun bind(state: String, scope: String? = "[]") {
        db.chatSessionDao().upsert(requireNotNull(db.chatSessionDao().getById("s")).copy(workspacePath = "/project", executionBindingRequired = true))
        db.sessionExecutionDao().insert(SessionExecutionEntity.from("s", execution, state).copy(writePaths = scope))
    }

    private suspend fun assertUnavailableFork(state: String?, scope: String? = "[]") {
        seed()
        if (state == null) db.chatSessionDao().upsert(requireNotNull(db.chatSessionDao().getById("s")).copy(
            workspacePath = "/project", executionBindingRequired = true)) else bind(state, scope)
        persistence.forkSession("s", dao.getMessagesBySessionOnce("s"), ChatSessionEntity("fork", "fork", 0, 0))
        assertTrue(requireNotNull(db.chatSessionDao().getById("fork")).executionBindingRequired)
        assertEquals("/project", db.chatSessionDao().getById("fork")!!.workspacePath)
        val row = db.sessionExecutionDao().get("fork")
        if (state == null) assertNull(row) else {
            assertEquals(if (state == SessionExecutionEntity.PREPARING) SessionExecutionEntity.INTERRUPTED else state, row!!.state)
            assertEquals(execution.id, row.executionId)
            assertEquals(scope, row.writePaths)
        }
        val repository = SessionExecutionRepository(db.sessionExecutionDao(), db.chatSessionDao(), mockk(), mockk(), mockk(),
            dagger.Lazy { mockk<com.aharou.feature.workspace.domain.FileAccessProvider>() }, SubAgentWriteLease())
        assertTrue(runCatching { repository.resolve("fork", "/other") }.exceptionOrNull() is java.io.IOException)
        assertEquals(1, db.contextSummaryDao().records("fork").size)
    }

    @Test fun interruptedForkRetainsItsExecutionAndReadOnlyScope() = runTest { assertUnavailableFork(SessionExecutionEntity.INTERRUPTED) }

    @Test fun failedForkRetainsItsExecutionFailure() = runTest { assertUnavailableFork(SessionExecutionEntity.FAILED) }

    @Test fun preparingForkDoesNotAcquireTheOriginalPreparationTask() = runTest { assertUnavailableFork(SessionExecutionEntity.PREPARING) }

    @Test fun missingRequiredForkBindingCannotResolveTheParentProject() = runTest { assertUnavailableFork(null) }

    @Test fun forkDoesNotInventAnUnknownWriteScope() = runTest { assertUnavailableFork(SessionExecutionEntity.INTERRUPTED, null) }

    @Test fun readyForkKeepsExecutionSummaryAndArchivedOriginalTogether() = runTest {
        seed()
        val user = requireNotNull(dao.getMessageById("user"))
        val longContent = "original".repeat(30_000)
        val stored = archives.prepareForStorage(user.copy(content = longContent))
        dao.insert(stored)
        db.contextSummaryDao().deleteSources(listOf("summary"))
        db.contextSummaryDao().insertSources(listOf(stored, requireNotNull(dao.getMessageById("active"))).mapIndexed { position, row ->
            com.aharou.feature.agent.data.local.entity.ContextSummarySourceEntity("summary", row.id, position, summarySourceFingerprint(row))
        })
        bind(SessionExecutionEntity.READY, "null")
        persistence.forkSession("s", dao.getMessagesBySessionOnce("s"), ChatSessionEntity("fork", "fork", 5, 5))
        val row = requireNotNull(db.sessionExecutionDao().get("fork"))
        assertEquals(execution, row.binding())
        assertEquals(SessionExecutionEntity.SESSION, row.ownerKind)
        assertEquals("fork", row.ownerSessionId)
        assertEquals("null", row.writePaths)
        assertTrue(db.chatSessionDao().getById("fork")!!.executionBindingRequired)
        val copied = dao.getMessagesBySessionOnce("fork").first { it.role == "USER" && it.isCompacted }
        assertEquals(longContent, archives.restore(copied).content)
        assertFalse(store.repair("fork"))
        assertEquals(1, db.contextSummaryDao().records("fork").size)
        assertEquals(SessionExecutionEntity.READY, db.sessionExecutionDao().get("s")!!.state)
    }

    @Test fun executionChangeDuringForkArchiveReadRollsBackTheWholeFork() = runTest {
        seed()
        bind(SessionExecutionEntity.READY)
        val delayed = mockk<MessageArchiveStore>()
        var changed = false
        coEvery { delayed.restore(any()) } coAnswers {
            if (!changed) {
                changed = true
                db.sessionExecutionDao().updateWritePaths("s", "[\"src\"]")
            }
            archives.restore(firstArg())
        }
        coEvery { delayed.prepareForStorage(any()) } coAnswers { archives.prepareForStorage(firstArg()) }
        val useCase = MessagePersistenceUseCase(dao, db, delayed)
        assertTrue(runCatching { useCase.forkSession("s", dao.getMessagesBySessionOnce("s"), ChatSessionEntity("fork", "fork", 0, 0)) }.isFailure)
        assertNull(db.chatSessionDao().getById("fork"))
        assertNull(db.sessionExecutionDao().get("fork"))
        assertTrue(dao.getMessagesBySessionOnce("fork").isEmpty())
        assertTrue(db.contextSummaryDao().records("fork").isEmpty())
    }

    @Test fun missingBindingRequirementChangeDuringForkIsRechecked() = runTest {
        seed()
        val delayed = mockk<MessageArchiveStore>()
        coEvery { delayed.restore(any()) } coAnswers {
            db.chatSessionDao().upsert(requireNotNull(db.chatSessionDao().getById("s")).copy(executionBindingRequired = true))
            archives.restore(firstArg())
        }
        coEvery { delayed.prepareForStorage(any()) } coAnswers { archives.prepareForStorage(firstArg()) }
        val useCase = MessagePersistenceUseCase(dao, db, delayed)
        assertTrue(runCatching { useCase.forkSession("s", dao.getMessagesBySessionOnce("s"), ChatSessionEntity("fork", "fork", 0, 0)) }.isFailure)
        assertNull(db.chatSessionDao().getById("fork"))
    }

    private suspend fun assertSuspendedWriteIsRejected(role: MessageRole) = coroutineScope {
        seed()
        val blocked = mockk<MessageArchiveStore>()
        val reached = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        coEvery { blocked.prepareForStorage(any()) } coAnswers {
            val row = firstArg<AgentMessageEntity>()
            val stored = archives.prepareForStorage(row)
            if (row.id == "late") { reached.complete(Unit); resume.await() }
            stored
        }
        val useCase = MessagePersistenceUseCase(dao, db, blocked)
        val version = useCase.mutationVersion("s")
        val writing = async {
            withContext(HistoryMutationContext("s", version)) {
                useCase.persist("s", role, "late".repeat(50_000), id = "late", toolCallId = if (role == MessageRole.TOOL) "call" else null)
            }
        }
        try {
            reached.await()
            useCase.updateContent("tail", "new tail")
        } finally { resume.complete(Unit) }
        writing.await()
        assertNull(dao.getMessageById("late"))
        assertEquals("new tail", dao.getMessageById("tail")!!.content)
        assertNotNull(dao.getMessageById("summary"))
    }

    @Test fun answerSuspendedAfterInitialVersionCheckCannotWriteAfterMutation() = runTest { assertSuspendedWriteIsRejected(MessageRole.ASSISTANT) }

    @Test fun toolResultSuspendedAfterInitialVersionCheckCannotWriteAfterMutation() = runTest { assertSuspendedWriteIsRejected(MessageRole.TOOL) }

    @Test fun forkBeforeSummaryCopiesOnlyOriginalPrefix() = runTest {
        seed()
        val rows = dao.getMessagesBySessionOnce("s")
        persistence.forkSession("s", rows.take(1), ChatSessionEntity("fork", "fork", 0, 0))
        val copied = dao.getMessagesBySessionOnce("fork")
        assertEquals(listOf("user"), copied.map { it.content })
        assertFalse(copied.single().isCompacted)
        assertNull(copied.single().compactedBySummaryId)
    }

    @Test fun forkAfterSummaryRemapsAndReplaysItsDependencies() = runTest {
        seed()
        persistence.forkSession("s", dao.getMessagesBySessionOnce("s"), ChatSessionEntity("fork", "fork", 0, 0))
        assertEquals(1, db.contextSummaryDao().records("fork").size)
        assertEquals(2, db.contextSummaryDao().sources("fork").size)
        assertFalse(store.repair("fork"))
        assertTrue(persistence.buildHistory("fork", "[running]").isNotEmpty())
    }
}
