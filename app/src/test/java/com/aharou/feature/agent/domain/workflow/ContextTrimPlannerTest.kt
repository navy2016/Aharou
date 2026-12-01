package com.aharou.feature.agent.domain.workflow

import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.domain.model.AgentMessage
import com.aharou.feature.agent.domain.tool.ToolCall
import com.aharou.feature.workspace.domain.FileAccessProvider
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class ContextTrimPlannerTest {
    private class Archive(val home: String) {
        val contents = linkedMapOf<String, String>()
        val access = mockk<FileAccessProvider> {
            every { toDisplayPath(any()) } answers { firstArg<String>().replace("~", home) }
            every { exists(any()) } answers { contents.containsKey(firstArg()) }
            every { isFile(any()) } answers { contents.containsKey(firstArg()) }
            every { writeFile(any(), any(), any(), any()) } answers {
                assertFalse(thirdArg<Boolean>())
                contents[firstArg()] = secondArg()
            }
        }
        val planner = ContextTrimPlanner(access)
    }

    @Before fun setUp() {
        mockkObject(FileLogger)
        every { FileLogger.w(any(), any(), any()) } returns Unit
    }

    @After fun tearDown() { unmockkObject(FileLogger) }

    @Test fun interleavedTrimsKeepTheirOriginalEnvironmentAndReadableText() {
        val local = Archive("/root")
        val remote = Archive("/home/agent")
        val message = AgentMessage.ToolResultMessage(id = "call", toolName = "Bash", result = "same original")
        val localPath = requireNotNull(local.planner.storeOriginalToolOutput(message))
        val remotePath = requireNotNull(remote.planner.storeOriginalToolOutput(message))
        assertEquals(localPath, local.planner.storeOriginalToolOutput(message))
        assertTrue(localPath.startsWith("/root/.aharou/"))
        assertTrue(remotePath.startsWith("/home/agent/.aharou/"))
        assertEquals(message.result, local.contents.getValue(localPath))
        assertEquals(message.result, remote.contents.getValue(remotePath))
        assertEquals(1, local.contents.size)
        assertEquals(1, remote.contents.size)
    }

    @Test fun existingReferenceIsCheckedInTheSelectedArchiveOnly() {
        val owner = Archive("/home/owner")
        val other = Archive("/home/other")
        val path = "/home/owner/.aharou/tool-output/old.log"
        owner.contents[path] = "full original"
        val message = AgentMessage.ToolResultMessage(toolName = "Bash", result = """{"data":{"output_path":"$path"}}""")
        assertEquals(path, owner.planner.storeOriginalToolOutput(message))
        assertNull(other.planner.storeOriginalToolOutput(message))
        assertTrue(other.contents.isEmpty())
    }

    @Test fun ladderArgumentsAndResultsShareTheBoundArchive() {
        val archive = Archive("/home/agent")
        val argument = "argument-".repeat(3_000)
        val output = "result-".repeat(4_000)
        val call = ToolCall("old", "writeFile", mapOf("content" to JsonPrimitive(argument)))
        val result = AgentMessage.ToolResultMessage(id = "old", toolName = "writeFile", result = output)
        val messages = listOf(AgentMessage.AssistantMessage(content = "", toolCalls = listOf(call)), result,
            AgentMessage.AssistantMessage(content = "latest"))
        val plan = archive.planner.planTrim(messages, 1, false, "", emptyList(), 1)
        assertTrue(plan.changed)
        assertEquals(setOf(argument, output), archive.contents.values.toSet())
        assertTrue(archive.contents.keys.all { it.startsWith("/home/agent/.aharou/tool-output/") })
        assertEquals(output, (plan.messages[1] as AgentMessage.ToolResultMessage).result)
        assertEquals(argument, (call.arguments.getValue("content") as JsonPrimitive).content)
        assertTrue((plan.messages[0] as AgentMessage.AssistantMessage).toolCalls.single().arguments.getValue("content").toString().contains("/home/agent/.aharou/"))
    }

    @Test fun failedArchiveKeepsOriginalMaterialWithoutClaimingAFileWasSaved() {
        val archive = Archive("/home/agent")
        every { archive.access.writeFile(any(), any(), any(), any()) } throws java.io.IOException("disk full")
        val text = "original-".repeat(2_000)
        val call = ToolCall("old", "writeFile", mapOf("content" to JsonPrimitive(text)))
        val result = AgentMessage.ToolResultMessage(id = "old", toolName = "writeFile", result = text)
        val messages = listOf(AgentMessage.AssistantMessage(content = "", toolCalls = listOf(call)), result,
            AgentMessage.AssistantMessage(content = "latest"))
        val plan = archive.planner.planTrim(messages, 1, false, "", emptyList(), 1)
        assertEquals(text, (plan.messages[1] as AgentMessage.ToolResultMessage).result)
        assertEquals(call, (plan.messages[0] as AgentMessage.AssistantMessage).toolCalls.single())
        assertFalse((plan.messages[1] as AgentMessage.ToolResultMessage).modelResult.orEmpty().contains("offloaded to"))
        assertTrue(archive.contents.isEmpty())
    }

    @Test fun exactRecentIterationCountProtectsItsFirstBoundary() {
        val archive = Archive("/root")
        val messages = (0..3).map { AgentMessage.AssistantMessage(id = "a$it", content = "reply", reasoning = "reason".repeat(1_000)) }
        val plan = archive.planner.planTrim(messages, 1, false, "", emptyList(), 3)
        assertEquals("", (plan.messages.first() as AgentMessage.AssistantMessage).reasoning)
        assertEquals(messages.drop(1), plan.messages.drop(1))
    }

    @Test fun incompleteExchangeAndSignedSnapshotRemainIntact() {
        val archive = Archive("/root")
        val call = ToolCall("call", "writeFile", mapOf("content" to JsonPrimitive("source".repeat(1_000))))
        val signed = AgentMessage.AssistantMessage(id = "signed", content = "", toolCalls = listOf(call),
            reasoning = "reason".repeat(1_000), signature = "signature", thinkingBlocksJson = "snapshot")
        val pending = signed.copy(id = "pending", signature = "", thinkingBlocksJson = "", toolCalls = listOf(call.copy(id = "pending-call")))
        val messages = listOf(signed, AgentMessage.ToolResultMessage(id = "call", toolName = "writeFile", result = "ok"),
            pending, AgentMessage.AssistantMessage(id = "latest", content = "new"))
        val plan = archive.planner.planTrim(messages, 1, true, "", emptyList(), 1)
        assertEquals(signed, plan.messages.first())
        assertEquals(pending, plan.messages[2])
        assertTrue(archive.contents.isEmpty())
    }

    @Test fun archiveCancellationReachesTheCompactionCaller() {
        val archive = Archive("/root")
        val cancellation = CancellationException("cancelled")
        every { archive.access.exists(any()) } throws cancellation
        val result = runCatching { archive.planner.storeOriginalToolOutput(AgentMessage.ToolResultMessage(toolName = "Bash", result = "original")) }
        assertSame(cancellation, result.exceptionOrNull())
    }
}
