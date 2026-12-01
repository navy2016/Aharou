package com.aharou.feature.agent.domain.session

import androidx.room.withTransaction
import com.aharou.feature.agent.data.local.database.AgentDatabase
import com.aharou.feature.agent.data.local.entity.AgentMessageEntity
import kotlinx.coroutines.CancellationException
import com.aharou.core.util.FileLogger

internal class ContextMessageMutations(
    private val database: AgentDatabase,
    private val summaries: ContextSummaryStore,
    private val archives: MessageArchiveStore,
    private val onCommitted: (String) -> Unit,
) {
    private val messages get() = database.agentMessageDao()

    suspend fun deleteFrom(sessionId: String, cutoff: Long) {
        val removed = database.withTransaction {
            val rows = messages.getMessagesBySessionOnce(sessionId)
            (summaries.mutate(sessionId, emptySet(), rows.filter { it.timestamp >= cutoff }.mapTo(hashSetOf()) { it.id }) + repairVariants(sessionId))
                .also { onCommitted(sessionId) }
        }
        cleanArchives(removed)
    }

    suspend fun delete(id: String): String? {
        val removed = database.withTransaction {
            val row = messages.getMessageById(id) ?: return@withTransaction emptyList()
            if (row.isContextSummary || row.isCompactionMarker) return@withTransaction emptyList()
            val ids = if (row.role == "USER") messages.getMessagesBySessionOnce(row.sessionId)
                .filter { it.timestamp >= row.timestamp }.mapTo(hashSetOf()) { it.id } else setOf(id)
            (summaries.mutate(row.sessionId, emptySet(), ids) + repairVariants(row.sessionId))
                .also { onCommitted(row.sessionId) }
        }
        cleanArchives(removed)
        return removed.firstOrNull()?.sessionId
    }

    suspend fun edit(id: String, content: String): String? {
        val before = messages.getMessageById(id) ?: return null
        if (before.isContextSummary || before.isCompactionMarker || before.content == content) return null
        val saved = archives.prepareForStorage(before.copy(content = content, reasoning = null, toolCallsJson = null,
            toolArgs = null, signature = null, thinkingBlocksJson = null, attachmentsJson = null))
        val removed = database.withTransaction {
            val latest = messages.getMessageById(id) ?: error("Message no longer exists")
            check(summarySourceFingerprint(latest) == summarySourceFingerprint(before)) { "Message changed while editing" }
            summaries.mutate(before.sessionId, setOf(id), replacement = listOf(latest.copy(content = saved.content)))
                .also { onCommitted(before.sessionId) }
        }
        cleanArchives(removed)
        return before.sessionId
    }

    suspend fun updateVariants(sessionId: String, changedSources: Set<String> = emptySet(), block: (List<AgentMessageEntity>) -> List<AgentMessageEntity>) {
        val removed = database.withTransaction {
            val rows = messages.getMessagesBySessionOnce(sessionId)
            val updates = block(rows).filterNot { it.isContextSummary || it.isCompactionMarker }
            val original = rows.associateBy { it.id }
            check(updates.all { it.sessionId == sessionId && it.id in original }) { "Variant messages changed" }
            val changed = updates.filter { summarySourceFingerprint(it) != summarySourceFingerprint(original.getValue(it.id)) }
            summaries.mutate(sessionId, changed.mapTo(hashSetOf()) { it.id } + changedSources, replacement = changed)
                .also { if (changed.isNotEmpty() || changedSources.isNotEmpty() || it.isNotEmpty()) onCommitted(sessionId) }
        }
        cleanArchives(removed)
    }

    suspend fun selectVariant(sessionId: String, groupId: String, position: Int): Int? {
        var selectedPosition: Int? = null
        updateVariants(sessionId) { rows ->
            val members = rows.filter { it.variantGroupId == groupId && !it.isContextSummary && !it.isCompactionMarker }
            val indices = members.map { it.variantIndex }.distinct().sorted()
            if (indices.isEmpty()) emptyList() else {
                val selected = position.coerceIn(0, indices.lastIndex)
                selectedPosition = selected
                members.map { it.copy(isContextExcluded = it.variantIndex != indices[selected]) }
            }
        }
        return selectedPosition
    }

    suspend fun deleteVariant(sessionId: String, groupId: String, position: Int): Int? {
        var selectedPosition: Int? = null
        val removed = database.withTransaction {
            val members = messages.getMessagesBySessionOnce(sessionId)
                .filter { it.variantGroupId == groupId && !it.isContextSummary && !it.isCompactionMarker }
            val indices = members.map { it.variantIndex }.distinct().sorted()
            if (indices.size <= 1) return@withTransaction emptyList()
            val removedIndex = indices[position.coerceIn(0, indices.lastIndex)]
            val remaining = indices.filter { it != removedIndex }
            val active = members.firstOrNull { !it.isContextExcluded }?.variantIndex
            val selected = active?.takeIf { it in remaining } ?: remaining[(position - 1).coerceIn(0, remaining.lastIndex)]
            selectedPosition = remaining.indexOf(selected)
            val deletes = members.filter { it.variantIndex == removedIndex }.mapTo(hashSetOf()) { it.id }
            val updates = members.filter { it.id !in deletes }.map { it.copy(isContextExcluded = it.variantIndex != selected) }
            val changed = updates.filter { update -> members.first { it.id == update.id }.isContextExcluded != update.isContextExcluded }
            summaries.mutate(sessionId, changed.mapTo(hashSetOf()) { it.id }, deletes, updates).also { onCommitted(sessionId) }
        }
        cleanArchives(removed)
        return selectedPosition
    }

    private suspend fun repairVariants(sessionId: String): List<AgentMessageEntity> {
        val groups = messages.getMessagesBySessionOnce(sessionId).filter { it.variantGroupId != null && !it.isContextSummary && !it.isCompactionMarker }
            .groupBy { it.variantGroupId }
        val updates = groups.values.filter { group -> group.map { it.variantIndex }.distinct().size == 1 }
            .flatten().filter { it.isContextExcluded }.map { it.copy(isContextExcluded = false) }
        return if (updates.isNotEmpty()) summaries.mutate(sessionId, updates.mapTo(hashSetOf()) { it.id }, replacement = updates) else emptyList()
    }

    private suspend fun cleanArchives(removed: List<AgentMessageEntity>) {
        for (row in removed) try {
            archives.deleteMessage(row.sessionId, row.id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            FileLogger.w("ContextMutation", "Archive cleanup failed: ${e.javaClass.simpleName}")
        }
    }
}
