package com.aharou.feature.workspace.domain

import com.aharou.feature.agent.domain.container.ExecutionSshConnections
import com.aharou.feature.agent.domain.container.RemoteConnectionConfig
import com.aharou.feature.agent.domain.container.RemoteSshConnection
import com.aharou.feature.agent.domain.container.SftpConnectionSnapshot
import com.aharou.feature.agent.domain.execution.ExecutionBinding
import com.aharou.feature.agent.domain.execution.executionIdentity
import com.aharou.feature.workspace.data.repository.WorkspaceRepository
import com.aharou.feature.workspace.domain.remote.RemoteAuth
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import net.schmizz.sshj.sftp.RemoteFile
import net.schmizz.sshj.sftp.SFTPClient
import org.junit.Assert.*
import org.junit.Test

class ExecutionSftpFileAccessTest {
    private val first = RemoteConnectionConfig("first.invalid", username = "user", auth = RemoteAuth.Password("fixture"), remoteWorkspacePath = "/srv")
    private val second = first.copy(host = "second.invalid")
    private val binding = ExecutionBinding("execution", "/project", "/same/tree", "first", "REMOTE_SSH", first.executionIdentity())

    private fun target(config: RemoteConnectionConfig, client: SFTPClient): RemoteSshConnection {
        val connection = mockk<RemoteSshConnection>(relaxed = true)
        every { connection.config } returns config
        every { connection.remoteHome } returns "/home/user"
        every { connection.fileAccessSnapshot } returns SftpConnectionSnapshot(config, "/home/user")
        every { connection.isConnected() } returns true
        coEvery { connection.connect(config) } returns Unit
        coEvery { connection.sftp() } returns client
        coEvery { connection.withSftpOperation<Any?>(any(), any()) } coAnswers { secondArg<suspend () -> Any?>().invoke() }
        return connection
    }

    @Test fun executionFilesKeepTheirOwnServerWhenTheSelectedConnectionChanges() = runTest {
        val a = mockk<SFTPClient>(relaxed = true)
        val b = mockk<SFTPClient>(relaxed = true)
        val targets = listOf(target(first, a), target(second, b))
        var created = 0
        val pool = ExecutionSshConnections({ targets[created++] }, { if (it == "first") first else second }, backgroundScope,
            cleanupDispatcher = StandardTestDispatcher(testScheduler))
        val selected = mockk<RemoteSshConnection>(relaxed = true)
        every { selected.config } returns second
        val access = RemoteSftpFileAccess(selected, mockk<WorkspaceRepository>(), pool)
        access.forExecution(binding).exists("~/workspace/file")
        access.forExecution(binding.copy(id = "other", profileId = "second", sshIdentity = second.executionIdentity())).exists("~/workspace/file")
        verify(exactly = 1) { a.statExistence("/same/tree/file") }
        verify(exactly = 1) { b.statExistence("/same/tree/file") }
        coVerify(exactly = 0) { selected.sftp() }
        assertEquals(0, pool.activeUses.value)
    }

    @Test fun failedWriteIsNotReplayedAndInvalidatesOnlyItsOwnSftp() = runTest {
        val sftp = mockk<SFTPClient>(relaxed = true)
        val target = target(first, sftp)
        every { sftp.statExistence(any()) } returns null
        every { sftp.open(any<String>(), any()) } throws java.io.IOException("transport failed")
        val pool = ExecutionSshConnections({ target }, { first }, backgroundScope, cleanupDispatcher = StandardTestDispatcher(testScheduler))
        val selected = mockk<RemoteSshConnection>(relaxed = true)
        val access = RemoteSftpFileAccess(selected, mockk(), pool).forExecution(binding)
        assertTrue(runCatching { access.writeFile("~/workspace/file", "content") }.isFailure)
        verify(exactly = 1) { sftp.open(any<String>(), any()) }
        coVerify(exactly = 1) { target.invalidateSftp() }
        coVerify(exactly = 0) { selected.invalidateSftp() }
        assertEquals(0, pool.activeUses.value)
    }

