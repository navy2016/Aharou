package com.aharou.feature.agent.domain.session

import android.app.Application
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.aharou.feature.agent.data.local.database.AgentDatabase
import com.aharou.feature.agent.data.local.entity.AgentMessageEntity
import com.aharou.feature.agent.data.local.entity.ChatSessionEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(application = Application::class)
class ContextSummaryStoreTest {
    private lateinit var db: AgentDatabase
    private lateinit var store: ContextSummaryStore
    private val messages get() = db.agentMessageDao()
    private fun row(id: String, time: Long, role: String = "USER") = AgentMessageEntity(id, "s", role, id, time)
    private fun pair(id: String, anchor: Long) = listOf(row("m$id", anchor - 2).copy(isCompactionMarker = true),
        row(id, anchor - 1, "ASSISTANT").copy(isContextSummary = true))

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AgentDatabase::class.java).build()
        store = ContextSummaryStore(db)
    }
    @After fun tearDown() { db.close() }
    private suspend fun seed() {
        db.chatSessionDao().upsert(ChatSessionEntity("s", "title", 0, 0))
        messages.insertAll(listOf(row("a", 10), row("b", 20, "ASSISTANT"), row("tail", 100)))
    }
    private suspend fun firstSummary() {
        seed()
        assertTrue(store.commit(requireNotNull(store.capture("s", listOf("a", "b"), "tail")), pair("s1", 100)))
    }
    private suspend fun nested() {
        firstSummary()
        messages.insert(row("later", 200))
        assertTrue(store.commit(requireNotNull(store.capture("s", listOf("ms1", "s1", "tail"), "later")), pair("s2", 200)))
    }

    @Test fun appendedTailDoesNotInvalidateCapturedPrefix() = runTest {
        seed()
        val snapshot = requireNotNull(store.capture("s", listOf("a", "b"), "tail"))
        messages.insert(row("appended", 200))
        assertTrue(store.commit(snapshot, pair("s1", 100)))
        assertFalse(requireNotNull(messages.getMessageById("appended")).isCompacted)
        assertEquals(2, db.contextSummaryDao().sources("s").size)
    }

    @Test fun editedSourceRejectsLateCommitWithoutHidingAnyRows() = runTest {
        seed()
        val snapshot = requireNotNull(store.capture("s", listOf("a", "b"), "tail"))
        messages.updateMessageContent("a", "changed")
        assertFalse(store.commit(snapshot, pair("s1", 100)))
        assertTrue(messages.getMessagesBySessionOnce("s").none { it.isCompacted || it.isContextSummary })
    }

    @Test fun changedVariantRejectsLateCommit() = runTest {
        seed()
        val snapshot = requireNotNull(store.capture("s", listOf("a", "b"), "tail"))
        messages.insert(requireNotNull(messages.getMessageById("b")).copy(isContextExcluded = true, variantGroupId = "g"))
        assertFalse(store.commit(snapshot, pair("s1", 100)))
    }

    @Test fun deletedAnchorOrSessionRejectsLateCommit() = runTest {
        seed()
        val snapshot = requireNotNull(store.capture("s", listOf("a", "b"), "tail"))
        messages.deleteMessageById("tail")
        assertFalse(store.commit(snapshot, pair("s1", 100)))
        messages.insert(row("tail", 100))
        db.chatSessionDao().delete("s")
        assertFalse(store.commit(snapshot, pair("s1", 100)))
    }

    @Test fun deletingUncompressedTailPreservesSummaryAndSources() = runTest {
        firstSummary()
        store.mutate("s", emptySet(), setOf("tail"))
        assertNotNull(messages.getMessageById("s1"))
        assertEquals(1, db.contextSummaryDao().records("s").size)
        assertTrue(requireNotNull(messages.getMessageById("a")).isCompacted)
    }

    @Test fun editingSecondSummarySourceRestoresTheFirstSummaryOnly() = runTest {
        nested()
        val edited = requireNotNull(messages.getMessageById("tail")).copy(content = "edited")
        store.mutate("s", setOf("tail"), replacement = listOf(edited))
        assertNull(messages.getMessageById("s2"))
        assertFalse(requireNotNull(messages.getMessageById("s1")).isCompacted)
        assertTrue(requireNotNull(messages.getMessageById("a")).isCompacted)
        assertEquals("edited", messages.getMessageById("tail")!!.content)
    }

    @Test fun editingOriginalSourceInvalidatesTheWholeDependencyChain() = runTest {
        nested()
        val edited = requireNotNull(messages.getMessageById("a")).copy(content = "edited")
        store.mutate("s", setOf("a"), replacement = listOf(edited))
        assertTrue(db.contextSummaryDao().records("s").isEmpty())
        assertTrue(messages.getMessagesBySessionOnce("s").none { it.isContextSummary || it.isCompactionMarker || it.isCompacted })
    }

    @Test fun unrelatedInactiveVariantDeletionDoesNotInvalidateSummary() = runTest {
        firstSummary()
        messages.insert(row("unused", 30, "ASSISTANT").copy(variantGroupId = "g", variantIndex = 1, isContextExcluded = true))
        store.mutate("s", emptySet(), setOf("unused"))
        assertNotNull(messages.getMessageById("s1"))
    }

    @Test fun cancellationRollsBackSummaryAndHiddenFlagsTogether() = runTest {
        seed()
        val snapshot = requireNotNull(store.capture("s", listOf("a", "b"), "tail"))
        val result = runCatching { db.withTransaction { store.commit(snapshot, pair("s1", 100)); throw CancellationException("cancel") } }
        assertTrue(result.exceptionOrNull() is CancellationException)
        assertTrue(db.contextSummaryDao().records("s").isEmpty())
        assertTrue(messages.getMessagesBySessionOnce("s").none { it.isCompacted })
    }

    @Test fun repeatedCommitCannotOverwriteTheFirstSummary() = runTest {
        seed()
        val snapshot = requireNotNull(store.capture("s", listOf("a", "b"), "tail"))
        assertTrue(store.commit(snapshot, pair("s1", 100)))
        assertFalse(store.commit(snapshot, pair("s2", 100)))
        assertEquals(listOf("s1"), db.contextSummaryDao().records("s").map { it.summaryId })
    }

    @Test fun directSourceChangesAreDetectedOnHistoryRepair() = runTest {
        firstSummary()
        messages.updateMessageContent("a", "external edit")
        assertTrue(store.repair("s"))
        assertNull(messages.getMessageById("s1"))
        assertFalse(requireNotNull(messages.getMessageById("a")).isCompacted)
    }

    @Test fun deletedSessionAlsoDeletesSummaryMetadata() = runTest {
        firstSummary()
        messages.deleteBySession("s")
        assertTrue(db.contextSummaryDao().records("s").isEmpty())
        assertTrue(db.contextSummaryDao().sources("s").isEmpty())
    }
}
