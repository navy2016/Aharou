package com.aharou.feature.agent.domain.workflow

import com.aharou.core.privacy.OutboundMasker
import com.aharou.feature.agent.domain.model.AgentImage
import com.aharou.feature.agent.domain.model.AgentMessage
import com.aharou.feature.agent.domain.privacy.maskIfNeeded
import com.aharou.feature.agent.domain.tool.foldStoredToolResults

/** 每次请求捕获模型能力、裁剪配置及 OCR 结果，估算与发送共同使用这份投影。 */
class ContextRequestProjection(
    private val supportsVision: Boolean,
    private val rounds: Int = 0,
    val masker: OutboundMasker? = null,
    private val imageText: Map<AgentImage, String> = emptyMap(),
) {
    fun project(messages: List<AgentMessage>): List<AgentMessage> {
        val recent = keepNewestImages(messages.trimToRecentRounds(rounds))
        val images = if (supportsVision) recent else recent.map { message ->
            fun text(original: String, images: List<AgentImage>): String {
                val ocr = images.mapIndexedNotNull { index, image ->
                    imageText[image]?.takeIf { it.isNotBlank() }?.let { "[Image ${index + 1} text]\n$it" }
                }.joinToString("\n\n").ifBlank { "[Images omitted: this model does not support image input]" }
                return if (original.isBlank()) ocr else "$original\n\n$ocr"
            }
            when (message) {
                is AgentMessage.UserMessage -> if (message.images.isEmpty()) message
                    else message.copy(images = emptyList(), content = text(message.content, message.images))
                is AgentMessage.AssistantMessage -> if (message.images.isEmpty()) message
                    else message.copy(images = emptyList(), content = text(message.content, message.images))
                is AgentMessage.ToolResultMessage -> if (message.images.isEmpty()) message
                    else message.copy(images = emptyList(), modelResult = text(message.modelResult ?: message.result, message.images))
            }
        }
        return foldStoredToolResults(images).maskIfNeeded(masker)
    }

    companion object {
        suspend fun create(
            messages: List<AgentMessage>, supportsVision: Boolean, rounds: Int,
            masker: OutboundMasker?, ocrEnabled: Boolean, recognize: suspend (AgentImage) -> String?,
        ): ContextRequestProjection {
            val text = linkedMapOf<AgentImage, String>()
            if (!supportsVision && ocrEnabled) {
                keepNewestImages(messages.trimToRecentRounds(rounds)).forEach { message ->
                    val images = when (message) {
                        is AgentMessage.UserMessage -> message.images
                        is AgentMessage.AssistantMessage -> message.images
                        is AgentMessage.ToolResultMessage -> message.images
                    }
                    for (image in images) if (image !in text) text[image] = recognize(image).orEmpty()
                }
            }
            return ContextRequestProjection(supportsVision, rounds, masker, text)
        }
    }
}
