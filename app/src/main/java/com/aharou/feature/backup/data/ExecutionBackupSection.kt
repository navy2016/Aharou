package com.aharou.feature.backup.data

import com.aharou.feature.agent.data.local.database.AgentDatabase
import com.aharou.feature.agent.data.local.entity.ChatSessionEntity
import com.aharou.feature.agent.data.local.entity.SessionExecutionEntity
import com.aharou.feature.agent.domain.execution.ExecutionBinding
import com.aharou.feature.backup.domain.ChatSessionDto
import com.aharou.feature.backup.domain.SessionExecutionDto
import java.io.File
import kotlinx.serialization.json.Json
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream

internal const val FILE_EXECUTIONS = "sessionExecutions.jsonl"

internal class ExecutionBackupSection(private val database: AgentDatabase) {
    private val sessions get() = database.chatSessionDao()
    private val executions get() = database.sessionExecutionDao()

    suspend fun export(sessionIds: Set<String>, includeUnowned: Boolean = false, write: suspend (SessionExecutionDto) -> Unit) {
        var after = ""
        while (true) {
            val rows = executions.page(after, 500)
            if (rows.isEmpty()) break
            rows.filter { row ->
                if (row.ownerKind == SessionExecutionEntity.PIPELINE) row.ownerSessionId in sessionIds || (includeUnowned && row.ownerSessionId == null)
                else row.sessionId in sessionIds
            }.forEach { row ->
                write(SessionExecutionDto(row.sessionId, row.binding(), row.createdAt, row.writePaths, row.ownerKind, row.ownerSessionId))
            }
            after = rows.last().sessionId
        }
    }

    suspend fun session(dto: ChatSessionDto, resolveWorkspace: suspend (String) -> String): ChatSessionEntity {
        val existing = sessions.getById(dto.id)
        val binding = executions.get(dto.id)
        // An old archive cannot revoke an execution requirement or move its existing binding to another project.
        if (binding != null) require(dto.workspacePath == binding.projectRoot) { "Restored session conflicts with its execution project" }
        return ChatSessionEntity(
            id = dto.id, title = dto.title, createdAt = dto.createdAt, updatedAt = dto.updatedAt, workspacePath = binding?.projectRoot ?: resolveWorkspace(dto.workspacePath),
            mode = dto.mode, modeBeforePlan = dto.modeBeforePlan, reasoningEffort = dto.reasoningEffort,
            providerId = dto.providerId, model = dto.model, isPinned = dto.isPinned, parentId = dto.parentId,
            subagentType = dto.subagentType,
            executionBindingRequired = dto.executionBindingRequired == true || existing?.executionBindingRequired == true || binding != null
        )
    }

    // Runs inside the caller's restore transaction, after all session rows, regardless of tar entry order.
    suspend fun restore(file: File, json: Json) {
        TarArchiveInputStream(file.inputStream().buffered()).use { tar ->
            var entry = tar.nextEntry
            while (entry != null) {
                if (entry.name == FILE_EXECUTIONS) readBackupJsonl(tar, json, SessionExecutionDto.serializer()) { rows ->
                    rows.forEach { restore(it) }
                }
                entry = tar.nextEntry
            }
        }
    }

    private suspend fun restore(dto: SessionExecutionDto) {
        validateExecutionBackup(dto)
        val execution = dto.execution
        val owner = dto.ownerSessionId?.let { sessions.getById(it) }
        if (dto.ownerSessionId != null) {
            require(owner != null) { "Execution owner is unavailable" }
        }
        val session = if (dto.ownerKind == SessionExecutionEntity.SESSION) sessions.getById(dto.sessionId) else null
        if (dto.ownerKind == SessionExecutionEntity.SESSION) {
            require(session != null) { "Execution session is unavailable" }
        }
        val state = execution.preparationState.let { if (it == SessionExecutionEntity.PREPARING) SessionExecutionEntity.INTERRUPTED else it }
        // Only the chat's logical project is remapped; the actual directory/SSH/Git identity is preserved for validation.
        val restored = execution.copy(projectRoot = (session ?: owner)?.workspacePath ?: execution.projectRoot)
        val row = SessionExecutionEntity.from(dto.sessionId, restored, state).copy(
            createdAt = dto.createdAt, writePaths = dto.writePaths, ownerKind = dto.ownerKind, ownerSessionId = dto.ownerSessionId)
        val existing = executions.get(dto.sessionId)
        executions.references(row.executionId).filter { it != row.sessionId }.forEach { id ->
            val reference = requireNotNull(executions.get(id))
            require(reference.binding().copy(ready = true, preparationState = SessionExecutionEntity.READY) ==
                row.binding().copy(ready = true, preparationState = SessionExecutionEntity.READY)) {
                "Restored execution identity conflicts with another session"
            }
        }
        if (existing == null) check(executions.insert(row) >= 0)
        else require(existing == row) { "Restored execution conflicts with an existing binding" }
        if (session != null && !session.executionBindingRequired) sessions.upsert(session.copy(executionBindingRequired = true))
    }
}

internal fun validateExecutionBackup(dto: SessionExecutionDto) {
    require(dto.sessionId.isNotBlank() && dto.execution.id.isNotBlank()) { "Missing execution identity" }
    ExecutionBinding.validateIsolation(dto.execution.isolation)
    require(dto.execution.mode in setOf("LOCAL_PROOT", "REMOTE_SSH")) { "Invalid execution mode" }
    require(dto.execution.projectRoot.isNotBlank() && dto.execution.executionRoot.isNotBlank() && dto.execution.profileId.isNotBlank())
    require(dto.execution.preparationState in setOf(SessionExecutionEntity.PREPARING, SessionExecutionEntity.READY,
        SessionExecutionEntity.FAILED, SessionExecutionEntity.INTERRUPTED)) { "Invalid execution state" }
    require(dto.execution.ready == (dto.execution.preparationState == SessionExecutionEntity.READY)) { "Inconsistent execution state" }
    when (dto.ownerKind) {
        SessionExecutionEntity.SESSION -> require(dto.ownerSessionId == null || dto.ownerSessionId == dto.sessionId)
        SessionExecutionEntity.PIPELINE -> require(dto.sessionId.startsWith("pipeline:") && dto.ownerSessionId != dto.sessionId)
        else -> error("Invalid execution owner kind")
    }
    dto.writePaths?.let { Json.decodeFromString<Set<String>?>(it) }
}
