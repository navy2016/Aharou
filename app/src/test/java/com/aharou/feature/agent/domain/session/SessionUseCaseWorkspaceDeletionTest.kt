package com.aharou.feature.agent.domain.session

import com.aharou.feature.agent.data.local.dao.AgentMessageDao
import com.aharou.feature.agent.data.local.dao.ChatSessionDao
import com.aharou.feature.agent.data.local.entity.ChatSessionEntity
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/** 删除工作区时按 workspacePath 级联清理会话与消息的行为。 */
class SessionUseCaseWorkspaceDeletionTest {

    private fun session(id: String, workspacePath: String, parentId: String? = null) = ChatSessionEntity(
        id = id,
        title = "t",
        createdAt = 0L,
        updatedAt = 0L,
        workspacePath = workspacePath,
        parentId = parentId
    )

    @Test
    fun deleteSessionsByWorkspace_deletesMessagesThenSessions() = runTest {
        val chatDao = mockk<ChatSessionDao>(relaxed = true)
        val messageDao = mockk<AgentMessageDao>(relaxed = true)
        coEvery { chatDao.getAllSessionsByWorkspaceOnce("/ws/a") } returns listOf(
            session("root", "/ws/a"),
            session("sub", "/ws/a", parentId = "root")
        )

        val archives = mockk<MessageArchiveStore>(relaxed = true)
        val useCase = SessionUseCase(chatDao, messageDao, archives, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true))
        val deleted = useCase.deleteSessionsByWorkspace("/ws/a")

        assertEquals(2, deleted)
        coVerify(exactly = 1) { messageDao.deleteBySession("root") }
        coVerify(exactly = 1) { messageDao.deleteBySession("sub") }
        coVerify(exactly = 1) { chatDao.deleteByWorkspace("/ws/a") }
        coVerify(exactly = 1) { archives.deleteSession("root") }
        coVerify(exactly = 1) { archives.deleteSession("sub") }
    }

    @Test
    fun parentDeletionRevokesPipelineCapacityBeforeDeletingDatabaseRows() = runTest {
        val chatDao = mockk<ChatSessionDao>(relaxed = true)
        val messageDao = mockk<AgentMessageDao>(relaxed = true)
        val events = com.aharou.feature.agent.domain.subagent.SubAgentEventBus(
            com.aharou.feature.agent.domain.subagent.MaxRunningSource { 1 },
            com.aharou.feature.agent.domain.subagent.CommunicationEnabledSource { true })
        val pipeline = events.openPipeline("parent")
        val reservation = events.reservePipelineLayer(pipeline, 1)
        val executions = mockk<com.aharou.feature.agent.domain.execution.SessionExecutionRepository>(relaxed = true)
        coEvery { chatDao.delete("parent") } answers {
            org.junit.Assert.assertFalse(events.pipelineActive(pipeline.ownerId))
            org.junit.Assert.assertFalse(events.isFull)
        }
        val useCase = SessionUseCase(chatDao, messageDao, mockk(relaxed = true), mockk(relaxed = true), executions, events)
        useCase.deleteSession("parent")
        org.junit.Assert.assertTrue(runCatching { events.transferPipelineSlot(reservation, "late", "work") }.isFailure)
        coVerify(exactly = 1) { executions.forget("parent") }
    }

    @Test
    fun deleteSessionsByWorkspace_noSessions_skipsDeletion() = runTest {
        val chatDao = mockk<ChatSessionDao>(relaxed = true)
        val messageDao = mockk<AgentMessageDao>(relaxed = true)
        coEvery { chatDao.getAllSessionsByWorkspaceOnce("/ws/empty") } returns emptyList()

        val archives = mockk<MessageArchiveStore>(relaxed = true)
        val useCase = SessionUseCase(chatDao, messageDao, archives, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true))
        val deleted = useCase.deleteSessionsByWorkspace("/ws/empty")

        assertEquals(0, deleted)
        coVerify(exactly = 0) { messageDao.deleteBySession(any()) }
        coVerify(exactly = 0) { chatDao.deleteByWorkspace(any()) }
        coVerify(exactly = 0) { archives.deleteSession(any()) }
    }
}