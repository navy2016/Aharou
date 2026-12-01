package com.aharou.feature.agent.domain.session

import com.aharou.feature.agent.data.local.entity.AgentMessageEntity
import com.aharou.feature.agent.data.local.entity.ContextSummaryEntity
import com.aharou.feature.agent.data.local.entity.ContextSummarySourceEntity
import java.security.MessageDigest

internal fun summarySourceFingerprint(row: AgentMessageEntity): String {
    val digest = MessageDigest.getInstance("SHA-256")
    // 归档引用与完整正文使用同一版本，备份恢复重建归档路径不会使有效摘要失效。
    fun field(name: String, value: String?): String? {
        if (value == null) return null
        val reference = Regex("""\n\[aharou-message-archive:v1:$name:([a-f0-9]{64})\]$""").find(value)
        return reference?.groupValues?.get(1) ?: MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }
    listOf(row.role, field("content", row.content), row.timestamp.toString(), field("toolCallsJson", row.toolCallsJson), row.toolCallId, row.toolName,
        field("attachmentsJson", row.attachmentsJson), field("reasoning", row.reasoning), field("signature", row.signature), field("thinkingBlocksJson", row.thinkingBlocksJson),
        row.isContextExcluded.toString(), row.variantGroupId, row.variantIndex.toString(),
        row.isContextSummary.toString(), row.isCompactionMarker.toString()).forEach { value ->
        val bytes = value?.toByteArray(Charsets.UTF_8)
        digest.update((bytes?.size ?: -1).toString().toByteArray(Charsets.UTF_8))
        digest.update(0.toByte())
        bytes?.let(digest::update)
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

internal class ContextSummaryGraph(
    private val rows: List<AgentMessageEntity>,
    private val records: List<ContextSummaryEntity>,
    private val sources: List<ContextSummarySourceEntity>,
) {
    private val byId = rows.associateBy { it.id }
    private val summaries = rows.filter { it.isContextSummary }.associateBy { it.id }
    private val recorded = records.associateBy { it.summaryId }
    private val inputs = sources.groupBy { it.summaryId }

    fun stale(): Set<String> = records.filter { record ->
        val summary = byId[record.summaryId]
        val marker = byId[record.markerId]
        summary == null || !summary.isContextSummary || summary.sessionId != record.sessionId ||
            marker == null || !marker.isCompactionMarker || marker.sessionId != record.sessionId ||
            inputs[record.summaryId].isNullOrEmpty() || inputs[record.summaryId].orEmpty().any { source ->
                val row = byId[source.sourceId]
                row == null || row.sessionId != record.sessionId || !row.isCompacted ||
                    row.compactedBySummaryId != record.summaryId || summarySourceFingerprint(row) != source.fingerprint
            }
    }.mapTo(linkedSetOf()) { it.summaryId }

    fun affected(changed: Set<String>, explicitlyInvalid: Set<String> = emptySet()): Set<String> {
        val invalid = explicitlyInvalid.toMutableSet()
        val reverse = sources.groupBy { it.sourceId }
        val pending = ArrayDeque<String>()
        pending.addAll(changed)
        pending.addAll(explicitlyInvalid)
        val visited = mutableSetOf<String>()
        // 无生成版本的旧摘要只能利用明确的归属边；真正修改旧压缩来源时才保守展开未知摘要。
        if (changed.any { id -> byId[id]?.let { it.isCompacted && it.compactedBySummaryId == null } == true }) {
            summaries.keys.filter { it !in recorded }.forEach { invalid += it; pending += it }
        }
        while (pending.isNotEmpty()) {
            val id = pending.removeFirst()
            if (!visited.add(id)) continue
            if (id in summaries && id in changed) invalid += id
            byId[id]?.compactedBySummaryId?.let { if (invalid.add(it)) pending += it }
            reverse[id].orEmpty().forEach { if (invalid.add(it.summaryId)) pending += it.summaryId }
        }
        return invalid
    }

    fun markerIds(summaryIds: Set<String>): Set<String> = buildSet {
        records.filter { it.summaryId in summaryIds }.forEach { add(it.markerId) }
        // 旧版标记在摘要前插入；只认紧邻且唯一的标记，不按任意时间范围认领。
        val ordered = rows.sortedWith(compareBy({ it.timestamp }, { it.id }))
        ordered.forEachIndexed { index, row ->
            if (row.id in summaryIds && row.id !in recorded) {
                ordered.getOrNull(index - 1)?.takeIf { it.isCompactionMarker }?.let { add(it.id) }
            }
        }
    }

    fun restored(invalid: Set<String>, removed: Set<String>): List<AgentMessageEntity> = rows.mapNotNull { row ->
        if (row.id in removed) null
        else if ((row.compactedBySummaryId != null && row.compactedBySummaryId !in summaries) || row.compactedBySummaryId in invalid ||
            (row.isCompacted && row.compactedBySummaryId == null && !row.isContextSummary && !row.isCompactionMarker &&
                invalid.any { it !in recorded })) row.copy(isCompacted = false, compactedBySummaryId = null)
        else row
    }
}

internal data class CompactionSourceSnapshot(
    val sessionId: String,
    val rows: List<AgentMessageEntity>,
    val sourceIds: List<String>,
    val anchorId: String,
    val prefix: List<Pair<String, String>>,
)

internal fun AgentMessageEntity.participatesInContext(): Boolean = !isCompacted && !isContextExcluded && when (role) {
    "USER" -> true
    "ASSISTANT" -> content.isNotBlank() || !toolCallsJson.isNullOrBlank() || !attachmentsJson.isNullOrBlank()
    "TOOL" -> toolCallId != null && !content.startsWith(SessionUseCase.PENDING_TOOL_MARKER) && !content.startsWith(SessionUseCase.LEGACY_PENDING_TOOL_MARKER)
    else -> false
}
