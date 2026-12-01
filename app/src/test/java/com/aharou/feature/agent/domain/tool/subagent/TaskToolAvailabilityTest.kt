package com.aharou.feature.agent.domain.tool.subagent

import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.data.local.dao.ChatSessionDao
import com.aharou.feature.agent.data.local.entity.ChatSessionEntity
import com.aharou.feature.agent.domain.model.AgentContext
import com.aharou.feature.agent.domain.session.SessionUseCase
import com.aharou.feature.agent.domain.subagent.CommunicationEnabledSource
import com.aharou.feature.agent.domain.subagent.MaxRunningSource
import com.aharou.feature.agent.domain.subagent.SubAgentEventBus
import com.aharou.feature.agent.domain.subagent.SubAgentEvent
import com.aharou.feature.agent.domain.subagent.SubAgentEventType
import com.aharou.feature.agent.domain.subagent.SubAgentWriteLease
import com.aharou.feature.agent.domain.tool.ToolResult
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class TaskToolAvailabilityTest {
    private var limit = 0
    private val sessions = mockk<SessionUseCase>(relaxed = true)
    private val dao = mockk<ChatSessionDao>(relaxed = true)
    private val leases = SubAgentWriteLease()
    private val bus = SubAgentEventBus(MaxRunningSource { limit }, CommunicationEnabledSource { true }, leases)
    private val workspaces = mockk<TaskExecutionWorkspaces>(relaxed = true)
    private val executions = mockk<com.aharou.feature.agent.domain.execution.SessionExecutionRepository>(relaxed = true)
    private val tool = TaskTool(sessions, dao, mockk(relaxed = true), bus, mockk(relaxed = true),
        mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), leases, mockk(relaxed = true),
        workspaces, executions)
    private val context = AgentContext(null, null, "/project", null, sessionId = "parent")

    @Before
    fun setUp() {
        coEvery { sessions.getSessionById("sub") } returns ChatSessionEntity("sub", "child", 1, 1, parentId = "parent")
        coEvery { executions.record(any()) } returns null
        mockkObject(FileLogger)
        every { FileLogger.i(any(), any()) } returns Unit
        every { FileLogger.w(any(), any(), any()) } returns Unit
    }

    @After
    fun tearDown() { unmockkObject(FileLogger) }

    @Test
    fun publicationFailureReleasesReservationAndPreservesPreparedExecution() = runTest {
        limit = 1
        val parent = ChatSessionEntity("parent", "parent", 1, 1, workspacePath = "/project")
        val child = parent.copy(id = "child", parentId = "parent")
        val binding = com.aharou.feature.agent.domain.execution.ExecutionBinding("execution", "/project", "/trees/child", "builtin-alpine", "LOCAL_PROOT", isolation = "worktree")
        coEvery { sessions.getSessionById("parent") } returns parent
        every { sessions.newSubSessionEntity(any(), any(), any(), any(), any(), any(), any(), any()) } returns child
        coEvery { workspaces.child("child", any(), context) } returns com.aharou.feature.agent.domain.execution.WorktreeManager.Prepared(binding, false)
        val result = tool.executeWithContext(mapOf("action" to JsonPrimitive("create"), "prompt" to JsonPrimitive("task")), context)
        assertEquals("SPAWN_CANCELLED", (result as ToolResult.Error).code)
        assertEquals(0, bus.activeCount)
        coVerify(exactly = 0) { executions.failed(any(), any()) }
        coVerify(exactly = 1) { workspaces.child("child", any(), context) }
    }

    @Test
    fun revalidationWhileDisabledOnlyChecksTheOwnedExecutionWithoutStartingATask() = runTest {
        val binding = com.aharou.feature.agent.domain.execution.ExecutionBinding("execution", "/project", "/trees/sub", "builtin-alpine", "LOCAL_PROOT", isolation = "worktree")
        coEvery { workspaces.revalidate("sub", "execution") } returns binding
        val result = tool.executeWithContext(mapOf("action" to JsonPrimitive("revalidate"), "id" to JsonPrimitive("sub"), "executionId" to JsonPrimitive("execution")), context)
        assertTrue(result is ToolResult.Success)
        assertEquals("ready", (result as ToolResult.Success).data.jsonObject.getValue("executionState").jsonPrimitive.content)
        assertEquals(0, bus.activeCount)
        coVerify(exactly = 0) { sessions.upsertSession(any()) }
        coVerify(exactly = 0) { workspaces.child(any(), any(), any()) }
    }

    @Test
    fun revalidationRejectsForeignSessionMissingIdentityAndActiveRun() = runTest {
        val args = mapOf("action" to JsonPrimitive("revalidate"), "id" to JsonPrimitive("sub"), "executionId" to JsonPrimitive("execution"))
        assertEquals("INVALID_ARGS", (tool.executeWithContext(args - "executionId", context) as ToolResult.Error).code)
        assertEquals("NOT_YOUR_SUBAGENT", (tool.executeWithContext(args, context.copy(sessionId = "other")) as ToolResult.Error).code)
        limit = 1
        bus.reserveSpawn("sub", "parent", "preparing")
        assertEquals("EXECUTION_BUSY", (tool.executeWithContext(args, context) as ToolResult.Error).code)
        coVerify(exactly = 0) { workspaces.revalidate(any(), any()) }
    }

    @Test
    fun revalidationFailureAndCancellationNeverCreateOrPublishATask() = runTest {
        val args = mapOf("action" to JsonPrimitive("revalidate"), "id" to JsonPrimitive("sub"), "executionId" to JsonPrimitive("execution"))
        coEvery { workspaces.revalidate("sub", "execution") } throws java.io.IOException("registration changed")
        assertEquals("EXECUTION_REVALIDATION_FAILED", (tool.executeWithContext(args, context) as ToolResult.Error).code)
        val cancellation = kotlinx.coroutines.CancellationException("cancelled")
        coEvery { workspaces.revalidate("sub", "execution") } throws cancellation
        org.junit.Assert.assertSame(cancellation, runCatching { tool.executeWithContext(args, context) }.exceptionOrNull())
        assertEquals(0, bus.activeCount)
        coVerify(exactly = 0) { sessions.upsertSession(any()) }
    }

    @Test
    fun readIncludesInterruptedExecutionDirectoryAndIdentity() = runTest {
        val binding = com.aharou.feature.agent.domain.execution.ExecutionBinding("execution", "/project", "/trees/sub", "builtin-alpine", "LOCAL_PROOT", isolation = "worktree")
        coEvery { executions.record("sub") } returns com.aharou.feature.agent.data.local.entity.SessionExecutionEntity.from("sub", binding, "interrupted")
        val result = tool.executeWithContext(mapOf("action" to JsonPrimitive("read"), "id" to JsonPrimitive("sub")), context) as ToolResult.Success
        assertEquals("interrupted", result.data.jsonObject.getValue("executionState").jsonPrimitive.content)
        assertEquals(binding.executionRoot, result.data.jsonObject.getValue("executionRoot").jsonPrimitive.content)
        assertEquals(binding.id, result.data.jsonObject.getValue("executionId").jsonPrimitive.content)
    }

    @Test
    fun pipelineReadAndListExposeOnlyTheParentsRegisteredExecution() = runTest {
        val binding = com.aharou.feature.agent.domain.execution.ExecutionBinding("execution", "/project", "/trees/one", "builtin-alpine", "LOCAL_PROOT", isolation = "worktree")
        val row = com.aharou.feature.agent.data.local.entity.SessionExecutionEntity.from("pipeline:one", binding, "interrupted")
            .copy(ownerKind = "pipeline", ownerSessionId = "parent")
        coEvery { executions.ownedPipeline("parent", row.sessionId) } returns row
        coEvery { executions.pipelines("parent") } returns listOf(row)
        val read = tool.executeWithContext(mapOf("action" to JsonPrimitive("read"), "id" to JsonPrimitive(row.sessionId)), context) as ToolResult.Success
        assertEquals("parent", read.data.jsonObject.getValue("ownerSessionId").jsonPrimitive.content)
        assertEquals("interrupted", read.data.jsonObject.getValue("executionState").jsonPrimitive.content)
        val listed = tool.executeWithContext(mapOf("action" to JsonPrimitive("list")), context) as ToolResult.Success
        val pipelines = listed.data.jsonObject.getValue("pipelines") as kotlinx.serialization.json.JsonArray
        assertEquals(row.sessionId, pipelines.single().jsonObject.getValue("id").jsonPrimitive.content)
        coEvery { executions.ownedPipeline("other", row.sessionId) } throws java.io.IOException("not owned")
        assertEquals("PIPELINE_UNAVAILABLE", (tool.executeWithContext(mapOf("action" to JsonPrimitive("read"), "id" to JsonPrimitive(row.sessionId)), context.copy(sessionId = "other")) as ToolResult.Error).code)
    }

    @Test
    fun disabledPipelineRevalidationUsesExplicitParentOwnerAndExecution() = runTest {
        val binding = com.aharou.feature.agent.domain.execution.ExecutionBinding("execution", "/project", "/trees/one", "builtin-alpine", "LOCAL_PROOT", isolation = "worktree")
        coEvery { workspaces.revalidatePipeline("parent", "pipeline:one", "execution") } returns binding
        val result = tool.executeWithContext(mapOf("action" to JsonPrimitive("revalidate"), "id" to JsonPrimitive("pipeline:one"), "executionId" to JsonPrimitive("execution")), context)
        assertTrue(result is ToolResult.Success)
        coVerify(exactly = 1) { workspaces.revalidatePipeline("parent", "pipeline:one", "execution") }
        coVerify(exactly = 0) { sessions.upsertSession(any()) }
        assertEquals(0, bus.activeCount)
    }

    @Test
    fun zeroRejectsAllLaunchActionsBeforeCreatingSessions() = runTest {
        for (action in listOf("create", "pipeline", "team_run")) {
            val result = tool.executeWithContext(mapOf("action" to JsonPrimitive(action)), context)
            assertEquals("SUBAGENTS_DISABLED", (result as ToolResult.Error).code)
        }
        coVerify(exactly = 0) { sessions.upsertSession(any()) }
        assertEquals(0, bus.activeCount)
        assertFalse(tool.description.contains("默认直接派"))
    }

    @Test
    fun zeroBlocksIdleSendButAllowsCoordinationForAnAlreadyRunningTurn() = runTest {
        val args = mapOf("action" to JsonPrimitive("send"), "id" to JsonPrimitive("sub"), "message" to JsonPrimitive("update"))
        assertEquals("SUBAGENTS_DISABLED", (tool.executeWithContext(args, context) as ToolResult.Error).code)
        limit = 1
        val run = requireNotNull(bus.beginRun("sub", "parent", 1))
        limit = 0
        assertTrue(tool.executeWithContext(args, context) is ToolResult.Success)
        assertTrue(bus.isCurrentRun(run))
        bus.finishRun(run, SubAgentEvent("sub", "parent", SubAgentEventType.COMPLETED, runId = run.runId))
        assertEquals("SUBAGENTS_DISABLED", (tool.executeWithContext(args, context) as ToolResult.Error).code)
    }

    @Test
    fun zeroKeepsTaskManagementAvailable() = runTest {
        for (action in listOf("read", "list", "stop", "del")) {
            val result = tool.executeWithContext(mapOf("action" to JsonPrimitive(action), "id" to JsonPrimitive("sub")), context)
            assertTrue("$action: $result", result is ToolResult.Success)
        }
    }
}
