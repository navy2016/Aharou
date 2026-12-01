package com.aharou.feature.agent.domain.workflow

import com.aharou.feature.agent.domain.model.AgentMessage
import com.aharou.feature.agent.domain.model.id
import com.aharou.feature.agent.domain.provider.AIProvider
import java.security.MessageDigest

internal class CompactionCooldown(private val now: () -> Long) {
    private data class Failure(val at: Long, val ttl: Long)
    private val failures = LinkedHashMap<String, Failure>()

    @Synchronized fun contains(key: String): Boolean {
        val failure = failures[key] ?: return false
        if (now() - failure.at < failure.ttl) return true
        failures.remove(key)
        return false
    }

    @Synchronized fun record(key: String, deterministic: Boolean) {
        failures[key] = Failure(now(), if (deterministic) ContextCompactor.FAILED_MATERIAL_TTL_MS else ContextCompactor.TRANSIENT_MATERIAL_TTL_MS)
        if (failures.size > 64) failures.remove(failures.keys.first())
    }

    companion object {
        fun fingerprint(sessionId: String?, provider: AIProvider, head: List<AgentMessage>, request: CompactionRequest,
            summaryMetadata: com.aharou.feature.settings.domain.model.ModelMetadata? = null): String {
            val digest = MessageDigest.getInstance("SHA-256")
            fun add(value: String) {
                val bytes = value.toByteArray(Charsets.UTF_8)
                digest.update(bytes.size.toString().toByteArray(Charsets.UTF_8))
                digest.update(0.toByte())
                digest.update(bytes)
            }
            listOf(sessionId.orEmpty(), provider.providerId, provider.model, provider.baseUrl,
                provider.useResponseApi.toString(), provider.useFullUrl.toString(), provider.maxOutputTokens.toString(),
                provider.customBody.toString(), provider.reasoningConfig.toString(), provider.maxNetworkRetries.toString(),
                provider.autoRetryOptions.toString(), provider.serviceTier.orEmpty(),
                request.provider.providerId, request.provider.model, request.inputBudget.toString(),
                request.systemPrompt, request.configurationKey, summaryMetadata?.contextTokens.toString(),
                summaryMetadata?.inputTokens.toString(), summaryMetadata?.outputTokens.toString()).forEach(::add)
            // 凭据只参与内存指纹；不输出值或指纹，修正鉴权配置后立即允许重试。
            add(provider.apiKey)
            provider.customHeaders.toSortedMap().forEach { (name, value) -> add(name); add(value) }
            request.tools.forEach { add(it.name); add(it.description); add(it.toJsonSchema().toString()) }
            head.forEach { add(it.id); add(CompactionText.project(it)) }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
