package com.aharou.feature.agent.data.local.entity

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import kotlinx.serialization.Serializable

@Serializable
@Entity(tableName = "context_summaries", indices = [Index(value = ["sessionId"])])
data class ContextSummaryEntity(
    @PrimaryKey val summaryId: String,
    val sessionId: String,
    val markerId: String,
)

@Serializable
@Entity(tableName = "context_summary_sources", primaryKeys = ["summaryId", "sourceId"],
    indices = [Index(value = ["sourceId"]), Index(value = ["summaryId", "position"], unique = true)])
data class ContextSummarySourceEntity(
    val summaryId: String,
    val sourceId: String,
    val position: Int,
    val fingerprint: String,
)
