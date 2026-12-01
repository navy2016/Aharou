package com.aharou.feature.agent.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.aharou.feature.agent.data.local.entity.ContextSummaryEntity
import com.aharou.feature.agent.data.local.entity.ContextSummarySourceEntity

@Dao
interface ContextSummaryDao {
    @Query("SELECT * FROM context_summaries WHERE sessionId = :sessionId")
    suspend fun records(sessionId: String): List<ContextSummaryEntity>

    @Query("SELECT s.* FROM context_summary_sources s JOIN context_summaries c ON c.summaryId = s.summaryId WHERE c.sessionId = :sessionId ORDER BY s.summaryId, s.position")
    suspend fun sources(sessionId: String): List<ContextSummarySourceEntity>

    @Query("SELECT * FROM context_summaries WHERE sessionId = :sessionId AND summaryId > :after ORDER BY summaryId LIMIT :limit")
    suspend fun recordsPage(sessionId: String, after: String, limit: Int): List<ContextSummaryEntity>

    @Query("SELECT s.* FROM context_summary_sources s JOIN context_summaries c ON c.summaryId = s.summaryId " +
        "WHERE c.sessionId = :sessionId AND (s.summaryId > :afterSummary OR (s.summaryId = :afterSummary AND s.position > :afterPosition)) " +
        "ORDER BY s.summaryId, s.position LIMIT :limit")
    suspend fun sourcesPage(sessionId: String, afterSummary: String, afterPosition: Int, limit: Int): List<ContextSummarySourceEntity>

    @Query("SELECT * FROM context_summaries WHERE summaryId = :id")
    suspend fun getRecord(id: String): ContextSummaryEntity?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertRecord(record: ContextSummaryEntity)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertSources(sources: List<ContextSummarySourceEntity>)

    @Query("DELETE FROM context_summary_sources WHERE summaryId IN (:ids)")
    suspend fun deleteSources(ids: List<String>)

    @Query("DELETE FROM context_summaries WHERE summaryId IN (:ids)")
    suspend fun deleteRecords(ids: List<String>)
}
