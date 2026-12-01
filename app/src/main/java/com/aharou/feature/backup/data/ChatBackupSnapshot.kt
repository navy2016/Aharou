package com.aharou.feature.backup.data

import androidx.room.withTransaction
import com.aharou.feature.agent.data.local.dao.AgentMessageDao
import com.aharou.feature.agent.data.local.database.AgentDatabase
import com.aharou.feature.agent.data.local.entity.AgentMessageEntity
import com.aharou.feature.agent.data.local.entity.ChatSessionEntity
import com.aharou.feature.agent.data.local.entity.ContextSummaryEntity
import com.aharou.feature.agent.data.local.entity.ContextSummarySourceEntity
import com.aharou.feature.agent.data.local.entity.TodoItemEntity
import com.aharou.feature.agent.domain.session.MessageArchiveStore
import com.aharou.feature.agent.domain.session.summarySourceFingerprint
import com.aharou.feature.backup.domain.AgentMessageDto
import com.aharou.feature.backup.domain.ChatSessionDto
import com.aharou.feature.backup.domain.SessionExecutionDto
import com.aharou.feature.backup.domain.TodoItemDto
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.file.Files

internal class ChatBackupSourceUnavailable : IOException("Chat summary material is unavailable or inconsistent")

internal class ChatBackupSnapshot private constructor(private val directory: File, private val json: Json) : Closeable {
    companion object {
        private const val PAGE_SIZE = 500
        private const val SESSIONS = "chatSessions.jsonl"
        private const val MESSAGES = "messages.jsonl"
        private const val STORED_MESSAGES = "stored-messages.jsonl"
        private const val TODOS = "todoItems.jsonl"
        private val ENTRIES = listOf(SESSIONS, FILE_EXECUTIONS, MESSAGES, FILE_CONTEXT_SUMMARIES, FILE_CONTEXT_SOURCES, TODOS)
        // 备份页也会触发残留清理，必须保留同进程仍在导出的底稿。
        private val activeDirectories = mutableSetOf<File>()

        fun cleanupStale(cache: File) {
            val stale = synchronized(activeDirectories) {
                cache.listFiles { file -> file.isDirectory && file.name.startsWith("chat-backup-") &&
                    !Files.isSymbolicLink(file.toPath()) && file !in activeDirectories }.orEmpty().toList()
            }
            stale.forEach { it.deleteRecursively() }
        }

        suspend fun capture(database: AgentDatabase, messages: AgentMessageDao, cache: File, json: Json, sessionId: String? = null): ChatBackupSnapshot {
            val snapshot = synchronized(activeDirectories) {
                val directory = Files.createTempDirectory(cache.toPath(), "chat-backup-").toFile()
                activeDirectories += directory
                ChatBackupSnapshot(directory, json)
            }
            try {
                // 事务只读数据库并写私有分页底稿；归档、压缩和外部输出不能延长这段写锁等待。
                database.withTransaction { snapshot.captureRows(database, messages, sessionId) }
                return snapshot
            } catch (error: Throwable) {
                snapshot.close()
                throw error
            }
        }
    }

    private suspend fun captureRows(database: AgentDatabase, messages: AgentMessageDao, sessionId: String?) {
        val sessions = linkedSetOf<String>()
        write(SESSIONS, ChatSessionDto.serializer()) { emit ->
            if (sessionId != null) {
                val row = checkNotNull(database.chatSessionDao().getById(sessionId)) { "Session no longer exists" }
                sessions += row.id
                emit(row.toDto())
            } else {
                var time = Long.MIN_VALUE
                var id = ""
                while (true) {
                    val rows = database.chatSessionDao().getPageAfter(time, id, PAGE_SIZE)
                    if (rows.isEmpty()) break
                    rows.forEach { sessions += it.id; emit(it.toDto()) }
                    time = rows.last().updatedAt
                    id = rows.last().id
                }
            }
        }
        write(FILE_EXECUTIONS, SessionExecutionDto.serializer()) { emit ->
            ExecutionBackupSection(database).export(sessions, includeUnowned = sessionId == null) { emit(it) }
        }
        write(STORED_MESSAGES, AgentMessageDto.serializer()) { emit ->
            var time = Long.MIN_VALUE
            var id = ""
            while (true) {
                val rows = if (sessionId == null) messages.getPageAfter(time, id, PAGE_SIZE)
                    else messages.getPageBySessionAfter(sessionId, time, id, PAGE_SIZE)
                if (rows.isEmpty()) break
                rows.forEach { emit(it.toDto()) }
                time = rows.last().timestamp
                id = rows.last().id
            }
        }
        val summaries = ContextSummaryBackupSection(database)
        write(FILE_CONTEXT_SUMMARIES, ContextSummaryEntity.serializer()) { emit -> summaries.exportRecords(sessions) { emit(it) } }
        write(FILE_CONTEXT_SOURCES, ContextSummarySourceEntity.serializer()) { emit -> summaries.exportSources(sessions) { emit(it) } }
        write(TODOS, TodoItemDto.serializer()) { emit ->
            var time = Long.MIN_VALUE
            var id = ""
            while (true) {
                val rows = if (sessionId == null) database.todoItemDao().getPageAfter(time, id, PAGE_SIZE)
                    else database.todoItemDao().getBySessionPageAfter(sessionId, time, id, PAGE_SIZE)
                if (rows.isEmpty()) break
                rows.forEach { emit(it.toDto()) }
                time = rows.last().createdAt
                id = rows.last().id
            }
        }
    }

