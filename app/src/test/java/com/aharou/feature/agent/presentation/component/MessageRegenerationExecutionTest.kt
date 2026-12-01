package com.aharou.feature.agent.presentation.component

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.aharou.feature.agent.data.local.entity.AgentMessageEntity
import com.aharou.feature.agent.domain.execution.ExecutionBinding
import com.aharou.feature.agent.domain.execution.SessionExecutionRepository
import com.aharou.feature.agent.presentation.AgentAttachment
import com.aharou.feature.workspace.domain.FileAccessProvider
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(application = Application::class)
class MessageRegenerationExecutionTest {
    @get:Rule val temporary = TemporaryFolder()
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val executions = mockk<SessionExecutionRepository>()
    private val files = mockk<FileAccessProvider>()
    private val child = mockk<FileAccessProvider>()

    init { every { child.forStrictRead() } returns child }
    private val binding = ExecutionBinding("child", "/project", "/trees/child", "builtin-alpine", "LOCAL_PROOT", isolation = "worktree")
    private val path = "~/workspace/same.png"
    private val attachment = AgentAttachment("same.png", path, "", "image/png", 1, true)

    private fun message(attachment: AgentAttachment) = AgentMessageEntity("message", "child-session", "USER", "look", 1,
        attachmentsJson = Json.encodeToString(listOf(attachment)))

    @Test fun missingImageCacheIsReloadedFromTheOriginalWorktree() = runTest {
        val childImage = temporary.newFile("child.png").apply { writeText("child-bytes") }
        val parentImage = temporary.newFile("parent.png").apply { writeText("parent-bytes") }
        coEvery { executions.resolve("child-session", any()) } returns binding
        every { files.forExecution(binding, any()) } returns child
        every { files.copyToLocal(path) } returns parentImage
        every { child.copyToLocal(path) } returns childImage
        val restored = regenerationInput(context, message(attachment), files, executions)
        assertArrayEquals(childImage.readBytes(), java.util.Base64.getDecoder().decode(restored.images.single().base64Data))
        assertEquals(listOf(attachment), restored.attachments)
        verify(exactly = 0) { files.forWorkspace(any()) }
        verify(exactly = 0) { files.copyToLocal(any()) }
        assertEquals("parent-bytes", parentImage.readText())
    }

    @Test fun remoteImageReusesItsBoundBackendAfterLocalWorkspaceSelection() = runTest {
        val remote = binding.copy(mode = "REMOTE_SSH", profileId = "ssh", sshIdentity = "server", executionRoot = "/srv/trees/child")
        val image = temporary.newFile("remote.png").apply { writeText("remote-bytes") }
        coEvery { executions.resolve("child-session", any()) } returns remote
        every { files.forExecution(remote, any()) } returns child
        every { child.copyToLocal(path) } returns image
        val restored = regenerationInput(context, message(attachment), files, executions)
        assertArrayEquals(image.readBytes(), java.util.Base64.getDecoder().decode(restored.images.single().base64Data))
        verify(exactly = 0) { files.forWorkspace(any()) }
    }

    @Test fun unavailableExecutionCannotReloadImageFromAnotherWorkspace() = runTest {
        val failure = java.io.IOException("Execution workspace unavailable")
        coEvery { executions.resolve("child-session", any()) } throws failure
        val actual = requireNotNull(runCatching { regenerationInput(context, message(attachment), files, executions) }.exceptionOrNull())
        assertEquals(failure.javaClass, actual.javaClass)
        assertEquals(failure.message, actual.message)
        assertTrue(generateSequence(actual) { it.cause }.any { it === failure })
        verify(exactly = 0) { files.forWorkspace(any()) }
        verify(exactly = 0) { files.copyToLocal(any()) }
    }

    @Test fun lostRemoteImageIsReportedInsteadOfReadingTheSelectedWorkspace() = runTest {
        coEvery { executions.resolve("child-session", any()) } returns binding
        val safe = com.aharou.feature.workspace.domain.SafeFileAccessProvider(child)
        every { files.forExecution(binding, any()) } returns safe
        val failure = java.io.IOException("Remote image is unavailable")
        every { child.copyToLocal(path) } throws failure
        val actual = requireNotNull(runCatching { regenerationInput(context, message(attachment), files, executions) }.exceptionOrNull())
        assertEquals(failure.javaClass, actual.javaClass)
        assertEquals(failure.message, actual.message)
        assertTrue(generateSequence(actual) { it.cause }.any { it === failure })
        verify(exactly = 0) { files.copyToLocal(any()) }
    }

    @Test fun imageReloadCancellationIsPropagated() = runTest {
        coEvery { executions.resolve("child-session", any()) } returns binding
        every { files.forExecution(binding, any()) } returns child
        val cancellation = kotlinx.coroutines.CancellationException("cancelled during image reload")
        every { child.copyToLocal(path) } throws cancellation
        val actual = requireNotNull(runCatching { regenerationInput(context, message(attachment), files, executions) }.exceptionOrNull())
        assertEquals(cancellation.javaClass, actual.javaClass)
        assertEquals(cancellation.message, actual.message)
        assertTrue(generateSequence(actual) { it.cause }.any { it === cancellation })
    }

    @Test fun textOnlyRegenerationDoesNotRequireFileAccess() = runTest {
        val message = message(attachment).copy(attachmentsJson = null)
        val restored = regenerationInput(context, message, files, executions)
        assertEquals("look", restored.modelRequest)
        assertTrue(restored.images.isEmpty())
        coVerify(exactly = 0) { executions.resolve(any(), any()) }
    }
}
