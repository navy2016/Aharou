package com.aharou.feature.agent.domain.session

import androidx.room.withTransaction
import com.aharou.feature.agent.data.local.database.AgentDatabase
import com.aharou.feature.agent.data.local.entity.AgentMessageEntity
import com.aharou.feature.agent.data.local.entity.ContextSummaryEntity
import com.aharou.feature.agent.data.local.entity.ContextSummarySourceEntity
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class ContextSummaryStore @Inject constructor(private val database: AgentDatabase) {
    private val messages get() = database.agentMessageDao()
    private val summaries get() = database.contextSummaryDao()

    internal suspend fun capture(sessionId: String, sourceIds: List<String>, anchorId: String): CompactionSourceSnapshot? = database.withTransaction {
        val rows = messages.getMessagesBySessionOnce(sessionId)
        val effective = rows.filter { it.participatesInContext() }
        val anchor = effective.indexOfFirst { it.id == anchorId }
        if (anchor < 0 || sourceIds.isEmpty()) return@withTransaction null
        val prefix = effective.take(anchor)
        if (!prefix.map { it.id }.containsAll(sourceIds)) return@withTransaction null
        val graph = ContextSummaryGraph(rows, summaries.records(sessionId), summaries.sources(sessionId))
        if (graph.stale().isNotEmpty()) return@withTransaction null
        CompactionSourceSnapshot(sessionId, rows, sourceIds, anchorId,
            effective.take(anchor + 1).map { it.id to summarySourceFingerprint(it) })
    }

    internal suspend fun commit(snapshot: CompactionSourceSnapshot, pair: List<AgentMessageEntity>): Boolean = database.withTransaction {
        val sessionId = snapshot.sessionId
        if (database.chatSessionDao().getById(sessionId) == null) return@withTransaction false
        val current = messages.getMessagesBySessionOnce(sessionId)
        val effective = current.filter { it.participatesInContext() }
        val anchorIndex = effective.indexOfFirst { it.id == snapshot.anchorId }
        if (anchorIndex < 0 || effective.take(anchorIndex + 1).map { it.id to summarySourceFingerprint(it) } != snapshot.prefix) return@withTransaction false
        val records = summaries.records(sessionId)
        val sources = summaries.sources(sessionId)
        if (ContextSummaryGraph(current, records, sources).stale().isNotEmpty()) return@withTransaction false
        val marker = pair.single { it.isCompactionMarker }
        val summary = pair.single { it.isContextSummary }
        check(marker.sessionId == sessionId && summary.sessionId == sessionId && pair.size == 2)
        check(current.none { it.id == marker.id || it.id == summary.id }) { "Summary identity already exists" }
        val captured = snapshot.rows.associateBy { it.id }
        val inputs = snapshot.sourceIds.mapIndexed { index, id ->
            ContextSummarySourceEntity(summary.id, id, index, summarySourceFingerprint(captured.getValue(id)))
        }
        // 网络已结束；来源复核、隐藏原文、摘要及依赖登记在同一短事务内提交。
        messages.commitCompaction(sessionId, snapshot.sourceIds, pair, summary.id)
        summaries.insertRecord(ContextSummaryEntity(summary.id, sessionId, marker.id))
        summaries.insertSources(inputs)
        true
    }

    internal suspend fun mutate(
        sessionId: String,
        changed: Set<String>,
        remove: Set<String> = emptySet(),
        replacement: List<AgentMessageEntity> = emptyList(),
    ): List<AgentMessageEntity> = database.withTransaction {
        val rows = messages.getMessagesBySessionOnce(sessionId)
        val records = summaries.records(sessionId)
        val sources = summaries.sources(sessionId)
        val graph = ContextSummaryGraph(rows, records, sources)
        val invalid = graph.affected(changed + remove, graph.stale())
        val byId = rows.associateBy { it.id }
        val removed = remove + invalid + graph.markerIds(invalid)
        val restored = graph.restored(invalid, removed)
        val updated = replacement.associateBy { it.id }
        val writes = restored.map { row ->
            updated[row.id]?.let { update ->
                update.copy(isCompacted = row.isCompacted, compactedBySummaryId = row.compactedBySummaryId)
            } ?: row
        }.filter { row -> byId[row.id] != row }
        if (writes.isNotEmpty()) messages.insertAll(writes)
        removed.toList().chunked(900).forEach { messages.deleteIds(sessionId, it) }
        invalid.toList().chunked(900).forEach { summaries.deleteSources(it); summaries.deleteRecords(it) }
        messages.resetLastInputTokens(sessionId)
        rows.filter { it.id in removed }
    }

    suspend fun repair(sessionId: String): Boolean = database.withTransaction {
        val rows = messages.getMessagesBySessionOnce(sessionId)
        val records = summaries.records(sessionId)
        val sources = summaries.sources(sessionId)
        val stale = ContextSummaryGraph(rows, records, sources).stale()
        val summaryIds = rows.filter { it.isContextSummary }.mapTo(hashSetOf()) { it.id }
        val orphaned = rows.any { it.compactedBySummaryId != null && it.compactedBySummaryId !in summaryIds }
        if (stale.isEmpty() && !orphaned) return@withTransaction false
        mutate(sessionId, stale)
        true
    }

}
