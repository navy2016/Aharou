package com.aharou.feature.agent.domain.session

import com.aharou.feature.agent.data.local.entity.AgentMessageEntity
import com.aharou.feature.agent.domain.model.AgentImage
import com.aharou.feature.agent.domain.model.AgentMessage
import com.aharou.feature.agent.domain.model.id
import org.junit.Assert.*
import org.junit.Test

class CompactionHistoryHandoffTest {
    private val stored = AgentMessageEntity("user", "s", "USER", "/skill args", 100)
    private val snapshot = CompactionSourceSnapshot("s", listOf(stored), listOf("source"), stored.id, emptyList())
    private val summary = AgentMessage.AssistantMessage(id = "summary", content = "handoff")
    private val runtime = AgentMessage.UserMessage(id = "user", content = "expanded skill and args",
        images = listOf(AgentImage("image/png", "pixels")))

    @Test fun unchangedSourceKeepsLiveInputAndIncludesAppendedTail() {
        val appended = AgentMessageEntity("appended", "s", "USER", "new", 200)
        val newMessage = AgentMessage.UserMessage(id = appended.id, content = appended.content)
        val result = mergeCompactionHistory(snapshot, listOf(stored, appended),
            listOf(summary, AgentMessage.UserMessage(id = stored.id, content = stored.content), newMessage), listOf(runtime))
        assertEquals(listOf(summary, runtime, newMessage), result)
    }

    @Test fun editedOrDeletedStoredTailCannotBeRestoredFromOldRuntime() {
        val edited = stored.copy(content = "edited")
        val result = mergeCompactionHistory(snapshot, listOf(edited),
            listOf(summary, AgentMessage.UserMessage(id = edited.id, content = edited.content)), listOf(runtime))
        assertEquals("edited", (result.last() as AgentMessage.UserMessage).content)
        assertEquals(listOf(summary), mergeCompactionHistory(snapshot, emptyList(), listOf(summary), listOf(runtime)))
    }

    @Test fun unpersistedCurrentInputStaysBeforeNewerAppendedMessages() {
        val transient = AgentMessage.UserMessage(id = "transient", content = "current request")
        val newMessage = AgentMessage.UserMessage(id = "appended", content = "new")
        val result = mergeCompactionHistory(snapshot, listOf(stored), listOf(summary, runtime, newMessage), listOf(runtime, transient))
        assertEquals(listOf("summary", "user", "transient", "appended"), result.map { it.id })
    }
}
