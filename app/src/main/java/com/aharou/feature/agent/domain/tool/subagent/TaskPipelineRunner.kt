package com.aharou.feature.agent.domain.tool.subagent

import com.aharou.feature.agent.domain.execution.putExecution
import com.aharou.feature.agent.domain.model.AgentContext
import com.aharou.feature.agent.domain.subagent.PipelineLayerReservation
import com.aharou.feature.agent.domain.subagent.PipelineRun
import com.aharou.feature.agent.domain.subagent.SUBAGENTS_DISABLED_CODE
import com.aharou.feature.agent.domain.subagent.SubAgentEvent
import com.aharou.feature.agent.domain.subagent.SubAgentEventBus
import com.aharou.feature.agent.domain.subagent.SubAgentEventType
import com.aharou.feature.agent.domain.subagent.SubAgentRunRejectedException
import com.aharou.feature.agent.domain.tool.ToolResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/** 一次 pipeline/team/workflow 调用持有一个 owner；层间与返工复用绑定，容量逐层申请。 */
internal class TaskPipelineRunner(
    private val events: SubAgentEventBus,
    private val workspaces: TaskExecutionWorkspaces,
    private val args: Map<String, JsonElement>,
    private val context: AgentContext,
    private val create: suspend (Map<String, JsonElement>, AgentContext, PipelineLayerReservation?) -> ToolResult,
    private val read: suspend (String, AgentContext) -> String
) {
    private var run: PipelineRun? = null
    var bound: AgentContext? = null
        private set
    val ownerId: String? get() = run?.ownerId?.takeIf { (args["isolation"] as? JsonPrimitive)?.contentOrNull == "worktree" }

    suspend fun execute(raw: JsonArray): ToolResult {
        val parent = context.sessionId ?: return ToolResult.Error("Missing session context", "NO_SESSION")
        // 固定图先检查，不能建树或执行早期层后才发现后续层不可派发。
        val plan = when (val checked = TaskPipelinePlan.prepare(raw, events.maxRunning, context.projectRoot)) {
            is TaskPipelinePlan.Plan.Rejected -> return checked.error
            is TaskPipelinePlan.Plan.Ready -> checked
        }
        return try {
            val owner = run ?: events.openPipeline(parent).also { run = it }
            executePlan(owner, plan)
        } catch (error: CancellationException) {
            throw error
        } catch (error: SubAgentRunRejectedException) {
            ToolResult.Error(error.message.orEmpty(), error.reasonCode)
        } catch (error: Exception) {
            ToolResult.Error("${error.message.orEmpty()} (owner=${ownerId.orEmpty()})", "ISOLATION_PREPARATION_FAILED")
        }
    }

    private suspend fun executePlan(owner: PipelineRun, plan: TaskPipelinePlan.Plan.Ready): ToolResult {
        val outputs = mutableMapOf<String, String>()
        val report = mutableListOf<String>()
        for (layer in plan.layers) {
            TaskPipelinePlan.validateLayers(listOf(layer), events.maxRunning, context.projectRoot)?.let { return it }
            val reservation = events.reservePipelineLayer(owner, layer.size)
            val spawned = mutableMapOf<String, String>()
            try {
                // 建树期间已占首层名额；子任务逐个接走，finally 只收回未转交的部分。
                val selected = bound ?: workspaces.pipeline(args, context, owner.ownerId).also { bound = it }
                for (task in layer) {
                    val upstream = task.dependsOn.mapNotNull { dep ->
                        outputs[dep]?.takeIf { it.isNotBlank() }?.let { "## 上游任务「$dep」的产出\n$it" }
                    }.joinToString("\n\n")
                    val fullPrompt = if (upstream.isEmpty()) task.prompt else "$upstream\n\n---\n\n${task.prompt}"
                    val createArgs = buildJsonObject {
                        put("action", "create")
                        put("prompt", fullPrompt)
                        put("description", task.description)
                        task.agent?.let { put("agent", it) }
                        task.department?.let { put("department", it) }
                        task.agentQuery?.let { put("agentQuery", it) }
                        task.model?.let { put("model", it) }
                        task.provider?.let { put("provider", it) }
                        task.writePaths?.let { paths -> put("writePaths", buildJsonArray { paths.forEach { add(JsonPrimitive(it)) } }) }
                    }
                    val created = create(createArgs, selected, reservation)
                    if (created is ToolResult.Error) {
                        if (created.code == SUBAGENTS_DISABLED_CODE || created.code == "SPAWN_CANCELLED") return created
                        outputs[task.id] = ""
                        report += "- ${task.id}：派发失败（${created.code}）${created.message}"
                        continue
                    }
                    val subId = ((created as? ToolResult.Success)?.data as? JsonObject)
                        ?.get("id")?.let { (it as? JsonPrimitive)?.contentOrNull }
                    if (subId.isNullOrBlank()) {
                        outputs[task.id] = ""
                        report += "- ${task.id}：派发后没拿到子会话 id"
                    } else spawned[task.id] = subId
                }
            } finally {
                events.releasePipelineLayer(reservation)
            }
            if (spawned.isEmpty()) continue
            val finished = awaitSubAgents(spawned.values.toSet())
            for ((taskId, subId) in spawned) {
                val event = finished[subId]
                outputs[taskId] = read(subId, context)
                val verdict = when {
                    event == null -> if (subId in events.activeSubSessionIds.value) "仍在运行（等待超时）"
                        else "完成（未捕获结束事件，结论见 read 输出）"
                    event.type == SubAgentEventType.FAILED -> "失败"
                    event.accepted == false -> "完成但未通过交付判定"
                    else -> "完成"
                }
                report += "- $taskId：$verdict（子会话 $subId）"
            }
        }
        val summary = report.joinToString("\n")
        return ToolResult.Success(buildJsonObject {
            put("state", "done")
            ownerId?.let { put("ownerId", it) }
            put("layers", plan.layers.size)
            put("report", summary)
            bound?.let { putExecution(it.executionBinding); put("parentDirty", it.executionParentDirty) }
            // 工作流按任务 ID 读取协调者判定，不解析面向用户的报告文本。
            put("outputs", buildJsonObject { outputs.forEach { (id, text) -> put(id, text.takeLast(6000)) } })
            put("message", "流水线已跑完（共 ${plan.tasks.size} 个任务、${plan.layers.size} 层）：\n$summary\n" +
                "各任务产出已按依赖自动传给下游；要看某个任务的完整输出用 task(action=\"read\", id=<子会话 id>)。")
        })
    }

    /** 事件无 replay；晚订阅的等待方先回捞终态，避免秒完成任务被等到超时。 */
    private suspend fun awaitSubAgents(ids: Set<String>): Map<String, SubAgentEvent> =
        withTimeoutOrNull(30L * 60L * 1000L) {
            val done = mutableMapOf<String, SubAgentEvent>()
            val remaining = ids.toMutableSet()
            while (remaining.isNotEmpty()) {
                remaining.toList().forEach { id ->
                    events.terminalEvent(id)?.let { event ->
                        if (events.isCurrentEvent(event)) {
                            remaining.remove(id)
                            done[id] = event
                        }
                    }
                }
                if (remaining.isEmpty() || remaining.none { it in events.activeSubSessionIds.value }) break
                events.lifecycleChanges.first {
                    remaining.any { id -> events.terminalEvent(id) != null } ||
                        remaining.none { id -> id in events.activeSubSessionIds.value }
                }
            }
            done
        } ?: emptyMap()

    fun close() { run?.let(events::closePipeline) }
}
