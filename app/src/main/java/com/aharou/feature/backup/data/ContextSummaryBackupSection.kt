package com.aharou.feature.backup.data

import com.aharou.feature.agent.data.local.database.AgentDatabase
import com.aharou.feature.agent.data.local.entity.ContextSummaryEntity
import com.aharou.feature.agent.data.local.entity.ContextSummarySourceEntity
import com.aharou.feature.agent.domain.session.ContextSummaryGraph
import com.aharou.feature.agent.domain.session.ContextSummaryStore
import kotlinx.serialization.json.Json
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import java.io.File

internal const val FILE_CONTEXT_SUMMARIES = "contextSummaries.jsonl"
internal const val FILE_CONTEXT_SOURCES = "contextSummarySources.jsonl"

internal class ContextSummaryBackupSection(private val database: AgentDatabase) {
    suspend fun exportRecords(sessions: Set<String>, write: suspend (ContextSummaryEntity) -> Unit) {
        for (id in sessions) {
            var after = ""
            while (true) {
                val rows = database.contextSummaryDao().recordsPage(id, after, 500)
                if (rows.isEmpty()) break
                rows.forEach { write(it) }
                after = rows.last().summaryId
            }
        }
    }

    suspend fun exportSources(sessions: Set<String>, write: suspend (ContextSummarySourceEntity) -> Unit) {
        for (id in sessions) {
            var summary = ""
            var position = -1
            while (true) {
                val rows = database.contextSummaryDao().sourcesPage(id, summary, position, 500)
                if (rows.isEmpty()) break
                rows.forEach { write(it) }
                summary = rows.last().summaryId
                position = rows.last().position
            }
        }
    }

    suspend fun restore(file: File, json: Json) {
        val records = mutableListOf<ContextSummaryEntity>()
        val sources = mutableListOf<ContextSummarySourceEntity>()
        val restoredSessions = hashSetOf<String>()
        val restoredMessages = hashSetOf<String>()
        TarArchiveInputStream(file.inputStream().buffered()).use { tar ->
            var entry = tar.nextEntry
            while (entry != null) {
                when (entry.name) {
                    FILE_CONTEXT_SUMMARIES -> readBackupJsonl(tar, json, ContextSummaryEntity.serializer()) { records.addAll(it) }
                    FILE_CONTEXT_SOURCES -> readBackupJsonl(tar, json, ContextSummarySourceEntity.serializer()) { sources.addAll(it) }
                    "chatSessions.jsonl" -> readBackupJsonl(tar, json, com.aharou.feature.backup.domain.ChatSessionDto.serializer()) { rows -> restoredSessions += rows.map { it.id } }
                    "messages.jsonl" -> readBackupJsonl(tar, json, com.aharou.feature.backup.domain.AgentMessageDto.serializer()) { rows -> restoredMessages += rows.map { it.id } }
                    "snapshot.json" -> {
                        val legacy = json.decodeFromString(com.aharou.feature.backup.domain.BackupSnapshot.serializer(), tar.readBytes().toString(Charsets.UTF_8))
                        restoredSessions += legacy.chatSessions.map { it.id }
                        restoredMessages += legacy.agentMessages.map { it.id }
                    }
                }
                entry = tar.nextEntry
            }
        }
        validateSummaryBackup(records, sources)
        val dao = database.contextSummaryDao()
        // 导入消息已完成；依赖只允许指向这次备份明确携带的会话，不能借用目标库补齐缺段。
        require(records.all { it.sessionId in restoredSessions && it.summaryId in restoredMessages && it.markerId in restoredMessages }) { "Summary messages absent from backup" }
        require(sources.all { it.sourceId in restoredMessages }) { "Summary source absent from backup" }
        val groups = records.groupBy { it.sessionId }
        for (sessionId in restoredSessions) {
            val ownRecords = groups[sessionId].orEmpty()
            for (record in ownRecords) require(dao.getRecord(record.summaryId)?.sessionId?.let { it == sessionId } != false) {
                "Summary identity belongs to another session"
            }
            val replaced = ownRecords.map { it.summaryId }
            replaced.chunked(900).forEach { dao.deleteSources(it); dao.deleteRecords(it) }
            val rows = database.agentMessageDao().getMessagesBySessionOnce(sessionId)
            val ids = ownRecords.mapTo(hashSetOf()) { it.summaryId }
            val ownSources = sources.filter { it.summaryId in ids }
            require(ContextSummaryGraph(rows, ownRecords, ownSources).stale().isEmpty()) { "Summary sources differ from restored messages" }
            ownRecords.forEach { dao.insertRecord(it) }
            dao.insertSources(ownSources)
            ContextSummaryStore(database).repair(sessionId)
        }
    }
}

