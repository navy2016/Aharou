package com.aharou.feature.agent.domain.session

import com.aharou.feature.agent.data.local.entity.AgentMessageEntity
import com.aharou.feature.agent.data.local.entity.ContextSummaryEntity
import com.aharou.feature.agent.data.local.entity.ContextSummarySourceEntity
import org.junit.Assert.*
import org.junit.Test
import java.security.MessageDigest

class ContextSummaryGraphTest {
    private fun row(id: String, time: Long, role: String = "USER") = AgentMessageEntity(id, "s", role, id, time)
    private val original = row("a", 10)
    private val marker = row("marker", 20).copy(isCompactionMarker = true)
    private val summary = row("summary", 21, "ASSISTANT").copy(isContextSummary = true)
    private val tail = row("tail", 100)
    private val records = listOf(ContextSummaryEntity(summary.id, "s", marker.id))
    private val sources = listOf(ContextSummarySourceEntity(summary.id, original.id, 0, summarySourceFingerprint(original)))
    private val rows = listOf(original.copy(isCompacted = true, compactedBySummaryId = summary.id), marker, summary, tail)

    @Test fun archiveReferenceAndFullBodyHaveTheSameVersion() {
        val text = "large".repeat(50_000)
        val hash = MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
        val whole = original.copy(content = text)
        val archived = original.copy(content = "preview\n[aharou-message-archive:v1:content:$hash]")
        assertEquals(summarySourceFingerprint(whole), summarySourceFingerprint(archived))
        assertNotEquals(summarySourceFingerprint(whole), summarySourceFingerprint(original.copy(content = "other")))
    }

    @Test fun usageAndCompactionOwnershipDoNotChangeTheSourceVersion() {
        assertEquals(summarySourceFingerprint(original), summarySourceFingerprint(original.copy(inputTokens = 900,
            outputTokens = 100, error = "display", isCompacted = true, compactedBySummaryId = "summary")))
    }

    @Test fun sourceVariantAndAttachmentChangesAlterTheVersion() {
        assertNotEquals(summarySourceFingerprint(original), summarySourceFingerprint(original.copy(variantGroupId = "g", variantIndex = 1)))
        assertNotEquals(summarySourceFingerprint(original), summarySourceFingerprint(original.copy(attachmentsJson = "[]")))
        assertNotEquals(summarySourceFingerprint(original), summarySourceFingerprint(original.copy(isContextExcluded = true)))
    }

    @Test fun tailEditHasNoSummaryDependency() {
        assertTrue(ContextSummaryGraph(rows, records, sources).affected(setOf(tail.id)).isEmpty())
    }

    @Test fun legacyUnknownSourceChangeConservativelyInvalidatesLegacySummary() {
        val unknown = original.copy(isCompacted = true)
        val graph = ContextSummaryGraph(listOf(unknown, marker, summary, tail), emptyList(), emptyList())
        assertEquals(setOf(summary.id), graph.affected(setOf(original.id)))
        assertTrue(graph.affected(setOf(tail.id)).isEmpty())
    }

    @Test fun forkBeforeSummaryRestoresTheOriginalWithoutFutureInformation() {
        val fork = planSummaryFork(rows, rows.take(1), records, sources, "fork")
        assertEquals(1, fork.messages.size)
        assertFalse(fork.messages.single().isCompacted)
        assertNull(fork.messages.single().compactedBySummaryId)
        assertTrue(fork.records.isEmpty())
        assertEquals(original.content, fork.messages.single().content)
    }

    @Test fun forkWithCompleteCoverageRemapsAllSummaryReferences() {
        val fork = planSummaryFork(rows, rows, records, sources, "fork")
        val record = fork.records.single()
        val source = fork.sources.single()
        assertEquals("fork", record.sessionId)
        assertNotEquals(summary.id, record.summaryId)
        assertEquals(record.summaryId, source.summaryId)
        assertEquals(record.summaryId, fork.messages.first().compactedBySummaryId)
        assertEquals(source.fingerprint, summarySourceFingerprint(fork.messages.first()))
        assertTrue(fork.messages.any { it.id == record.markerId && it.isCompactionMarker })
    }

    @Test fun forkDoesNotCopyUnprovenLegacySummary() {
        val fork = planSummaryFork(rows, rows, emptyList(), emptyList(), "fork")
        assertTrue(fork.messages.none { it.isContextSummary || it.isCompactionMarker || it.isCompacted })
        assertEquals(listOf(original.content, tail.content), fork.messages.map { it.content })
    }

    @Test fun forkDropsSummaryWithEditedSource() {
        val changed = rows.map { if (it.id == original.id) it.copy(content = "edited") else it }
        val fork = planSummaryFork(changed, changed, records, sources, "fork")
        assertTrue(fork.records.isEmpty())
        assertEquals("edited", fork.messages.first().content)
        assertFalse(fork.messages.first().isCompacted)
    }
}
