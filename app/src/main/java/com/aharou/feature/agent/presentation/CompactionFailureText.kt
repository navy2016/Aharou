package com.aharou.feature.agent.presentation

import android.content.Context
import com.aharou.R
import com.aharou.feature.agent.domain.workflow.AgentEvent

internal fun AgentEvent.CompactionFailed.displayReason(context: Context): String = when (reasonCode) {
    "timeout" -> context.getString(R.string.agent_compaction_timeout)
    "sources_changed" -> context.getString(R.string.agent_compaction_sources_changed)
    "archive_unavailable" -> context.getString(R.string.agent_compaction_archive_unavailable)
    "material_incomplete" -> context.getString(R.string.agent_compaction_material_incomplete)
    "internal_error" -> context.getString(R.string.agent_compaction_internal_error)
    else -> reason
}
