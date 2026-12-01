package com.aharou.feature.agent.domain.tool.subagent

import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.domain.subagent.AgentDefinition
import com.aharou.feature.agent.domain.subagent.AgentDefinitionEntry
import com.aharou.feature.agent.domain.subagent.AgentDefinitionRepository
import com.aharou.feature.agent.domain.subagent.AgentDefinitionScope
import com.aharou.feature.agent.domain.subagent.AgentTeam
import com.aharou.feature.agent.domain.subagent.AgentTeamEntry
import com.aharou.feature.agent.domain.subagent.AgentTeamRepository
import com.aharou.feature.agent.domain.subagent.MaxRunningSource
import com.aharou.feature.agent.domain.subagent.TeamStage
import com.aharou.feature.agent.domain.subagent.TeamTask
import com.aharou.feature.agent.domain.teamworkflow.TeamWorkflow
import com.aharou.feature.agent.domain.teamworkflow.TeamWorkflowRepository
import com.aharou.feature.agent.domain.teamworkflow.WorkflowTeamRef
import com.aharou.feature.agent.domain.tool.ToolResult
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class WorkflowRunnerPreflightTest {
    private val workflows = mockk<TeamWorkflowRepository>()
    private val teams = mockk<AgentTeamRepository>()
    private val agents = mockk<AgentDefinitionRepository>()
    private val runner = WorkflowRunner(workflows, teams, agents, MaxRunningSource { 5 })
    private val args = mapOf("workflow" to JsonPrimitive("flow"), "goal" to JsonPrimitive("goal"))
    private val definition = AgentDefinition("worker", "worker", prompt = "work")

    private fun team(name: String, tasks: List<TeamTask> = listOf(TeamTask(agent = "worker", prompt = "work"))) =
        AgentTeamEntry(AgentTeam(name, "", listOf(TeamStage("stage", tasks)), ""), AgentDefinitionScope.GLOBAL)

    @Before fun setUp() {
        mockkObject(FileLogger)
        every { FileLogger.i(any(), any()) } returns Unit
        every { FileLogger.e(any(), any(), any()) } returns Unit
        every { workflows.find("flow") } returns TeamWorkflow("flow", "", listOf(WorkflowTeamRef("first"), WorkflowTeamRef("later")), "")
        every { agents.listEnabled() } returns listOf(AgentDefinitionEntry(definition, AgentDefinitionScope.GLOBAL))
    }

    @After fun tearDown() { unmockkObject(FileLogger) }

    @Test fun missingLaterTeamIsRejectedBeforeAnyPipelineCallback() = runTest {
        every { teams.listAll() } returns listOf(team("first"))
        var calls = 0
        val result = runner.run(args) { calls++; ToolResult.Success(JsonPrimitive("unexpected")) }
        assertEquals("TEAM_NOT_FOUND", (result as ToolResult.Error).code)
        assertEquals(0, calls)
    }

    @Test fun invalidLaterRoleIsRejectedBeforeTheValidFirstTeamRuns() = runTest {
        every { teams.listAll() } returns listOf(team("first"), team("later", listOf(TeamTask(agent = "missing", prompt = "work"))))
        var calls = 0
        val result = runner.run(args) { calls++; ToolResult.Success(JsonPrimitive("unexpected")) }
        assertEquals("AGENT_NOT_FOUND", (result as ToolResult.Error).code)
        assertEquals(0, calls)
    }

    @Test fun overlappingLaterTasksAreRejectedBeforeAnyPipelineCallback() = runTest {
        every { teams.listAll() } returns listOf(team("first"), team("later", listOf(
            TeamTask(agent = "worker", prompt = "a", writePaths = listOf("src")),
            TeamTask(agent = "worker", prompt = "b", writePaths = listOf("src/a.kt")))))
        var calls = 0
        val result = runner.run(args) { calls++; ToolResult.Success(JsonPrimitive("unexpected")) }
        assertEquals("WRITE_CONFLICT", (result as ToolResult.Error).code)
        assertEquals(0, calls)
    }

    @Test fun validPlansReachTheExecutorAndPreserveItsFailure() = runTest {
        every { teams.listAll() } returns listOf(team("first"), team("later"))
        var calls = 0
        val result = runner.run(args) { pipeline ->
            calls++
            assertTrue(pipeline.isNotEmpty())
            ToolResult.Error("preparation rejected", "ISOLATION_PREPARATION_FAILED")
        }
        assertEquals(1, calls)
        assertEquals("ISOLATION_PREPARATION_FAILED", (result as ToolResult.Error).code)
    }
}
