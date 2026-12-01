package com.aharou.feature.agent.domain.workflow

import com.aharou.feature.agent.domain.model.AgentMessage

sealed interface CompactionOutcome {
    data object Unchanged : CompactionOutcome
    data object Trimmed : CompactionOutcome
    data object Stale : CompactionOutcome
    data class Summary(val summaryId: String, val persisted: Boolean) : CompactionOutcome
    data class Failed(val reason: String) : CompactionOutcome
}

data class CompactionResult(
    val messages: List<AgentMessage>,
    val outcome: CompactionOutcome,
    val usage: AgentEvent.ContextUsage? = null,
    /** 摘要提交后用于后续轮次的原始尾部；messages 可以另含临时精简投影。 */
    val history: List<AgentMessage> = messages,
) {
    val changed: Boolean get() = outcome == CompactionOutcome.Trimmed || outcome is CompactionOutcome.Summary
}
