package com.aharou.feature.agent.domain.tool.subagent

import com.aharou.feature.agent.domain.execution.ExecutionBinding
import com.aharou.feature.agent.domain.execution.SessionExecutionRepository
import com.aharou.feature.agent.domain.execution.WorktreeManager
import com.aharou.feature.agent.domain.model.AgentContext
import com.aharou.feature.agent.domain.model.AgentMode
import com.aharou.feature.agent.domain.subagent.CommunicationEnabledSource
import com.aharou.feature.agent.domain.subagent.MaxRunningSource
import com.aharou.feature.agent.domain.subagent.SubAgentEventBus
import com.aharou.feature.workspace.domain.FileAccessProvider
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskExecutionWorkspacesTest {
    private var limit = 5
    private val executions = mockk<SessionExecutionRepository>(relaxed = true)
    private val worktrees = mockk<WorktreeManager>()
    private val events = SubAgentEventBus(MaxRunningSource { limit }, CommunicationEnabledSource { true })
    private val files = mockk<FileAccessProvider>()
    private val helper = TaskExecutionWorkspaces(executions, worktrees, events, files)
    private val parent = ExecutionBinding("parent", "/project", "/project", "builtin-alpine", "LOCAL_PROOT")
    private val isolated = parent.copy(id = "isolated", executionRoot = "/worktrees/isolated", isolation = "worktree")
    private val context = AgentContext(null, null, "/project", null, sessionId = "parent", executionBinding = parent)

    init { coEvery { executions.validate(any()) } answers { arg(0) } }

    @Test fun sharedChildInheritsTheParentsCurrentExecutionDirectory() = runTest {
        val prepared = helper.child("child", emptyMap(), context.copy(executionBinding = isolated))
        assertEquals(isolated, prepared.binding)
        coVerify(exactly = 1) { executions.attach("child", isolated, any(), any()) }
        coVerify(exactly = 0) { worktrees.prepare(any(), any(), any()) }
    }

    @Test fun onePipelineTreeIsReusedByAllChildrenAndRework() = runTest {
        coEvery { worktrees.preparePipeline("pipeline:one", "parent", parent) } returns WorktreeManager.Prepared(isolated, false)
        val group = helper.pipeline(mapOf("isolation" to JsonPrimitive("worktree")), context, "pipeline:one")
        for (id in listOf("upstream", "downstream", "rework")) assertEquals(isolated, helper.child(id, emptyMap(), group).binding)
        coVerify(exactly = 1) { worktrees.preparePipeline("pipeline:one", "parent", parent) }
    }

    @Test fun zeroDisablesPreparationBeforeCreatingAWorktree() = runTest {
        limit = 0
        assertTrue(runCatching { helper.pipeline(mapOf("isolation" to JsonPrimitive("worktree")), context, "pipeline:one") }.isFailure)
        coVerify(exactly = 0) { worktrees.preparePipeline(any(), any(), any()) }
    }

    @Test fun planCannotPrepareAWorktree() = runTest {
        assertTrue(runCatching { helper.child("child", mapOf("isolation" to JsonPrimitive("worktree")), context.copy(mode = AgentMode.PLAN)) }.isFailure)
        coVerify(exactly = 0) { worktrees.prepare(any(), any(), any()) }
    }

    @Test fun disablingDuringPreparationDoesNotFallBackToShared() = runTest {
        coEvery { worktrees.prepare("child", parent, null) } answers {
            limit = 0
            WorktreeManager.Prepared(isolated, false)
        }
        assertTrue(runCatching { helper.child("child", mapOf("isolation" to JsonPrimitive("worktree")), context) }.isFailure)
        coVerify(exactly = 0) { executions.attach("child", parent, any(), any()) }
        coVerify(exactly = 0) { executions.failed(any(), any()) }
    }

    @Test fun disablingAfterPipelinePreparationKeepsTheReadyBinding() = runTest {
        coEvery { worktrees.preparePipeline("pipeline:one", "parent", parent) } answers {
            limit = 0
            WorktreeManager.Prepared(isolated, false)
        }
        assertTrue(runCatching { helper.pipeline(mapOf("isolation" to JsonPrimitive("worktree")), context, "pipeline:one") }.isFailure)
        coVerify(exactly = 0) { executions.failed(any(), any()) }
    }

    @Test fun postPreparationValidationCancellationDoesNotRewritePreparationState() = runTest {
        coEvery { worktrees.prepare("child", parent, null) } returns WorktreeManager.Prepared(isolated, false)
        val cancellation = kotlinx.coroutines.CancellationException("cancelled after ready")
        coEvery { executions.validate(isolated) } throws cancellation
        val failure = runCatching { helper.child("child", mapOf("isolation" to JsonPrimitive("worktree")), context) }.exceptionOrNull()
        org.junit.Assert.assertSame(cancellation, failure)
        coVerify(exactly = 0) { executions.failed(any(), any()) }
    }

    @Test fun readOnlyScopeIsPassedToTheInitialWorktreeRegistration() = runTest {
        coEvery { worktrees.prepare("child", parent, emptySet()) } returns WorktreeManager.Prepared(isolated, false)
        helper.child("child", mapOf("isolation" to JsonPrimitive("worktree"), "writePaths" to kotlinx.serialization.json.JsonArray(emptyList())), context)
        coVerify(exactly = 1) { worktrees.prepare("child", parent, emptySet()) }
    }

    @Test fun sharedChildStoresItsScopeBeforeValidation() = runTest {
        helper.child("child", mapOf("writePaths" to kotlinx.serialization.json.JsonArray(listOf(JsonPrimitive(" src ")))), context)
        io.mockk.coVerifyOrder {
            executions.attach("child", parent, any(), setOf("src"))
            executions.validate(parent)
        }
    }

    @Test fun pipelineRevalidationRejectsAnyActiveReferenceBeforeGitValidation() = runTest {
        val row = com.aharou.feature.agent.data.local.entity.SessionExecutionEntity.from("pipeline:one", isolated)
            .copy(ownerKind = "pipeline", ownerSessionId = "parent")
        coEvery { executions.ownedPipeline("parent", "pipeline:one") } returns row
        coEvery { executions.references(isolated.id) } returns listOf("pipeline:one", "child")
        events.reserveSpawn("child", "parent", "work")
        assertTrue(runCatching { helper.revalidatePipeline("parent", "pipeline:one", isolated.id) }.isFailure)
        coVerify(exactly = 0) { worktrees.revalidatePipeline(any(), any(), any(), any()) }
    }

    @Test fun idlePipelineRevalidationWhileDisabledDoesNotLaunchOrReplaceParentBinding() = runTest {
        limit = 0
        val row = com.aharou.feature.agent.data.local.entity.SessionExecutionEntity.from("pipeline:one", isolated, "interrupted")
            .copy(ownerKind = "pipeline", ownerSessionId = "parent")
        coEvery { executions.ownedPipeline("parent", "pipeline:one") } returns row
        coEvery { executions.references(isolated.id) } returns listOf("pipeline:one")
        coEvery { worktrees.revalidatePipeline("parent", "pipeline:one", isolated.id, any()) } coAnswers {
            arg<suspend () -> Unit>(3).invoke()
            isolated
        }
        assertEquals(isolated, helper.revalidatePipeline("parent", "pipeline:one", isolated.id))
        coVerify(exactly = 0) { executions.attach("parent", any(), any(), any()) }
        assertEquals(0, events.activeCount)
    }

    @Test fun closedPipelineRemainsBusyWhileAChildOrForkUsesItsExecution() = runTest {
        val pipeline = events.openPipeline("parent")
        events.closePipeline(pipeline)
        coEvery { executions.references(isolated.id) } returns listOf(pipeline.ownerId, "child")
        val child = events.reserveSpawn("child", "parent", "work")
        assertTrue(helper.pipelineBusy(pipeline.ownerId, isolated.id))
        events.releaseReserved(child)
        val fork = events.acquireExecutionUse("fork", isolated.id)
        assertTrue(helper.pipelineBusy(pipeline.ownerId, isolated.id))
        events.releaseExecutionUse(fork)
        org.junit.Assert.assertFalse(helper.pipelineBusy(pipeline.ownerId, isolated.id))
    }

    @Test fun stalePipelineIdentityIsRejectedBeforeValidation() = runTest {
        val row = com.aharou.feature.agent.data.local.entity.SessionExecutionEntity.from("pipeline:one", isolated)
            .copy(ownerKind = "pipeline", ownerSessionId = "parent")
        coEvery { executions.ownedPipeline("parent", "pipeline:one") } returns row
        assertTrue(runCatching { helper.revalidatePipeline("parent", "pipeline:one", "stale") }.isFailure)
        coVerify(exactly = 0) { worktrees.revalidatePipeline(any(), any(), any(), any()) }
    }

    @Test fun sharedChildValidationFailureDoesNotInvalidateInheritedExecution() = runTest {
        coEvery { executions.validate(isolated) } throws java.io.IOException("SSH disconnected")
        assertTrue(runCatching { helper.child("child", emptyMap(), context.copy(executionBinding = isolated)) }.isFailure)
        coVerify(exactly = 0) { executions.failed(any(), any()) }
        coVerify(exactly = 0) { worktrees.prepare(any(), any(), any()) }
    }
}
