package com.aharou.feature.agent.domain.provider

import com.aharou.feature.agent.domain.model.ReasoningEffort
import com.aharou.feature.settings.data.local.mergeCustomRequestBody
import com.aharou.feature.settings.domain.model.ModelContextPolicy
import com.aharou.feature.settings.domain.model.ModelMetadata
import com.aharou.feature.settings.domain.model.ProviderType
import com.google.gson.JsonObject

internal const val DEFAULT_ANTHROPIC_OUTPUT_TOKENS = 16_384

internal fun AIProvider.providerType(): ProviderType = when (this) {
    is AnthropicAdapter -> ProviderType.ANTHROPIC
    is GeminiAdapter -> ProviderType.GEMINI
    else -> ProviderType.OPENAI
}

internal fun AIProvider.requestTransport(): ReasoningTransport =
    reasoningTransport(providerType(), useResponseApi, model, if (useFullUrl) baseUrl else "")

internal fun outputLimitParameters(model: String, transport: ReasoningTransport, limit: Int?): JsonObject = JsonObject().apply {
    if (limit == null || limit <= 0) return@apply
    when (transport) {
        ReasoningTransport.OPENAI_CHAT -> {
            val name = model.substringAfterLast('/').lowercase()
            val reasoningModel = Regex("^(o[0-9]+|gpt-(?:[5-9]|[1-9][0-9]+))(?:[.\\-]|$)").containsMatchIn(name)
            addProperty(if (reasoningModel) "max_completion_tokens" else "max_tokens", limit)
        }
        ReasoningTransport.OPENAI_RESPONSES -> addProperty("max_output_tokens", limit)
        ReasoningTransport.ANTHROPIC -> addProperty("max_tokens", limit)
        ReasoningTransport.GEMINI_CONTENT -> add("generationConfig", JsonObject().apply { addProperty("maxOutputTokens", limit) })
        ReasoningTransport.GEMINI_INTERACTIONS -> add("generation_config", JsonObject().apply { addProperty("max_output_tokens", limit) })
    }
}

internal fun AIProvider.resolvedParameters(base: JsonObject, reasoningEffort: String?, transport: ReasoningTransport): JsonObject {
    val effort = ReasoningEffort.entries.firstOrNull { it.apiValue == reasoningEffort } ?: ReasoningEffort.DEFAULT
    val outputLimit = if (transport == ReasoningTransport.ANTHROPIC)
        maxOutputTokens?.takeIf { it > 0 } ?: DEFAULT_ANTHROPIC_OUTPUT_TOKENS else maxOutputTokens
    val limited = mergeCustomRequestBody(base, outputLimitParameters(model, transport, outputLimit))
    val generated = ReasoningRequestResolver.apply(limited,
        ReasoningRequestResolver.resolve(model, baseUrl, transport, effort, reasoningConfig), transport)
    // 两个 Chat 输出字段互斥；固定 JSON 显式选了一种时，不同时发送自动生成的另一种。
    if (transport == ReasoningTransport.OPENAI_CHAT) {
        if (customBody?.has("max_tokens") == true) generated.remove("max_completion_tokens")
        if (customBody?.has("max_completion_tokens") == true) generated.remove("max_tokens")
    }
    // 固定 JSON 仍最后覆盖；预算读取同一合并结果，不反向修改用户的请求设置。
    return customBody?.let { mergeCustomRequestBody(generated, it) } ?: generated
}

internal fun AIProvider.inputBudget(metadata: ModelMetadata, reasoningEffort: String?): Int {
    val transport = requestTransport()
    val body = resolvedParameters(JsonObject(), reasoningEffort, transport)
    val output = when (transport) {
        ReasoningTransport.OPENAI_CHAT -> listOf(body.get("max_completion_tokens"), body.get("max_tokens"))
        ReasoningTransport.OPENAI_RESPONSES -> listOf(body.get("max_output_tokens"))
        ReasoningTransport.ANTHROPIC -> listOf(body.get("max_tokens"))
        ReasoningTransport.GEMINI_CONTENT -> listOf(body.get("generationConfig")?.takeIf { it.isJsonObject }?.asJsonObject?.get("maxOutputTokens"))
        ReasoningTransport.GEMINI_INTERACTIONS -> listOf(body.get("generation_config")?.takeIf { it.isJsonObject }?.asJsonObject?.get("max_output_tokens"))
    }.mapNotNull { value ->
        value?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }
            ?.let { runCatching { it.asBigDecimal.longValueExact() }.getOrNull() }?.takeIf { it > 0 }
    }.maxOrNull() ?: ModelContextPolicy.outputReserveTokens(metadata).toLong()
    val context = metadata.contextTokens.takeIf { it > 0 } ?: ModelContextPolicy.DEFAULT_CONTEXT_TOKENS
    val shared = (context.toLong() - output).coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
    return metadata.inputTokens?.takeIf { it > 0 }?.coerceAtMost(shared) ?: shared
}
