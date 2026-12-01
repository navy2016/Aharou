package com.aharou.feature.agent.domain.workflow

import com.aharou.feature.agent.domain.model.AgentMessage

internal data class CompactionPlan(
    val messages: List<AgentMessage>,
    val request: CompactionRequest,
    val estimatedTokens: Int,
    val currentTokens: Int,
    val head: List<AgentMessage>,
    val historyTail: List<AgentMessage>,
    val material: List<AgentMessage>,
    val headIds: List<String>,
    val anchorTs: Long?,
    val localResult: CompactionResult,
    val trimPlanner: ContextTrimPlanner,
    val hardPercent: Int,
    val softPercent: Int,
    val snapshot: com.aharou.feature.agent.domain.session.CompactionSourceSnapshot?,
)
