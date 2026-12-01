package com.aharou.feature.agent.presentation

import com.aharou.feature.agent.data.local.dao.AgentMessageDao
import com.aharou.feature.agent.data.local.entity.AgentMessageEntity
import com.aharou.feature.agent.domain.session.MessagePersistenceUseCase
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

class MessageRegenerator @Inject constructor(
    private val messages: AgentMessageDao,
    private val persistence: MessagePersistenceUseCase,
) {
    private val runningSessions = ConcurrentHashMap.newKeySet<String>()

    suspend fun regenerate(
        sessionId: String,
        messageId: String,
        cancelTurn: suspend () -> Unit,
        restart: suspend (AgentMessageEntity) -> Unit,
        selectVariant: (String, Int) -> Unit,
    ) {
        if (!runningSessions.add(sessionId)) return
        try {
            if (regenerationUser(messages.getMessagesBySessionOnce(sessionId), messageId) == null) return
            cancelTurn()
            val all = messages.getMessagesBySessionOnce(sessionId)
            val user = regenerationUser(all, messageId) ?: return
            val restored = persistence.restore(user)
            val oldTurn = all.filter { it.timestamp > user.timestamp && it.isAnswerMaterial() }
            val groupId = all.firstOrNull { it.id == messageId }?.variantGroupId
                ?: oldTurn.firstNotNullOfOrNull { it.variantGroupId }
                ?: oldTurn.firstOrNull { it.role == MessageRole.ASSISTANT.name }?.id
                ?: UUID.randomUUID().toString()
            val indices = oldTurn.filter { it.variantGroupId == groupId }.map { it.variantIndex }.distinct().sorted()
            val activeIndex = oldTurn.firstOrNull { it.variantGroupId == groupId && !it.isContextExcluded }?.variantIndex
                ?: indices.lastOrNull() ?: 0
            val previousActiveIds = oldTurn.filter { !it.isContextExcluded }.map { it.id }
            val ungrouped = oldTurn.filter { it.variantGroupId == null }.map { it.id }
            val oldIds = oldTurn.map { it.id }
            val nextIndex = if (indices.isEmpty()) { if (oldTurn.isEmpty()) 0 else 1 } else indices.last() + 1
            val knownIds = all.mapTo(HashSet()) { it.id }
            try {
                persistence.updateVariants(sessionId, setOf(user.id)) { current ->
                    current.filter { it.id in oldIds }.map { row ->
                        row.copy(variantGroupId = row.variantGroupId ?: groupId,
                            variantIndex = if (row.id in ungrouped) activeIndex else row.variantIndex, isContextExcluded = true)
                    }
                }
                restart(restored)
            } finally {
                withContext(NonCancellable) {
                    val current = messages.getMessagesBySessionOnce(sessionId)
                    val laterUser = current.firstOrNull { it.id !in knownIds && it.isUserInput() }
                    val generated = current.filter {
                        it.id !in knownIds && it.isAnswerMaterial() &&
                            (laterUser == null || it.timestamp < laterUser.timestamp)
                    }
                    if (generated.any { it.content.hasVisibleContent() || !it.attachmentsJson.isNullOrBlank() || !it.reasoning.isNullOrBlank() }) {
                        val generatedIds = generated.mapTo(hashSetOf()) { it.id }
                        persistence.updateVariants(sessionId) { rows ->
                            rows.filter { it.id in generatedIds || it.variantGroupId == groupId }.map {
                                if (it.id in generatedIds) it.copy(variantGroupId = groupId, variantIndex = nextIndex, isContextExcluded = false)
                                else it.copy(isContextExcluded = true)
                            }
                        }
                        val positions = (indices + (if (ungrouped.isNotEmpty()) listOf(activeIndex) else emptyList()) + nextIndex).distinct().sorted()
                        selectVariant(groupId, positions.indexOf(nextIndex))
                    } else {
                        var restoredSelection = false
                        persistence.updateVariants(sessionId) { rows ->
                            // 用户已切到另一有效版本时，迟到的失败收尾不得把旧版本重新加入上下文。
                            if (rows.any { it.variantGroupId == groupId && !it.isContextExcluded && it.id !in previousActiveIds }) emptyList()
                            else rows.filter { it.id in previousActiveIds && it.variantGroupId == groupId && it.variantIndex == activeIndex }
                                .map { it.copy(isContextExcluded = false) }.also { restoredSelection = it.isNotEmpty() }
                        }
                        if (restoredSelection) selectVariant(groupId, (indices.indexOf(activeIndex)).coerceAtLeast(0))
                    }
                    persistence.invalidateHistory(sessionId)
                }
            }
        } finally {
            runningSessions.remove(sessionId)
        }
    }
}

internal fun regenerationUser(all: List<AgentMessageEntity>, messageId: String): AgentMessageEntity? {
    val target = all.firstOrNull { it.id == messageId } ?: return null
    if (target.role != MessageRole.USER.name && target.role != MessageRole.ASSISTANT.name) return null
    if (target.isCompactionMarker || target.isContextSummary || target.content.startsWith(BACKGROUND_NOTIFICATION_PREFIX)) return null
    val user = all.lastOrNull { it.isUserInput() } ?: return null
    return user.takeIf { target.id == it.id || (target.role == MessageRole.ASSISTANT.name && target.timestamp > it.timestamp) }
}

private fun AgentMessageEntity.isAnswerMaterial(): Boolean =
    role != MessageRole.USER.name && !isContextSummary && !isCompactionMarker &&
        toolName != COMPACTION_FAILURE_TOOL_NAME && toolName != SAMPLING_LOOP_TOOL_NAME &&
        !content.startsWith(SIDE_QUESTION_PREFIX) && (!isContextExcluded || variantGroupId != null)

private fun AgentMessageEntity.isUserInput(): Boolean =
    role == MessageRole.USER.name && !isCompactionMarker && !isContextSummary && !content.startsWith(BACKGROUND_NOTIFICATION_PREFIX)
