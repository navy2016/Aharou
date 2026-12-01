package com.aharou.feature.agent.domain.workflow

import com.aharou.feature.agent.domain.model.AgentImage
import com.aharou.feature.agent.domain.model.AgentMessage
import com.aharou.feature.agent.domain.provider.AIProvider
import com.aharou.feature.agent.domain.tool.ToolCall
import com.aharou.feature.workspace.domain.FileAccessProvider
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class ContextRequestProjectionTest {
    @Test fun nonVisualAssistantImagesAreConvertedOnceWithTheSameOcrText() = runTest {
        val image = AgentImage("image/png", "data")
        val messages = listOf(AgentMessage.AssistantMessage(content = "picture", images = listOf(image)))
        var calls = 0
        val projection = ContextRequestProjection.create(messages, false, 0, null, true) { calls++; "OCR" }
        val first = projection.project(messages)
        assertEquals(first, projection.project(messages))
        assertEquals(1, calls)
        assertTrue((first.single() as AgentMessage.AssistantMessage).images.isEmpty())
        assertTrue((first.single() as AgentMessage.AssistantMessage).content.contains("OCR"))
        assertEquals(listOf(image), (messages.single() as AgentMessage.AssistantMessage).images)
    }

    @Test fun retainedRoundsAndToolFoldingArePartOfTheMeasuredPayload() {
        val messages = listOf(AgentMessage.UserMessage(content = "old".repeat(10_000)),
            AgentMessage.AssistantMessage(content = "old response"), AgentMessage.UserMessage(content = "new"))
        val projection = ContextRequestProjection(true, rounds = 1)
        val request = CompactionRequest(mockk(relaxed = true), 1_000, "system", emptyList(), projection)
        assertEquals(listOf(messages.last()), projection.project(messages))
        assertEquals(ContextTokenEstimator.estimate("system", projection.project(messages), emptyList()), request.usage(messages).inputTokens)
    }

    @Test fun localTrimCanBeRebuiltAfterHistoryReloadWithoutChangingOriginals() = runTest {
        val stored = linkedMapOf<String, String>()
        val files = mockk<FileAccessProvider> {
            every { toDisplayPath(any()) } answers { firstArg<String>().replace("~", "/home/owner") }
            every { exists(any()) } answers { firstArg<String>() in stored }
            every { isFile(any()) } answers { firstArg<String>() in stored }
            every { writeFile(any(), any(), any(), any()) } answers { stored[firstArg()] = secondArg() }
        }
        val result = AgentMessage.ToolResultMessage(id = "call", toolName = "readFile", result = "source".repeat(5_000))
        val latest = AgentMessage.ToolResultMessage(id = "latest", toolName = "readFile", result = "latest".repeat(1_000))
        val history = listOf(AgentMessage.UserMessage(id = "user", content = "task"),
            AgentMessage.AssistantMessage(id = "call-owner", content = "", toolCalls = listOf(ToolCall("call", "readFile", emptyMap()))),
            result,
            AgentMessage.AssistantMessage(id = "latest-owner", content = "", toolCalls = listOf(ToolCall("latest", "readFile", emptyMap()))),
            latest, AgentMessage.AssistantMessage(id = "tail", content = "next"))
        val request = CompactionRequest(mockk<AIProvider>(relaxed = true), 8_000, "system", emptyList(), ContextRequestProjection(true))
        val first = localContextProjection(history, request, ContextTrimPlanner(files), 90, 55)
        val reloaded = history.map { if (it is AgentMessage.ToolResultMessage) it.copy() else it }
        val second = localContextProjection(reloaded, request, ContextTrimPlanner(files), 90, 55)
        assertEquals(first, second)
        assertNull(result.modelResult)
        assertEquals(30_000, result.result.length)
        assertTrue(request.estimate(first) < request.estimate(history))
        assertSame(latest, first.filterIsInstance<AgentMessage.ToolResultMessage>().last())
        assertNull(latest.modelResult)
        assertEquals(listOf(result.result), stored.values.toList())
        verify(exactly = 1) { files.writeFile(any(), result.result, any(), any()) }
        assertEquals(1, stored.size)
    }
}
