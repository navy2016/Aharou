package com.aharou.feature.agent.presentation.component

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.aharou.R
import com.aharou.core.theme.Radius
import com.aharou.core.theme.Spacing
import com.aharou.feature.agent.data.local.entity.SessionExecutionEntity
import com.aharou.feature.agent.domain.execution.ExecutionBinding

@Composable
internal fun PipelineExecutionPanel(parentId: String?, rows: List<SessionExecutionEntity>, busy: Set<String>,
    onRevalidate: (SessionExecutionEntity) -> Unit) {
    val owned = rows.filter { it.ownerSessionId == parentId }
    if (parentId == null || owned.isEmpty()) return
    var expanded by remember(parentId) { mutableStateOf(false) }
    TextButton(onClick = { expanded = !expanded }) { Text(stringResource(R.string.pipeline_workspaces, owned.size)) }
    if (expanded) Column(Modifier.heightIn(max = 240.dp).verticalScroll(rememberScrollState())) {
        owned.forEach { row ->
            ExecutionPreparationBanner(row.binding(), row.sessionId in busy, showReady = true) { onRevalidate(row) }
        }
    }
}

@Composable
internal fun ExecutionPreparationBanner(binding: ExecutionBinding?, busy: Boolean, showReady: Boolean = false, onRevalidate: () -> Unit) {
    if (binding == null || (binding.ready && !showReady)) return
    val state = binding.preparationState
    Surface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.lg, vertical = Spacing.xs),
        shape = RoundedCornerShape(Radius.mdLarge),
        color = MaterialTheme.colorScheme.surfaceVariant
    ) {
        Column(Modifier.padding(Spacing.md)) {
            Text(stringResource(when {
                busy -> R.string.execution_revalidating
                binding.ready -> R.string.execution_ready
                state == SessionExecutionEntity.PREPARING -> R.string.execution_preparing
                state == SessionExecutionEntity.INTERRUPTED -> R.string.execution_prepare_interrupted
                else -> R.string.execution_prepare_failed
            }), style = MaterialTheme.typography.bodyMedium)
            Text(binding.executionRoot, style = MaterialTheme.typography.bodySmall)
            binding.branch?.let { Text(stringResource(R.string.execution_branch, it), style = MaterialTheme.typography.bodySmall) }
            if (binding.isWorktree && (binding.ready || state in setOf(SessionExecutionEntity.INTERRUPTED, SessionExecutionEntity.FAILED))) {
                TextButton(onClick = onRevalidate, enabled = !busy) { Text(stringResource(R.string.execution_revalidate)) }
            }
        }
    }
}
