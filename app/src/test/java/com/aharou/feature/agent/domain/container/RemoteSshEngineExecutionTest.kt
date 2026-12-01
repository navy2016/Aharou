package com.aharou.feature.agent.domain.container

import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.domain.execution.ExecutionBinding
import com.aharou.feature.settings.data.repository.ExecutionMode
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import net.schmizz.sshj.connection.channel.direct.Session
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class RemoteSshEngineExecutionTest {
    private val selected = mockk<RemoteSshConnection>(relaxed = true)
    private val target = mockk<RemoteSshConnection>(relaxed = true)
    private val pool = mockk<ExecutionSshConnections>()
    private val lease = mockk<ExecutionSshConnections.Lease>(relaxed = true)
    private val profiles = mockk<ContainerProfileResolver>()
    private val resolver = mockk<ActiveRemoteConnectionResolver>()
    private val bootstrap = mockk<RemoteBootstrapSync>(relaxed = true)
    private val binding = ExecutionBinding("execution", "/project", "/trees/actual", "ssh", "REMOTE_SSH", "target")
    private val engine = RemoteSshEngine(selected, pool, profiles, resolver, bootstrap, mockk(relaxed = true), mockk(relaxed = true))

    @Before fun setUp() {
        mockkObject(FileLogger)
        every { FileLogger.d(any(), any()) } returns Unit
        every { FileLogger.v(any(), any()) } returns Unit
        every { FileLogger.w(any(), any(), any()) } returns Unit
        every { FileLogger.e(any(), any(), any()) } returns Unit
        every { profiles.forExecution(binding) } returns ContainerProfile.BUILTIN_ALPINE.copy(mode = ExecutionMode.REMOTE_SSH)
        every { lease.connection } returns target
        every { target.config } returns null
        coEvery { pool.acquire(binding) } returns lease
    }

    @After fun tearDown() { unmockkObject(FileLogger) }

    private fun command(status: Int?): Session.Command = mockk<Session.Command>(relaxed = true).also {
        every { it.inputStream } returns "output\n".byteInputStream()
        every { it.errorStream } returns byteArrayOf().inputStream()
        every { it.exitStatus } returns status
        coEvery { target.startBoundExecSession(any(), "target") } returns it
    }

    @Test fun commandAndBootstrapUseHeldTargetWithoutChangingSelectedConnection() = runTest {
        val command = command(0)
        val result = engine.runCommandSyncWithExit("pwd", "/wrong/current", 1000, binding)
        assertEquals(0, result.exitCode)
        assertTrue(result.output.contains("output"))
        coVerify(exactly = 1) { target.startBoundExecSession(match { it.contains("cd '/trees/actual'") }, "target") }
        coVerify(exactly = 1) { bootstrap.syncIfNeeded(target) }
        coVerify(exactly = 1) { bootstrap.pullShared(target) }
        coVerify(exactly = 0) { selected.connect(any()) }
        coVerify(exactly = 0) { selected.startBoundExecSession(any(), any()) }
        coVerify(exactly = 1) { lease.release() }
        verify(atLeast = 1) { command.close() }
    }

    @Test fun commandLaunchFailureReleasesLeaseAndDoesNotRetry() = runTest {
        coEvery { target.startBoundExecSession(any(), any()) } throws java.io.IOException("channel failed")
        assertTrue(runCatching { engine.runCommandSyncWithExit("write-once", null, 1000, binding) }.isFailure)
        coVerify(exactly = 1) { target.startBoundExecSession(any(), any()) }
        coVerify(exactly = 1) { lease.release() }
    }

    @Test fun bootstrapCancellationReleasesLeaseBeforeAnyCommandIsStarted() = runTest {
        val cancellation = CancellationException("cancel bootstrap")
        coEvery { bootstrap.syncIfNeeded(target) } throws cancellation
        val actual = requireNotNull(runCatching { engine.runCommandSync("write-once", null, 1000, binding) }.exceptionOrNull())
        assertEquals(cancellation.javaClass, actual.javaClass)
        assertEquals(cancellation.message, actual.message)
        assertTrue(generateSequence(actual) { it.cause }.any { it === cancellation })
        coVerify(exactly = 1) { lease.release() }
        coVerify(exactly = 0) { target.startBoundExecSession(any(), any()) }
    }

    @Test fun cancellationWhileOutputIsBlockedClosesChannelAndReleasesLease() = runTest {
        val entered = java.util.concurrent.CountDownLatch(1)
        val closed = java.util.concurrent.CountDownLatch(1)
        val session = mockk<Session.Command>(relaxed = true)
        every { session.isOpen } returns true
        every { session.inputStream } returns object : java.io.InputStream() {
            override fun read(): Int {
                entered.countDown()
                check(closed.await(5, java.util.concurrent.TimeUnit.SECONDS))
                return -1
            }
        }
        every { session.errorStream } returns byteArrayOf().inputStream()
        every { session.close() } answers { closed.countDown() }
        coEvery { target.startBoundExecSession(any(), any()) } returns session
        val running = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.currentCoroutineContext()).async(kotlinx.coroutines.Dispatchers.Default) {
            engine.runCommandSyncWithExit("blocked", null, 30_000, binding)
        }
        assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
        running.cancelAndJoin()
        assertEquals(0L, closed.count)
        coVerify(exactly = 1) { target.startBoundExecSession(any(), any()) }
        coVerify(exactly = 1) { lease.release() }
    }

    @Test fun streamedMissingExitStatusIsNotConvertedToSuccess() = runTest {
        command(null)
        val events = engine.runCommandStream("work", null, 1000, binding).toList()
        assertEquals(null, events.filterIsInstance<CommandEvent.Exit>().single().code)
        coVerify(exactly = 1) { lease.release() }
    }
}
