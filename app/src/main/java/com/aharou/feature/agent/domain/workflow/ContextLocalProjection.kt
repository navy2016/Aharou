package com.aharou.feature.agent.domain.workflow

import com.aharou.feature.agent.domain.model.AgentMessage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal suspend fun localContextProjection(
    messages: List<AgentMessage>, request: CompactionRequest, planner: ContextTrimPlanner,
    hardPercent: Int, softPercent: Int,
): List<AgentMessage> {
    val estimated = request.estimate(messages)
    val hard = (request.inputBudget.toLong() * hardPercent / 100).toInt()
    val soft = (request.inputBudget.toLong() * softPercent / 100).toInt()
    val fixed = request.estimate(emptyList())
    if (estimated < minOf(hard, soft) || hard <= fixed) return messages
    val target = if (estimated >= hard) fixed + ((hard - fixed).toLong() * ContextCompactor.COMPACTION_TARGET_PERCENT / 100).toInt() else soft
    return withContext(Dispatchers.IO) {
        val ladder = planner.planTrim(messages, target, true, request.systemPrompt, request.tools,
            ContextTrimPlanner.TRIM_KEEP_RECENT_ITERATIONS, request::estimate)
        var result = ladder.messages
        val softened = ContextCompactor.softTrimToolOutputs(result, planner::storeOriginalToolOutput)
        if (request.estimate(softened) < request.estimate(result)) result = softened
        if (estimated >= hard) {
            val images = keepNewestImages(result, ContextCompactor.FORCED_TRIM_IMAGES)
            if (request.estimate(images) < request.estimate(result)) result = images
        }
        result
    }
}
