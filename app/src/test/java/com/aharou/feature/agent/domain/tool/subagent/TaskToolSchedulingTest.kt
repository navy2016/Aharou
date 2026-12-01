package com.aharou.feature.agent.domain.tool.subagent

import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.data.local.dao.ChatSessionDao
import com.aharou.feature.agent.data.local.entity.ChatSessionEntity
import com.aharou.feature.agent.domain.execution.ExecutionBinding
import com.aharou.feature.agent.domain.execution.SessionExecutionRepository
import com.aharou.feature.agent.domain.execution.WorktreeManager
import com.aharou.feature.agent.domain.model.AgentContext
import com.aharou.feature.agent.domain.session.SessionUseCase
import com.aharou.feature.agent.domain.subagent.CommunicationEnabledSource
import com.aharou.feature.agent.domain.subagent.MaxRunningSource
import com.aharou.feature.agent.domain.subagent.SubAgentEvent
import com.aharou.feature.agent.domain.subagent.SubAgentEventBus
import com.aharou.feature.agent.domain.subagent.SubAgentEventType
import com.aharou.feature.agent.domain.subagent.SubAgentWriteLease
import com.aharou.feature.agent.domain.tool.ToolResult
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class TaskToolSchedulingTest {
    private var limit = 3
    private val leases = SubAgentWriteLease()
    private val bus = SubAgentEventBus(MaxRunningSource { limit }, CommunicationEnabledSource { true }, leases)
    private val sessions = mockk<SessionUseCase>()
    private val dao = mockk<ChatSessionDao>()
    private val workspaces = mockk<TaskExecutionWorkspaces>()
    private val executions = mockk<SessionExecutionRepository>(relaxed = true)
    private val teams = mockk<TeamTasks>()
    private val workflows = mockk<WorkflowRunner>()
    private val tool = TaskTool(sessions, dao, mockk(relaxed = true), bus, mockk(relaxed = true), teams, workflows,
        mockk(), leases, mockk(relaxed = true), workspaces, executions)
    private val parent = ChatSessionEntity("parent", "parent", 1, 1, workspacePath = "/project")
    private val binding = ExecutionBinding("parent-execution", "/project", "/project", "builtin-alpine", "LOCAL_PROOT")
    private val context = AgentContext(null, null, "/project", null, sessionId = "parent", executionBinding = binding)
    private val rows = mutableMapOf("parent" to parent)

    @Before fun setUp() {
        mockkObject(FileLogger)
        every { FileLogger.i(any(), any()) } returns Unit
        every { FileLogger.w(any(), any(), any()) } returns Unit
        coEvery { sessions.getSessionById(any()) } answers { rows[firstArg<String>()] }
        every { sessions.newSubSessionEntity(any(), any(), any(), any(), any(), any(), any(), any()) } answers {
            parent.copy(id = firstArg<String>(), title = firstArg<String>(), parentId = "parent")
        }
        coEvery { sessions.upsertSession(any()) } answers { val row = firstArg<ChatSessionEntity>(); rows[row.id] = row }
        coEvery { dao.getSubSessionsByParentOnce("parent") } returns emptyList()
        coEvery { executions.record(any()) } returns null
        coEvery { workspaces.child(any(), any(), any()) } answers {
            val id = firstArg<String>()
            WorktreeManager.Prepared(binding.copy(id = id, executionRoot = "/trees/$id", isolation = "worktree"), false)
        }
        every { workspaces.resources(any(), any()) } answers {
            val execution = secondArg<ExecutionBinding>()
            firstArg<Set<String>>().mapTo(linkedSetOf()) { "local\u0000${execution.executionRoot}/$it" }
        }
        coEvery { workspaces.pipeline(any(), any(), any()) } answers { secondArg() }
    }

    @After fun tearDown() { unmockkObject(FileLogger) }

    private fun create(id: String, paths: String = "[]") = mapOf(
        "action" to JsonPrimitive("create"), "description" to JsonPrimitive(id), "prompt" to JsonPrimitive("work"),
        "isolation" to JsonPrimitive("worktree"), "writePaths" to Json.parseToJsonElement(paths))

    private fun pipeline(source: String) = mapOf("action" to JsonPrimitive("pipeline"),
        "isolation" to JsonPrimitive("worktree"), "pipeline" to Json.parseToJsonElement(source))

    @Test fun aSuspendedPreparationDoesNotBlockAnotherIndependentCreation() = runTest {
        val release = CompletableDeferred<Unit>()
        coEvery { workspaces.child("first", any(), any()) } coAnswers {
            release.await()
            WorktreeManager.Prepared(binding.copy(id = "first", executionRoot = "/trees/first", isolation = "worktree"), false)
        }
        val spawned = mutableListOf<String>()
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { bus.events.collect { if (it.type == SubAgentEventType.SPAWNED) spawned += it.subSessionId } }
        val first = async(start = CoroutineStart.UNDISPATCHED) { tool.executeWithContext(create("first"), context) }
        assertFalse(first.isCompleted)
        val second = tool.executeWithContext(create("second"), context)
        assertTrue(second is ToolResult.Success)
        assertEquals(2, bus.activeCount)
        release.complete(Unit)
        assertTrue(first.await() is ToolResult.Success)
        kotlinx.coroutines.yield()
        assertEquals(listOf("second", "first"), spawned)
        assertEquals(emptySet<String>(), leases.pathsFor("first"))
        assertEquals(emptySet<String>(), leases.pathsFor("second"))
    }

    @Test fun cancelledCreationReleasesOnlyItsOwnReservedSlot() = runTest {
        coEvery { workspaces.child("first", any(), any()) } coAnswers { awaitCancellation() }
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { bus.events.collect {} }
        val first = async(start = CoroutineStart.UNDISPATCHED) { tool.executeWithContext(create("first"), context) }
        assertTrue(tool.executeWithContext(create("second"), context) is ToolResult.Success)
        first.cancelAndJoin()
        assertEquals(setOf("second"), bus.activeSubSessionIds.value)
        coVerify(exactly = 0) { executions.failed(any(), any()) }
    }

    @Test fun stoppedPreparationCannotPublishWhenItFinishesLater() = runTest {
        val release = CompletableDeferred<Unit>()
        coEvery { workspaces.child("first", any(), any()) } coAnswers {
            release.await()
            WorktreeManager.Prepared(binding.copy(id = "first"), false)
        }
        val spawned = mutableListOf<SubAgentEvent>()
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { bus.events.collect { spawned += it } }
        val first = async(start = CoroutineStart.UNDISPATCHED) { tool.executeWithContext(create("first"), context) }
        val reserved = requireNotNull(bus.currentRun("first"))
        bus.stopReserved(SubAgentEvent("first", "parent", SubAgentEventType.STOPPED, runId = reserved.runId))
        release.complete(Unit)
        assertEquals("SPAWN_CANCELLED", (first.await() as ToolResult.Error).code)
        assertEquals(0, bus.activeCount)
        kotlinx.coroutines.yield()
        assertTrue(spawned.none { it.type == SubAgentEventType.SPAWNED })
    }

    @Test fun sessionWriteFailureReleasesTheReservationBeforeAnyPreparation() = runTest {
        coEvery { sessions.upsertSession(any()) } throws java.io.IOException("database failed")
        assertEquals("ISOLATION_PREPARATION_FAILED", (tool.executeWithContext(create("first"), context) as ToolResult.Error).code)
        assertEquals(0, bus.activeCount)
        coVerify(exactly = 0) { workspaces.child(any(), any(), any()) }
    }

    @Test fun conflictingClaimsRejectOnlyTheSecondPreparedTask() = runTest {
        every { workspaces.resources(any(), any()) } returns setOf("local\u0000/shared/config")
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { bus.events.collect {} }
        assertTrue(tool.executeWithContext(create("first", "[\"config\"]"), context) is ToolResult.Success)
        assertEquals("WRITE_CONFLICT", (tool.executeWithContext(create("second", "[\"config\"]"), context) as ToolResult.Error).code)
        assertEquals(setOf("first"), bus.activeSubSessionIds.value)
        assertEquals(setOf("config"), leases.pathsFor("first"))
    }

    @Test fun insufficientFirstLayerCapacityRejectsBeforeWorktreePreparation() = runTest {
        limit = 2
        bus.reserveSpawn("existing", "other", "work")
        val result = tool.executeWithContext(pipeline("""[{"id":"a","prompt":"read","writePaths":[]},{"id":"b","prompt":"read","writePaths":[]}]"""), context)
        assertEquals("MAX_SUBAGENTS_REACHED", (result as ToolResult.Error).code)
        coVerify(exactly = 0) { workspaces.pipeline(any(), any(), any()) }
        assertEquals(setOf("existing"), bus.activeSubSessionIds.value)
    }

    @Test fun firstLayerCapacityIsHeldDuringPreparationAndTransferredWithoutDoubleCharge() = runTest {
        limit = 1
        val release = CompletableDeferred<Unit>()
        var owner = ""
        coEvery { workspaces.pipeline(any(), any(), any()) } coAnswers {
            owner = thirdArg()
            assertTrue(bus.isFull)
            assertEquals(0, bus.activeCount)
            release.await()
            context
        }
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            bus.events.collect { if (it.type == SubAgentEventType.SPAWNED) bus.stopReserved(it.copy(type = SubAgentEventType.COMPLETED)) }
        }
        val running = async(start = CoroutineStart.UNDISPATCHED) {
            tool.executeWithContext(pipeline("""[{"id":"a","prompt":"read","writePaths":[]}]"""), context)
        }
        assertEquals("MAX_SUBAGENTS_REACHED", (tool.executeWithContext(create("other"), context) as ToolResult.Error).code)
        assertTrue(bus.pipelineActive(owner))
        release.complete(Unit)
        assertTrue(running.await() is ToolResult.Success)
        assertFalse(bus.isFull)
        assertFalse(bus.pipelineActive(owner))
    }

    @Test fun cancellingPipelinePreparationReturnsUnusedSlotsAndKeepsTheRecordedTree() = runTest {
        limit = 1
        var owner = ""
        coEvery { workspaces.pipeline(any(), any(), any()) } coAnswers { owner = thirdArg(); awaitCancellation() }
        val running = async(start = CoroutineStart.UNDISPATCHED) {
            tool.executeWithContext(pipeline("""[{"id":"a","prompt":"work"}]"""), context)
        }
        assertTrue(bus.isFull)
        running.cancelAndJoin()
        assertFalse(bus.isFull)
        assertFalse(bus.pipelineActive(owner))
        coVerify(exactly = 0) { sessions.upsertSession(any()) }
        coVerify(exactly = 0) { executions.forget(any()) }
    }

    @Test fun parentDeletionWhilePreparingPreventsLateChildCreation() = runTest {
        coEvery { workspaces.pipeline(any(), any(), any()) } answers { bus.forgetParent("parent"); context }
        val result = tool.executeWithContext(pipeline("""[{"id":"a","prompt":"work"}]"""), context)
        assertEquals("SPAWN_CANCELLED", (result as ToolResult.Error).code)
        coVerify(exactly = 0) { sessions.upsertSession(any()) }
        assertEquals(0, bus.activeCount)
        assertFalse(bus.isFull)
    }

    @Test fun failedPipelinePreparationReleasesAllLayerSlots() = runTest {
        limit = 2
        coEvery { workspaces.pipeline(any(), any(), any()) } throws java.io.IOException("Git failed")
        val result = tool.executeWithContext(pipeline("""[{"id":"a","prompt":"work"},{"id":"b","prompt":"work"}]"""), context)
        assertEquals("ISOLATION_PREPARATION_FAILED", (result as ToolResult.Error).code)
        bus.reserveSpawn("one", "other", "work")
        bus.reserveSpawn("two", "other", "work")
        assertEquals(2, bus.activeCount)
        coVerify(exactly = 0) { sessions.upsertSession(any()) }
    }

    @Test fun disablingAfterTreePreparationKeepsTheBindingAndReturnsCapacity() = runTest {
        coEvery { workspaces.pipeline(any(), any(), any()) } answers { limit = 0; context }
        val result = tool.executeWithContext(pipeline("""[{"id":"a","prompt":"work"}]"""), context)
        assertEquals(com.aharou.feature.agent.domain.subagent.SUBAGENTS_DISABLED_CODE, (result as ToolResult.Error).code)
        limit = 1
        assertFalse(bus.isFull)
        coVerify(exactly = 0) { executions.failed(any(), any()) }
        coVerify(exactly = 0) { sessions.upsertSession(any()) }
    }

    @Test fun invalidLaterLayerDoesNotCreateAWorktreeOrStartEarlierTasks() = runTest {
        val result = tool.executeWithContext(pipeline("""[
            {"id":"first","prompt":"read"},
            {"id":"a","prompt":"write","dependsOn":["first"],"writePaths":["src"]},
            {"id":"b","prompt":"write","dependsOn":["first"],"writePaths":["src/a.kt"]}
        ]"""), context)
        assertEquals("WRITE_CONFLICT", (result as ToolResult.Error).code)
        coVerify(exactly = 0) { workspaces.pipeline(any(), any(), any()) }
        coVerify(exactly = 0) { sessions.upsertSession(any()) }
    }

    @Test fun excessiveLaterLayerIsRejectedBeforePreparingItsTree() = runTest {
        limit = 1
        val result = tool.executeWithContext(pipeline("""[{"id":"first","prompt":"read"},{"id":"a","prompt":"work","dependsOn":["first"]},{"id":"b","prompt":"work","dependsOn":["first"]}]"""), context)
        assertEquals("TOO_MANY_IN_LAYER", (result as ToolResult.Error).code)
        coVerify(exactly = 0) { workspaces.pipeline(any(), any(), any()) }
    }

    @Test fun grantPersistsTheMergedScopeForTheSameExecutionBeforeOpeningIt() = runTest {
        rows["child"] = parent.copy(id = "child", parentId = "parent")
        val child = binding.copy(id = "child-execution", executionRoot = "/trees/child", isolation = "worktree")
        leases.register("child", setOf("src"), setOf("local\u0000/trees/child/src"))
        coEvery { executions.resolve("child", "/project") } returns child
        coEvery { executions.saveWritePaths("child", setOf("src", "docs"), child.id) } answers {
            assertEquals(setOf("src"), leases.pathsFor("child"))
        }
        val result = tool.executeWithContext(mapOf("action" to JsonPrimitive("grant"), "id" to JsonPrimitive("child"),
            "writePaths" to Json.parseToJsonElement("[\"docs\"]")), context)
        assertTrue(result is ToolResult.Success)
        coVerify(exactly = 1) { executions.saveWritePaths("child", setOf("src", "docs"), child.id) }
        assertEquals(setOf("src", "docs"), leases.pathsFor("child"))
    }

    @Test fun missingTeamDoesNotPrepareAWorktree() = runTest {
        coEvery { teams.run(any(), binding, any()) } returns ToolResult.Error("missing", "TEAM_NOT_FOUND")
        val result = tool.executeWithContext(mapOf("action" to JsonPrimitive("team_run"), "team" to JsonPrimitive("missing"),
            "goal" to JsonPrimitive("goal"), "isolation" to JsonPrimitive("worktree")), context)
        assertEquals("TEAM_NOT_FOUND", (result as ToolResult.Error).code)
        coVerify(exactly = 0) { workspaces.pipeline(any(), any(), any()) }
    }

    @Test fun workflowLayersAndReworkReuseOneTreeButAnotherInvocationGetsItsOwn() = runTest {
        val selected = mutableListOf<ExecutionBinding>()
        var trees = 0
        coEvery { workspaces.pipeline(any(), any(), any()) } answers {
            val incoming = secondArg<AgentContext>()
            val isolation = (firstArg<Map<String, JsonElement>>()["isolation"] as? JsonPrimitive)?.content
            if (isolation == "worktree") incoming.copy(executionBinding = binding.copy(id = "tree-${++trees}", executionRoot = "/trees/$trees", isolation = "worktree")) else incoming
        }
        coEvery { workspaces.child(any(), any(), any()) } answers {
            val current = requireNotNull(thirdArg<AgentContext>().executionBinding)
            selected += current
            WorktreeManager.Prepared(current, false)
        }
        val step = Json.parseToJsonElement("""[{"id":"step","description":"member","prompt":"work"}]""").jsonArray
        coEvery { workflows.run(any(), binding, any()) } coAnswers {
            val execute = thirdArg<suspend (JsonArray) -> ToolResult>()
            repeat(3) { assertTrue(execute(step) is ToolResult.Success) }
            ToolResult.Success(JsonPrimitive("done"))
        }
        var ids = 0
        every { sessions.newSubSessionEntity(any(), any(), any(), any(), any(), any(), any(), any()) } answers {
            parent.copy(id = "member-${++ids}", parentId = "parent")
        }
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            bus.events.collect { event ->
                if (event.type == SubAgentEventType.SPAWNED)
                    bus.stopReserved(event.copy(type = SubAgentEventType.COMPLETED))
            }
        }
        val args = mapOf("action" to JsonPrimitive("team_run"), "workflow" to JsonPrimitive("flow"),
            "goal" to JsonPrimitive("goal"), "isolation" to JsonPrimitive("worktree"))
        repeat(2) { tool.executeWithContext(args, context) }
        assertEquals(2, trees)
        assertEquals(listOf("tree-1", "tree-1", "tree-1", "tree-2", "tree-2", "tree-2"), selected.map { it.id })
        assertEquals(0, bus.activeCount)
    }
}
