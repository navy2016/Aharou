package com.aharou.feature.agent.presentation

import com.aharou.feature.agent.domain.workflow.AgentEvent

/** 主线程上的估算身份：新请求用量或新估算会撤销旧估算的发布权。 */
internal class CompactionUsageTracker {
    private val estimates = mutableMapOf<String, Any>()
    private val models = mutableMapOf<String, Any>()

    fun modelIdentity(sessionId: String): Any = models.getOrPut(sessionId) { Any() }

    fun modelChanged(sessionId: String) {
        models[sessionId] = Any()
        invalidate(sessionId)
    }

    fun beginEstimate(sessionId: String): Any = Any().also { estimates[sessionId] = it }

    fun finishEstimate(sessionId: String, ticket: Any): Boolean {
        if (estimates[sessionId] !== ticket) return false
        estimates.remove(sessionId)
        return true
    }

    fun invalidate(sessionId: String) { estimates.remove(sessionId) }

    fun forget(sessionId: String) {
        invalidate(sessionId)
        models.remove(sessionId)
    }

    fun report(
        sessionId: String,
        usage: AgentEvent.ContextUsage,
        usages: Map<String, AgentEvent.ContextUsage>
    ): Map<String, AgentEvent.ContextUsage> {
        invalidate(sessionId)
        return usages + (sessionId to usage)
    }
}
