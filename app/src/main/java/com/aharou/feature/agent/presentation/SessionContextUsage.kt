package com.aharou.feature.agent.presentation

import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.data.local.dao.AgentMessageDao
import com.aharou.feature.agent.domain.model.ChatSession
import com.aharou.feature.agent.domain.workflow.AgentEvent
import com.aharou.feature.agent.domain.workflow.AgentWorkflow
import com.aharou.feature.settings.data.repository.GeneralSettingsRepository
import com.aharou.feature.settings.domain.repository.AIProviderRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal suspend fun observeSessionContextUsage(
    sessions: StateFlow<ChatSession?>, active: StateFlow<Set<String>>, workflow: AgentWorkflow,
    messages: AgentMessageDao, settings: GeneralSettingsRepository, providers: AIProviderRepository,
    tracker: CompactionUsageTracker, idle: (String) -> Boolean,
    pending: (String) -> Unit, publish: (String, AgentEvent.ContextUsage) -> Unit,
) {
    val projectionSettings = combine(settings.contextTrimRoundsFlow, settings.ocrForTextOnlyModelsFlow,
        settings.privacyMaskingEnabledFlow, settings.compactionThresholdPercentFlow,
        settings.softCompactionThresholdPercentFlow) { rounds, ocr, mask, hard, soft -> listOf(rounds, ocr, mask, hard, soft) }
    combine(sessions, active, projectionSettings, providers.getAllProviders()) { session, running, _, _ ->
        session?.takeIf { it.id !in running }
    }.flatMapLatest { session ->
        if (session == null) flowOf(null)
        else messages.getMessagesBySessionPaged(session.id, 1).map { session }
    }.collectLatest { session ->
        if (session == null || !idle(session.id)) return@collectLatest
        val ticket = tracker.beginEstimate(session.id)
        pending(session.id)
        try {
            val usage = workflow.estimateSessionContext(session.id)
            if (sessions.value == session && idle(session.id) && tracker.finishEstimate(session.id, ticket)) publish(session.id, usage)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            FileLogger.w("ContextUsage", "Estimate unavailable: ${e.javaClass.simpleName}")
        } finally {
            tracker.finishEstimate(session.id, ticket)
        }
    }
}