    @Test fun abandoningLineIterationDoesNotHoldAConnectionOrOpenFile() = runTest {
        val sftp = mockk<SFTPClient>(relaxed = true)
        val target = target(first, sftp)
        val file = mockk<RemoteFile>(relaxed = true)
        val bytes = "first\nsecond\n".toByteArray()
        every { sftp.open("/same/tree/file") } returns file
        every { file.read(any(), any(), any(), any()) } answers {
            val offset = firstArg<Long>().toInt()
            val count = minOf(arg<Int>(3), bytes.size - offset)
            if (count <= 0) -1 else { bytes.copyInto(secondArg(), thirdArg(), offset, offset + count); count }
        }
        val pool = ExecutionSshConnections({ target }, { first }, backgroundScope, cleanupDispatcher = StandardTestDispatcher(testScheduler))
        val access = RemoteSftpFileAccess(mockk(relaxed = true), mockk(), pool).forExecution(binding)
        assertEquals(listOf("first"), access.readLines("~/workspace/file").take(1).toList())
        assertEquals(0, pool.activeUses.value)
        verify(atLeast = 1) { file.close() }
    }

    @Test fun interruptedLineStreamDoesNotResumeAgainstOrInvalidateAReplacementChannel() = runTest {
        val original = mockk<SFTPClient>(relaxed = true)
        val replacement = mockk<SFTPClient>(relaxed = true)
        val target = target(first, original)
        val file = mockk<RemoteFile>(relaxed = true)
        val bytes = ("x\n".repeat(10_000)).toByteArray()
        every { original.open("/same/tree/file") } returns file
        every { file.read(any(), any(), any(), any()) } answers {
            val offset = firstArg<Long>().toInt()
            val count = minOf(arg<Int>(3), bytes.size - offset)
            if (count <= 0) -1 else { bytes.copyInto(secondArg(), thirdArg(), offset, offset + count); count }
        }
        val pool = ExecutionSshConnections({ target }, { first }, backgroundScope, cleanupDispatcher = StandardTestDispatcher(testScheduler))
        val access = RemoteSftpFileAccess(mockk(relaxed = true), mockk(), pool).forExecution(binding)
        val lines = access.readLines("~/workspace/file").iterator()
        assertEquals("x", lines.next())
        coEvery { target.sftp() } returns replacement
        assertTrue(runCatching { while (lines.hasNext()) lines.next() }.isFailure)
        verify(exactly = 0) { replacement.open(any<String>()) }
        coVerify(exactly = 0) { target.invalidateSftp() }
        assertEquals(0, pool.activeUses.value)
    }

    @Test fun changedHomeIsRejectedBeforeUsingOldExpandedPaths() = runTest {
        val sftp = mockk<SFTPClient>(relaxed = true)
        val target = target(first, sftp)
        val pool = ExecutionSshConnections({ target }, { first }, backgroundScope, cleanupDispatcher = StandardTestDispatcher(testScheduler))
        val access = RemoteSftpFileAccess(mockk(relaxed = true), mockk(), pool).forExecution(binding)
        access.exists("~/one")
        every { target.fileAccessSnapshot } returns SftpConnectionSnapshot(first, "/new/home")
        assertTrue(runCatching { access.exists("~/two") }.isFailure)
        verify(exactly = 0) { sftp.statExistence("/home/user/two") }
        assertEquals(0, pool.activeUses.value)
    }

    @Test fun changedIdentityCannotUseThePreviouslyBoundFileAccessor() = runTest {
        val sftp = mockk<SFTPClient>(relaxed = true)
        val target = target(first, sftp)
        var config = first
        val pool = ExecutionSshConnections({ target }, { config }, backgroundScope, cleanupDispatcher = StandardTestDispatcher(testScheduler))
        val access = RemoteSftpFileAccess(mockk(relaxed = true), mockk(), pool).forExecution(binding)
        config = second
        assertTrue(runCatching { access.exists("~/workspace/file") }.isFailure)
        coVerify(exactly = 0) { target.connect(any()) }
        assertEquals(0, pool.activeUses.value)
    }
}
