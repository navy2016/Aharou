package com.aharou.feature.backup.domain

import com.aharou.feature.agent.domain.execution.ExecutionBinding
import kotlinx.serialization.Serializable

@Serializable
data class SessionExecutionDto(
    val sessionId: String,
    val execution: ExecutionBinding,
    val createdAt: Long,
    val writePaths: String?,
    val ownerKind: String,
    val ownerSessionId: String?
)
