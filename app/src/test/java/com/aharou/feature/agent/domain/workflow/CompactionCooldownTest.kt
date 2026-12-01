package com.aharou.feature.agent.domain.workflow

import com.aharou.feature.agent.domain.model.AgentMessage
import com.aharou.feature.agent.domain.provider.AIProvider
import com.aharou.feature.settings.domain.model.ReasoningConfig
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.*
import org.junit.Test

class CompactionCooldownTest {
    private val provider = mockk<AIProvider>(relaxed = true) {
        every { providerId } returns "provider"
        every { model } returns "summary"
        every { customBody } returns null
        every { reasoningConfig } returns ReasoningConfig()
    }
    private val request = CompactionRequest(provider, 16_000, "system", emptyList(), ContextRequestProjection(true))
    private val head = listOf(AgentMessage.UserMessage(id = "source", content = "original"))
    private fun key(request: CompactionRequest = this.request, head: List<AgentMessage> = this.head) =
        CompactionCooldown.fingerprint("session", provider, head, request)

    @Test fun modelBudgetAndSettingsChangesDoNotReuseFailure() {
        val original = key()
        assertNotEquals(original, key(request.copy(inputBudget = 32_000)))
        assertNotEquals(original, key(request.copy(configurationKey = "600000")))
        assertNotEquals(original, key(request.copy(systemPrompt = "changed")))
        every { provider.model } returns "new-model"
        assertNotEquals(original, key())
    }

    @Test fun changedSourceOrCredentialsCanRetry() {
        val original = key()
        assertNotEquals(original, key(head = listOf(AgentMessage.UserMessage(id = "source", content = "edited"))))
        every { provider.apiKey } returns "test-credential-change"
        assertNotEquals(original, key())
    }

    @Test fun transientAndCapacityFailuresExpireIndependently() {
        var now = 0L
        val cooldown = CompactionCooldown { now }
        cooldown.record("transient", false)
        cooldown.record("capacity", true)
        assertTrue(cooldown.contains("transient"))
        now = 5_000
        assertFalse(cooldown.contains("transient"))
        assertTrue(cooldown.contains("capacity"))
        now = 60_000
        assertFalse(cooldown.contains("capacity"))
    }
}
