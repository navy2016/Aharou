package com.aharou.feature.agent.domain.workflow

import com.aharou.feature.agent.domain.model.AgentMessage
import com.aharou.feature.agent.domain.provider.AIProvider
import com.aharou.feature.agent.domain.tool.AgentTool

/** 主请求的预算与材料投影；摘要模型能否复用前缀不改变这份契约。 */
data class CompactionRequest(
    val provider: AIProvider,
    val inputBudget: Int,
    val systemPrompt: String,
    val tools: List<AgentTool>,
    val projection: ContextRequestProjection,
    val currentInputTokens: Int = 0,
    val configurationKey: String = "",
    val stopRequested: () -> Boolean = { false },
) {
    fun ensureRunning() {
        if (stopRequested()) throw kotlinx.coroutines.CancellationException("Compaction stopped")
    }

    fun estimate(messages: List<AgentMessage>): Int =
        ContextTokenEstimator.estimate(systemPrompt, projection.project(messages), tools)

    fun usage(messages: List<AgentMessage>): AgentEvent.ContextUsage {
        val parts = ContextTokenEstimator.breakdown(systemPrompt, projection.project(messages), tools)
        return AgentEvent.ContextUsage(parts.total, inputBudget, true, parts)
    }

    fun canReusePrefix(summaryProvider: AIProvider): Boolean =
        provider.providerId == summaryProvider.providerId && provider.model == summaryProvider.model &&
            provider.baseUrl == summaryProvider.baseUrl && provider.useFullUrl == summaryProvider.useFullUrl &&
            provider.useResponseApi == summaryProvider.useResponseApi && provider.customBody == summaryProvider.customBody
}
