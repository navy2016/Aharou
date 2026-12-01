package com.aharou.feature.agent.domain.execution

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.aharou.feature.agent.data.local.database.AgentDatabase
import com.aharou.feature.agent.data.local.entity.SessionExecutionEntity
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(application = Application::class)
class SessionExecutionDaoTest {
    private lateinit var database: AgentDatabase
    private val binding = ExecutionBinding("execution", "/project", "/trees/one", "builtin-alpine", "LOCAL_PROOT", isolation = "worktree")

    @Before fun setUp() {
        database = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AgentDatabase::class.java).build()
    }

    @After fun tearDown() { database.close() }

    @Test fun readyStateRejectsLateFailureWithoutChangingTheBinding() = runTest {
        val dao = database.sessionExecutionDao()
        val row = SessionExecutionEntity.from("session", binding, SessionExecutionEntity.PREPARING).copy(writePaths = "[\"src\"]")
        dao.insert(row)
        assertEquals(1, dao.updateState("session", binding.id, SessionExecutionEntity.PREPARING, SessionExecutionEntity.READY))
        assertEquals(0, dao.updateState("session", binding.id, SessionExecutionEntity.PREPARING, SessionExecutionEntity.FAILED))
        assertEquals(row.copy(state = SessionExecutionEntity.READY), dao.get("session"))
        assertEquals(binding, dao.getExecution(binding.id)?.binding())
    }

    @Test fun failedStateRejectsLateReadyWithoutResurrectingTheExecution() = runTest {
        val dao = database.sessionExecutionDao()
        dao.insert(SessionExecutionEntity.from("session", binding, SessionExecutionEntity.PREPARING))
        assertEquals(1, dao.updateState("session", binding.id, SessionExecutionEntity.PREPARING, SessionExecutionEntity.FAILED))
        assertEquals(0, dao.updateState("session", binding.id, SessionExecutionEntity.PREPARING, SessionExecutionEntity.READY))
        assertEquals(SessionExecutionEntity.FAILED, dao.get("session")?.state)
        assertEquals(null, dao.getExecution(binding.id))
    }

    @Test fun startupInterruptionOnlyChangesPreparingRowsAndKeepsTheirMetadata() = runTest {
        val dao = database.sessionExecutionDao()
        val pending = SessionExecutionEntity.from("pending", binding, SessionExecutionEntity.PREPARING).copy(writePaths = "[]")
        val ready = pending.copy(sessionId = "ready", state = SessionExecutionEntity.READY)
        val failed = pending.copy(sessionId = "failed", state = SessionExecutionEntity.FAILED)
        listOf(pending, ready, failed).forEach { dao.insert(it) }
        assertEquals(1, dao.interruptPreparing())
        assertEquals(0, dao.interruptPreparing())
        assertEquals(pending.copy(state = SessionExecutionEntity.INTERRUPTED), dao.get("pending"))
        assertEquals(ready, dao.get("ready"))
        assertEquals(failed, dao.get("failed"))
        assertEquals(1, dao.updateState("pending", binding.id, SessionExecutionEntity.INTERRUPTED, SessionExecutionEntity.READY))
        assertEquals("[]", dao.get("pending")?.writePaths)
    }

    @Test fun pipelineLookupAndDeletionUseParentOwnershipNotSharedExecution() = runTest {
        val dao = database.sessionExecutionDao()
        val mine = SessionExecutionEntity.from("pipeline:mine", binding).copy(ownerKind = SessionExecutionEntity.PIPELINE, ownerSessionId = "parent")
        val other = mine.copy(sessionId = "pipeline:other", ownerSessionId = "other")
        val unknown = mine.copy(sessionId = "pipeline:old", ownerSessionId = null)
        val child = SessionExecutionEntity.from("child", binding)
        listOf(mine, other, unknown, child).forEach { dao.insert(it) }
        assertEquals(listOf(mine), dao.pipelines("parent"))
        assertEquals(4, dao.references(binding.id).size)
        dao.deletePipelines("parent")
        assertEquals(null, dao.get(mine.sessionId))
        assertEquals(other, dao.get(other.sessionId))
        assertEquals(unknown, dao.get(unknown.sessionId))
        assertEquals(child, dao.get(child.sessionId))
    }

    @Test fun updatingChatSessionDoesNotCascadeAwayPipelineOwnership() = runTest {
        val parent = com.aharou.feature.agent.data.local.entity.ChatSessionEntity("parent", "title", 1, 1, workspacePath = "/project")
        database.chatSessionDao().upsert(parent)
        val row = SessionExecutionEntity.from("pipeline:one", binding).copy(ownerKind = SessionExecutionEntity.PIPELINE, ownerSessionId = parent.id)
        database.sessionExecutionDao().insert(row)
        database.chatSessionDao().upsert(parent.copy(title = "new"))
        assertEquals(row, database.sessionExecutionDao().get(row.sessionId))
    }

    @Test fun conditionalUpdateMatchesBothOwnerAndExecutionIdentity() = runTest {
        val dao = database.sessionExecutionDao()
        val first = SessionExecutionEntity.from("first", binding, SessionExecutionEntity.PREPARING)
        val second = first.copy(sessionId = "second")
        dao.insert(first)
        dao.insert(second)
        assertEquals(0, dao.updateState("first", "stale", SessionExecutionEntity.PREPARING, SessionExecutionEntity.FAILED))
        assertEquals(1, dao.updateState("first", binding.id, SessionExecutionEntity.PREPARING, SessionExecutionEntity.READY))
        assertEquals(second, dao.get("second"))
        assertEquals(first.copy(state = SessionExecutionEntity.READY), dao.get("first"))
    }
}
