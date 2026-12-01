package com.aharou.feature.agent.domain.tool.subagent

import com.aharou.feature.agent.domain.subagent.WriteLease
import com.aharou.feature.agent.domain.subagent.SUBAGENTS_DISABLED_CODE
import com.aharou.feature.agent.domain.subagent.SUBAGENTS_DISABLED_MESSAGE
import com.aharou.feature.agent.domain.tool.ToolResult
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

internal data class PipelineTask(
    val id: String,
    val prompt: String,
    val description: String,
    val dependsOn: Set<String>,
    val writePaths: Set<String>?,
    val agent: String?,
    val department: String?,
    val agentQuery: String?,
    val model: String?,
    val provider: String?
)

internal object TaskPipelinePlan {
    sealed interface Plan {
        data class Ready(val tasks: List<PipelineTask>, val layers: List<List<PipelineTask>>) : Plan
        data class Rejected(val error: ToolResult.Error) : Plan
    }

    // 非法条目不能静默跳过，否则执行的依赖图会与调用者提交的任务不同。
    fun prepare(raw: JsonArray, maxRunning: Int, root: String = ""): Plan {
        val tasks = try {
            raw.map { value ->
                val obj = value as? JsonObject ?: throw IllegalArgumentException("pipeline 每项必须是对象")
                fun text(key: String): String? {
                    val value = obj[key] ?: return null
                    val text = (value as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
                        ?: throw IllegalArgumentException("任务字段 $key 必须是字符串")
                    return text.trim().takeIf { it.isNotEmpty() }
                }
                val id = text("id") ?: throw IllegalArgumentException("pipeline 每项必须提供 id")
                val prompt = text("prompt") ?: throw IllegalArgumentException("任务「$id」必须提供 prompt")
                PipelineTask(id, prompt, text("description")?.replace(Regex("\\s+"), " ")?.take(30) ?: id,
                    strings(obj["dependsOn"]).orEmpty(), strings(obj["writePaths"]), text("agent"), text("department"),
                    text("agentQuery"), text("model"), text("provider"))
            }
        } catch (error: IllegalArgumentException) {
            return Plan.Rejected(ToolResult.Error(error.message.orEmpty(), "INVALID_ARGS"))
        }
        if (tasks.isEmpty()) return Plan.Rejected(ToolResult.Error("pipeline 里没有有效任务", "INVALID_ARGS"))
        val ids = tasks.map { it.id }.toSet()
        if (ids.size != tasks.size) return Plan.Rejected(ToolResult.Error("pipeline 里存在重复的 id", "INVALID_ARGS"))
        tasks.forEach { task ->
            val missing = task.dependsOn - ids
            if (missing.isNotEmpty()) return Plan.Rejected(ToolResult.Error(
                "任务「${task.id}」依赖了不存在的 id：${missing.joinToString("、")}", "INVALID_ARGS"))
        }
        val layers = try { layers(tasks) } catch (error: IllegalStateException) {
            return Plan.Rejected(ToolResult.Error("pipeline 的依赖关系无法排序：${error.message}", "INVALID_ARGS"))
        }
        validateLayers(layers, maxRunning, root)?.let { return Plan.Rejected(it) }
        return Plan.Ready(tasks, layers)
    }

    fun validateLayers(layers: List<List<PipelineTask>>, maxRunning: Int, root: String): ToolResult.Error? {
        if (maxRunning == 0) return ToolResult.Error(SUBAGENTS_DISABLED_MESSAGE, SUBAGENTS_DISABLED_CODE)
        layers.forEachIndexed { index, layer ->
            overlapping(layer)?.let { (a, b) ->
                return ToolResult.Error(WriteLease.layerConflictMessage(a.id, a.writePaths, b.id, b.writePaths, root), "WRITE_CONFLICT")
            }
            if (layer.size > maxRunning) return ToolResult.Error(
                "第 ${index + 1} 层有 ${layer.size} 个任务，超过并发上限 $maxRunning：用 dependsOn 拆成多层或减少同层任务数", "TOO_MANY_IN_LAYER")
        }
        return null
    }

    private fun strings(value: JsonElement?): Set<String>? {
        if (value == null) return null
        val array = value as? JsonArray ?: throw IllegalArgumentException("dependsOn/writePaths 必须是字符串数组")
        return array.map { item ->
            (item as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
                ?: throw IllegalArgumentException("dependsOn/writePaths 必须是字符串数组")
        }.filter { it.isNotEmpty() }.toSet()
    }

    fun layers(tasks: List<PipelineTask>): List<List<PipelineTask>> {
        val byId = tasks.associateBy { it.id }
        val depth = mutableMapOf<String, Int>()
        val visiting = mutableSetOf<String>()
        fun depthOf(id: String): Int {
            depth[id]?.let { return it }
            if (!visiting.add(id)) throw IllegalStateException("任务「$id」形成依赖环")
            val task = byId.getValue(id)
            val value = if (task.dependsOn.isEmpty()) 0 else task.dependsOn.maxOf { depthOf(it) } + 1
            visiting.remove(id)
            depth[id] = value
            return value
        }
        return tasks.groupBy { depthOf(it.id) }.toSortedMap().values.toList()
    }

    fun overlapping(layer: List<PipelineTask>): Pair<PipelineTask, PipelineTask>? {
        for (i in layer.indices) {
            val a = layer[i].writePaths ?: continue
            for (j in i + 1 until layer.size) {
                val b = layer[j].writePaths ?: continue
                if (WriteLease.overlaps(a, b)) return layer[i] to layer[j]
            }
        }
        return null
    }
}