internal class SummaryBackupValidator {
    private data class MessageVersion(val session: String, val fingerprint: String, val summary: Boolean,
        val marker: Boolean, val compacted: Boolean, val owner: String?)
    private val messages = hashMapOf<String, MessageVersion>()
    private val sessions = hashSetOf<String>()
    private var duplicate = false

    fun sessions(rows: List<com.aharou.feature.backup.domain.ChatSessionDto>) { sessions += rows.map { it.id } }

    fun messages(rows: List<com.aharou.feature.backup.domain.AgentMessageDto>) {
        rows.forEach { dto ->
            val row = com.aharou.feature.agent.data.local.entity.AgentMessageEntity(dto.id, dto.sessionId, dto.role, dto.content, dto.timestamp,
                toolCallsJson = dto.toolCallsJson, toolCallId = dto.toolCallId, toolName = dto.toolName,
                attachmentsJson = dto.attachmentsJson, reasoning = dto.reasoning, signature = dto.signature,
                thinkingBlocksJson = dto.thinkingBlocksJson, isContextExcluded = dto.isContextExcluded,
                variantGroupId = dto.variantGroupId, variantIndex = dto.variantIndex,
                isContextSummary = dto.isContextSummary, isCompactionMarker = dto.isCompactionMarker)
            val version = MessageVersion(dto.sessionId, com.aharou.feature.agent.domain.session.summarySourceFingerprint(row),
                dto.isContextSummary, dto.isCompactionMarker, dto.isCompacted, dto.compactedBySummaryId)
            if (messages.put(dto.id, version) != null) duplicate = true
        }
    }

    fun validate(records: List<ContextSummaryEntity>, sources: List<ContextSummarySourceEntity>) {
        if (records.isEmpty() && sources.isEmpty()) return
        require(!duplicate) { "Duplicate summary material messages" }
        val byId = records.associateBy { it.summaryId }
        records.forEach { record ->
            require(record.sessionId in sessions && messages[record.summaryId]?.let { it.session == record.sessionId && it.summary } == true &&
                messages[record.markerId]?.let { it.session == record.sessionId && it.marker } == true) { "Summary messages absent from backup" }
        }
        sources.forEach { source ->
            val record = byId[source.summaryId]
            val row = messages[source.sourceId]
            require(record != null && row != null && row.session == record.sessionId && row.fingerprint == source.fingerprint &&
                row.compacted && row.owner == source.summaryId) { "Summary source differs from backup messages" }
        }
    }
}

internal fun validateSummaryBackup(records: List<ContextSummaryEntity>, sources: List<ContextSummarySourceEntity>) {
    val summaries = records.associateBy { it.summaryId }
    require(summaries.size == records.size) { "Duplicate summary record" }
    require(records.all { it.summaryId.isNotBlank() && it.markerId.isNotBlank() && it.sessionId.isNotBlank() && it.markerId != it.summaryId }) { "Invalid summary identity" }
    require(records.map { it.markerId }.distinct().size == records.size) { "Duplicate summary marker" }
    require(sources.map { it.summaryId to it.sourceId }.distinct().size == sources.size) { "Duplicate summary source" }
    require(sources.all { it.summaryId in summaries && it.sourceId.isNotBlank() && it.sourceId != it.summaryId && it.fingerprint.matches(Regex("[a-f0-9]{64}")) }) { "Invalid summary source" }
    val grouped = sources.groupBy { it.summaryId }
    for (record in records) {
        val own = grouped[record.summaryId].orEmpty()
        require(own.isNotEmpty() && own.map { it.position }.sorted() == own.indices.toList()) { "Incomplete summary source order" }
    }
    val dependencies = records.associate { record ->
        val inputs = grouped[record.summaryId].orEmpty().map { it.sourceId }.filter { it in summaries }.toSet()
        require(inputs.all { summaries.getValue(it).sessionId == record.sessionId }) { "Cross-session summary source" }
        record.summaryId to inputs
    }
    val remaining = dependencies.mapValues { it.value.size }.toMutableMap()
    val dependents = mutableMapOf<String, MutableList<String>>()
    dependencies.forEach { (id, inputs) -> inputs.forEach { dependents.getOrPut(it) { mutableListOf() }.add(id) } }
    val ready = ArrayDeque(remaining.filterValues { it == 0 }.keys)
    var count = 0
    while (ready.isNotEmpty()) {
        val id = ready.removeFirst()
        count++
        dependents[id].orEmpty().forEach { child ->
            val next = remaining.getValue(child) - 1
            remaining[child] = next
            if (next == 0) ready.add(child)
        }
    }
    require(count == records.size) { "Summary dependency cycle" }
}
