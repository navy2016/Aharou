package com.aharou.feature.agent.domain.session

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.aharou.feature.agent.data.local.database.AgentDatabase
import com.aharou.feature.agent.data.local.entity.AgentMessageEntity
import com.aharou.feature.agent.data.local.entity.ChatSessionEntity
import com.aharou.feature.agent.domain.model.AgentMessage
import com.aharou.feature.agent.presentation.MessageRole
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File

@RunWith(AndroidJUnit4::class)
@Config(application = Application::class)
class MessagePersistenceArchiveTest {
    @get:Rule val temporaryFolder = TemporaryFolder()
    private lateinit var database: AgentDatabase
    private val dao get() = database.agentMessageDao()

    @Before fun setUp() {
        database = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AgentDatabase::class.java).build()
    }
    @After fun tearDown() { database.close() }
    private fun persistence(store: MessageArchiveStore) = MessagePersistenceUseCase(dao, database, store)
    private fun entity(id: String, role: MessageRole, timestamp: Long) = AgentMessageEntity(id, "session", role.name, "long".repeat(60_000), timestamp)

    @Test fun persistedContentAndReasoningRemainCompleteAfterHistoryReload() = runTest {
        database.chatSessionDao().upsert(ChatSessionEntity("session", "title", 0, 0))
        val store = MessageArchiveStore(File(temporaryFolder.root, "archive"))
        val content = "content".repeat(50_000)
        val reasoning = "reasoning".repeat(50_000)
        persistence(store).persist("session", MessageRole.ASSISTANT, content, id = "message", reasoning = reasoning)
        val saved = requireNotNull(dao.getMessageById("message"))
        assertTrue(saved.content.toByteArray().size <= MessagePersistenceUseCase.MAX_CONTENT_BYTES)
        assertTrue(requireNotNull(saved.reasoning).toByteArray().size <= MessagePersistenceUseCase.MAX_CONTENT_BYTES)
        val reloaded = persistence(MessageArchiveStore(File(temporaryFolder.root, "archive")))
        assertEquals(content, reloaded.restore(saved).content)
        assertEquals(reasoning, reloaded.restore(saved).reasoning)
        val history = reloaded.buildHistory("session", "[running]").single() as AgentMessage.AssistantMessage
        assertEquals(content, history.content)
        assertEquals(reasoning, history.reasoning)
    }

    @Test fun updateContentPreservesOldSnapshotAndStoresBoundedNewSnapshot() = runTest {
        val store = MessageArchiveStore(File(temporaryFolder.root, "archive"))
        val original = entity("message", MessageRole.ASSISTANT, 1)
        val old = store.prepareForStorage(original)
        dao.insert(old)
        val replacement = "new".repeat(100_000)
        persistence(store).updateContent("message", replacement)
        val saved = requireNotNull(dao.getMessageById("message"))
        assertTrue(saved.content.toByteArray().size <= MessagePersistenceUseCase.MAX_CONTENT_BYTES)
        assertEquals(replacement, store.restore(saved).content)
        assertEquals(original, store.restore(old))
    }

    @Test fun deletingUserAlsoDeletesLaterRowsAndTheirArchives() = runTest {
        val store = mockk<MessageArchiveStore>(relaxed = true)
        dao.insertAll(listOf(entity("user", MessageRole.USER, 1), entity("assistant", MessageRole.ASSISTANT, 2)))
        persistence(store).deleteMessage("user")
        assertTrue(dao.getMessagesBySessionOnce("session").isEmpty())
        coVerify(exactly = 1) { store.deleteMessage("session", "user") }
        coVerify(exactly = 1) { store.deleteMessage("session", "assistant") }
    }

    @Test fun rewindPreservesEarlierSummaryAndItsArchives() = runTest {
        val store = mockk<MessageArchiveStore>(relaxed = true)
        val kept = entity("kept", MessageRole.USER, 1).copy(isCompacted = true, compactedBySummaryId = "summary")
        val marker = entity("marker", MessageRole.USER, 2).copy(isCompactionMarker = true)
        val summary = entity("summary", MessageRole.ASSISTANT, 3).copy(isContextSummary = true)
        dao.insertAll(listOf(kept, marker, summary, entity("removed", MessageRole.ASSISTANT, 4)))
        persistence(store).rewindConversation("session", 4)
        assertEquals(listOf("kept", "marker", "summary"), dao.getMessagesBySessionOnce("session").map { it.id })
        coVerify(exactly = 0) { store.deleteMessage("session", "kept") }
        coVerify(exactly = 0) { store.deleteMessage("session", "summary") }
        coVerify(exactly = 0) { store.deleteMessage("session", "marker") }
        coVerify(exactly = 1) { store.deleteMessage("session", "removed") }
    }

    @Test fun deletingFromTimestampOnlyRemovesArchivesForDeletedRows() = runTest {
        val store = mockk<MessageArchiveStore>(relaxed = true)
        dao.insertAll(listOf(entity("user", MessageRole.USER, 1), entity("assistant", MessageRole.ASSISTANT, 2)))
        persistence(store).deleteMessagesFromTimestamp("session", 2)
        assertEquals(listOf("user"), dao.getMessagesBySessionOnce("session").map { it.id })
        coVerify(exactly = 0) { store.deleteMessage("session", "user") }
        coVerify(exactly = 1) { store.deleteMessage("session", "assistant") }
    }
}