    suspend fun restoreArchives(archives: MessageArchiveStore) {
        val records = mutableListOf<ContextSummaryEntity>()
        val sources = mutableListOf<ContextSummarySourceEntity>()
        read(FILE_CONTEXT_SUMMARIES, ContextSummaryEntity.serializer()) { records.addAll(it) }
        read(FILE_CONTEXT_SOURCES, ContextSummarySourceEntity.serializer()) { sources.addAll(it) }
        val required = sources.mapTo(hashSetOf()) { it.sourceId }
        records.forEach { required += it.summaryId; required += it.markerId }
        val validator = SummaryBackupValidator()
        read(SESSIONS, ChatSessionDto.serializer(), validator::sessions)
        write(MESSAGES, AgentMessageDto.serializer()) { emit ->
            read(STORED_MESSAGES, AgentMessageDto.serializer()) { rows ->
                for (dto in rows) {
                    val row = dto.toArchiveRow()
                    val restored = archives.restore(row)
                    // 内容寻址归档可在事务外读回；来源丢失时不能输出一个恢复预检必然拒绝的成功包。
                    if (row.id in required && summarySourceFingerprint(row) != summarySourceFingerprint(restored))
                        throw ChatBackupSourceUnavailable()
                    val complete = restored.toDto()
                    validator.messages(listOf(complete))
                    emit(complete)
                }
            }
        }
        try {
            validateSummaryBackup(records, sources)
            validator.validate(records, sources)
        } catch (_: IllegalArgumentException) {
            throw ChatBackupSourceUnavailable()
        }
    }

    suspend fun writeTo(tar: TarArchiveOutputStream) {
        for (name in ENTRIES) {
            currentCoroutineContext().ensureActive()
            val file = File(directory, name)
            tar.putArchiveEntry(TarArchiveEntry(name).apply { size = file.length() })
            file.inputStream().buffered().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    tar.write(buffer, 0, count)
                }
            }
            tar.closeArchiveEntry()
        }
    }

    private suspend fun <T> write(name: String, serializer: KSerializer<T>, block: suspend (suspend (T) -> Unit) -> Unit) {
        File(directory, name).bufferedWriter().use { writer ->
            block { row ->
                currentCoroutineContext().ensureActive()
                writer.write(json.encodeToString(serializer, row))
                writer.newLine()
            }
        }
    }

    private suspend fun <T> read(name: String, serializer: KSerializer<T>, consume: suspend (List<T>) -> Unit) {
        File(directory, name).inputStream().buffered().use { readBackupJsonl(it, json, serializer, consume) }
    }

    override fun close() {
        try { directory.deleteRecursively() }
        finally { synchronized(activeDirectories) { activeDirectories.remove(directory) } }
    }

    private fun ChatSessionEntity.toDto() = ChatSessionDto(
        id = id, title = title, createdAt = createdAt, updatedAt = updatedAt, workspacePath = workspacePath,
        mode = mode, modeBeforePlan = modeBeforePlan, reasoningEffort = reasoningEffort, providerId = providerId,
        model = model, isPinned = isPinned, parentId = parentId, subagentType = subagentType,
        executionBindingRequired = executionBindingRequired
    )

    private fun AgentMessageEntity.toDto() = AgentMessageDto(
        id, sessionId, role, content, timestamp, toolCallsJson, toolCallId, toolName, toolArgs,
        isError, reasoning, signature, attachmentsJson, isCompacted, isContextSummary, isCompactionMarker,
        thinkingBlocksJson, isContextExcluded, compactedBySummaryId, error, variantGroupId, variantIndex
    )

    private fun AgentMessageDto.toArchiveRow() = AgentMessageEntity(
        id, sessionId, role, content, timestamp, toolCallsJson, toolCallId, toolName, toolArgs,
        isError, reasoning, signature, attachmentsJson, isCompacted, isContextSummary, isCompactionMarker,
        thinkingBlocksJson = thinkingBlocksJson, isContextExcluded = isContextExcluded,
        compactedBySummaryId = compactedBySummaryId, error = error, variantGroupId = variantGroupId, variantIndex = variantIndex
    )

    private fun TodoItemEntity.toDto() = TodoItemDto(id, sessionId, subject, description, status, priority, order, createdAt, updatedAt)
}
