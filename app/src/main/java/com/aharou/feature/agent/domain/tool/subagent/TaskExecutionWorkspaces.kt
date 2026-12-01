package com.aharou.feature.agent.domain.tool.subagent

import com.aharou.feature.agent.domain.execution.ExecutionBinding
import com.aharou.feature.agent.domain.execution.SessionExecutionRepository
import com.aharou.feature.agent.domain.execution.WorktreeManager
import com.aharou.feature.agent.domain.model.AgentContext
import com.aharou.feature.agent.domain.model.AgentMode
import com.aharou.feature.agent.domain.subagent.SubAgentEventBus
import com.aharou.feature.workspace.domain.FileAccessProvider
import java.io.IOException
import javax.inject.Inject
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

class TaskExecutionWorkspaces @Inject constructor(
    private val executions: SessionExecutionRepository,
    private val worktrees: WorktreeManager,
    private val events: SubAgentEventBus,
    private val files: FileAccessProvider
) {
    private suspend fun parent(context: AgentContext): ExecutionBinding = context.executionBinding
        ?: executions.resolve(requireNotNull(context.sessionId), context.projectRoot)

    private fun isolation(args: Map<String, JsonElement>, context: AgentContext): String {
        val value = (args["isolation"] as? JsonPrimitive)?.contentOrNull ?: ExecutionBinding.SHARED
        ExecutionBinding.validateIsolation(value)
        if (value == ExecutionBinding.WORKTREE && context.mode == AgentMode.PLAN) throw IOException("Worktree preparation requires a writable mode")
        if (!events.enabled) throw IOException("Subagents are disabled")
        return value
    }

    suspend fun child(sessionId: String, args: Map<String, JsonElement>, context: AgentContext): WorktreeManager.Prepared {
        val selected = isolation(args, context)
        val parent = parent(context)
        val writePaths = (args["writePaths"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim() }
            ?.filter { it.isNotEmpty() }?.toSet()
        val prepared = if (selected == ExecutionBinding.WORKTREE) worktrees.prepare(sessionId, parent, writePaths)
            else WorktreeManager.Prepared(parent, context.executionParentDirty).also { executions.attach(sessionId, parent, writePaths = writePaths) }
        if (!events.enabled) throw IOException("Subagents were disabled while preparing the workspace")
        executions.validate(prepared.binding)
        return prepared
    }

    suspend fun pipeline(args: Map<String, JsonElement>, context: AgentContext, ownerId: String): AgentContext {
        if (isolation(args, context) == ExecutionBinding.SHARED) return context
        val prepared = worktrees.preparePipeline(ownerId, requireNotNull(context.sessionId), parent(context))
        if (!events.enabled) throw IOException("Subagents were disabled while preparing the workspace")
        return context.copy(executionBinding = prepared.binding, executionParentDirty = prepared.parentDirty)
    }

    suspend fun revalidate(sessionId: String, executionId: String): ExecutionBinding = worktrees.revalidate(sessionId, executionId)

    suspend fun pipelineBusy(ownerId: String, executionId: String): Boolean =
        events.pipelineActive(ownerId) || events.executionInUse(executionId) ||
            executions.references(executionId).any { events.currentRun(it) != null }

    suspend fun revalidatePipeline(parentId: String, ownerId: String, executionId: String): ExecutionBinding {
        val row = executions.ownedPipeline(parentId, ownerId)
        if (row.executionId != executionId) throw IOException("Execution binding changed")
        suspend fun requireIdle() {
            if (pipelineBusy(ownerId, executionId))
                throw IOException("Execution is still preparing or running")
        }
        requireIdle()
        return events.withExecutionValidation(ownerId, executionId, executions.references(executionId)) {
            worktrees.revalidatePipeline(parentId, ownerId, executionId, ::requireIdle)
        }
    }

    fun resources(paths: Set<String>, binding: ExecutionBinding): Set<String> {
        val access = files.forExecution(binding).forStrictRead()
        return paths.mapTo(linkedSetOf()) { access.resourceKey(if (it == "*") "." else it) }
    }
}
