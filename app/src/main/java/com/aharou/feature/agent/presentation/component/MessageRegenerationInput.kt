package com.aharou.feature.agent.presentation.component

import android.content.Context
import com.aharou.feature.agent.data.local.entity.AgentMessageEntity
import com.aharou.feature.agent.domain.execution.SessionExecutionRepository
import com.aharou.feature.agent.domain.model.AgentImage
import com.aharou.feature.agent.presentation.AgentAttachment
import com.aharou.feature.agent.presentation.AgentUIMessage
import com.aharou.feature.agent.presentation.MessageRole
import com.aharou.feature.agent.presentation.hasVisibleContent
import com.aharou.feature.workspace.domain.FileAccessProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

internal data class MessageRegenerationInput(
    val text: String,
    val modelRequest: String,
    val attachments: List<AgentAttachment>,
    val images: List<AgentImage>,
)

internal suspend fun regenerationInput(
    context: Context, message: AgentMessageEntity, files: FileAccessProvider, executions: SessionExecutionRepository
): MessageRegenerationInput = withContext(Dispatchers.IO) {
    val attachments = message.toUIMessage().attachments
    val access = if (attachments.any { it.isImage }) files.forExecution(executions.resolve(message.sessionId)).forStrictRead() else null
    val pending = attachments.map { attachment ->
        val restored = if (attachment.isImage) {
            val cached = attachment.localPath.takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.isFile }
            val file = cached ?: requireNotNull(access).copyToLocal(attachment.containerPath.takeIf { it.isNotBlank() }
                ?: throw IOException("Image attachment path is missing: ${attachment.fileName}"))
            if (!file.isFile) throw IOException("Image attachment is unavailable: ${attachment.fileName}")
            attachment.copy(localPath = file.absolutePath)
        } else attachment
        restored.toPendingAttachment()
    }
    MessageRegenerationInput(message.content, appendAttachmentsToRequest(context, message.content, pending), attachments, pending.toAgentImages())
}

internal fun canRegenerateMessage(message: AgentUIMessage, all: List<AgentUIMessage>): Boolean {
    if (message.role != MessageRole.USER && message.role != MessageRole.ASSISTANT) return false
    if (message.isPending || all.none { it.id == message.id }) return false
    if (message.isSystemCardInTurn() || (!message.content.hasVisibleContent() && message.attachments.isEmpty())) return false
    val user = all.lastOrNull { it.role == MessageRole.USER && !it.isSystemCardInTurn() } ?: return false
    return message.id == user.id || (message.role == MessageRole.ASSISTANT && message.timestamp > user.timestamp)
}
