package com.aharou.feature.agent.domain.provider

import com.aharou.feature.settings.domain.model.ModelMetadata
import com.aharou.feature.settings.domain.model.ReasoningConfig
import com.aharou.feature.settings.domain.model.ReasoningDialect
import com.google.gson.JsonObject
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.*
import org.junit.Test

class RequestOutputBudgetTest {
    private fun provider(modelName: String = "gpt-6.2", responses: Boolean = false): AIProvider = mockk<AIProvider>(relaxed = true) {
        every { model } returns modelName
        every { useResponseApi } returns responses
        every { customBody } returns null
        every { reasoningConfig } returns ReasoningConfig()
        every { maxOutputTokens } returns 128_000
    }

    @Test fun chatAndResponsesCarryTheConfiguredOutputLimit() {
        val provider = provider()
        val chat = provider.resolvedRequestBody(emptyMap<String, String>(), null, ReasoningTransport.OPENAI_CHAT).decodeJsonObject()
        assertEquals(128_000, chat["max_completion_tokens"].asInt)
        assertFalse(chat.has("max_tokens"))
        val responses = provider.resolvedRequestBody(emptyMap<String, String>(), null, ReasoningTransport.OPENAI_RESPONSES).decodeJsonObject()
        assertEquals(128_000, responses["max_output_tokens"].asInt)
    }

    @Test fun inputCeilingCountsTheActualOutputReserve() {
        val provider = provider()
        assertEquals(922_000, provider.inputBudget(ModelMetadata("gpt-6.2", contextTokens = 1_050_000,
            inputTokens = 922_000, outputTokens = 128_000), null))
        assertEquals(872_000, provider.inputBudget(ModelMetadata("gpt-6.2", contextTokens = 1_000_000,
            inputTokens = 922_000, outputTokens = 128_000), null))
    }

    @Test fun fixedChatOutputOverrideWinsWithoutSendingBothFields() {
        val provider = provider()
        every { provider.customBody } returns JsonObject().apply { addProperty("max_tokens", 2_000) }
        val body = provider.resolvedRequestBody(emptyMap<String, String>(), null, ReasoningTransport.OPENAI_CHAT).decodeJsonObject()
        assertFalse(body.has("max_completion_tokens"))
        assertEquals(2_000, body["max_tokens"].asInt)
        assertEquals(14_000, provider.inputBudget(ModelMetadata("main", contextTokens = 16_000), null))
    }

    @Test fun fixedResponsesOverrideParticipatesInBudget() {
        val provider = provider(responses = true)
        every { provider.customBody } returns JsonObject().apply { addProperty("max_output_tokens", 6_000) }
        assertEquals(10_000, provider.inputBudget(ModelMetadata("main", contextTokens = 16_000), null))
    }

    @Test fun anthropicThinkingExpansionUsesTheSameResolvedLimit() {
        val provider = mockk<AnthropicAdapter>(relaxed = true)
        every { provider.model } returns "claude-sonnet-4"
        every { provider.maxOutputTokens } returns 4_096
        every { provider.customBody } returns null
        every { provider.reasoningConfig } returns ReasoningConfig(dialect = ReasoningDialect.ANTHROPIC_BUDGET)
        val body = provider.resolvedRequestBody(emptyMap<String, String>(), "high", ReasoningTransport.ANTHROPIC).decodeJsonObject()
        assertEquals(12_288, body["max_tokens"].asInt)
        assertEquals(32_000 - 12_288, provider.inputBudget(ModelMetadata("main", contextTokens = 32_000), "high"))
    }

    @Test fun oversizedOutputLeavesNoInputRoom() {
        assertEquals(0, provider().inputBudget(ModelMetadata("main", contextTokens = 16_000), null))
    }
}
