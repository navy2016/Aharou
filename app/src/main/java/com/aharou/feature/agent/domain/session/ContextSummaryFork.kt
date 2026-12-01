package com.aharou.feature.agent.domain.session

import com.aharou.feature.agent.data.local.entity.AgentMessageEntity
import com.aharou.feature.agent.data.local.entity.ContextSummaryEntity
import com.aharou.feature.agent.data.local.entity.ContextSummarySourceEntity
import java.util.UUID

internal data class ContextSummaryFork(
    val messages: List<AgentMessageEntity>,
    val records: List<ContextSummaryEntity>,
    val sources: List<ContextSummarySourceEntity>,
    val originalIds: Map<String, String>,
)

internal fun planSummaryFork(
    all: List<AgentMessageEntity>, prefix: List<AgentMessageEntity>, records: List<ContextSummaryEntity>,
    sources: List<ContextSummarySourceEntity>, targetSession: String,
): ContextSummaryFork {
    val headIds = prefix.mapTo(hashSetOf()) { it.id }
    val byId = all.associateBy { it.id }
    val inputs = sources.groupBy { it.summaryId }
    val metadata = records.associateBy { it.summaryId }
    val valid = mutableSetOf<String>()
    val visiting = mutableSetOf<String>()
    fun validSummary(id: String): Boolean {
        if (id in valid) return true
        if (id !in headIds || !visiting.add(id)) return false
        val record = metadata[id]
        val source = inputs[id]
        val ok = record != null && byId[id]?.sessionId == record.sessionId && record.markerId in headIds && !source.isNullOrEmpty() && source.all {
            val row = byId[it.sourceId]
            row != null && row.sessionId == record.sessionId && row.id in headIds && row.isCompacted &&
                row.compactedBySummaryId == id && summarySourceFingerprint(row) == it.fingerprint &&
                (!row.isContextSummary || validSummary(row.id))
        }
        visiting.remove(id)
        if (ok) valid += id
        return ok
    }
    prefix.filter { it.isContextSummary }.forEach { validSummary(it.id) }
    val validMarkers = records.filter { it.summaryId in valid }.mapTo(hashSetOf()) { it.markerId }
    val kept = prefix.filter { (!it.isContextSummary || it.id in valid) && (!it.isCompactionMarker || it.id in validMarkers) }
    val idMap = kept.associate { it.id to UUID.randomUUID().toString() }
    val groupMap = kept.mapNotNull { it.variantGroupId }.distinct().associateWith { idMap[it] ?: UUID.randomUUID().toString() }
    val copied = kept.map { row ->
        val owner = row.compactedBySummaryId?.takeIf { it in valid }
        row.copy(id = idMap.getValue(row.id), sessionId = targetSession,
            isCompacted = row.isCompacted && owner != null, compactedBySummaryId = owner?.let(idMap::getValue),
            variantGroupId = row.variantGroupId?.let(groupMap::getValue))
    }
    val copiedById = copied.associateBy { it.id }
    val copiedRecords = records.filter { it.summaryId in valid }.map {
        ContextSummaryEntity(idMap.getValue(it.summaryId), targetSession, idMap.getValue(it.markerId))
    }
    val copiedSources = sources.filter { it.summaryId in valid }.map {
        val sourceId = idMap.getValue(it.sourceId)
        it.copy(summaryId = idMap.getValue(it.summaryId), sourceId = sourceId,
            fingerprint = summarySourceFingerprint(copiedById.getValue(sourceId)))
    }
    return ContextSummaryFork(copied, copiedRecords, copiedSources, idMap.entries.associate { it.value to it.key })
}
