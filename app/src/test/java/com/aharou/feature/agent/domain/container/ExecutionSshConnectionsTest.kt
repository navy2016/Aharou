package com.aharou.feature.agent.domain.container

import com.aharou.feature.agent.domain.execution.ExecutionBinding
import com.aharou.feature.agent.domain.execution.executionIdentity
import com.aharou.feature.workspace.domain.remote.RemoteAuth
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ExecutionSshConnectionsTest {
    private val config = RemoteConnectionConfig("first.invalid", username = "user", auth = RemoteAuth.Password("fixture"), remoteWorkspacePath = "/srv/projects")
    private var resolved: RemoteConnectionConfig? = config
    private val binding = ExecutionBinding("execution", "/project", "/srv/tree", "profile", "REMOTE_SSH", config.executionIdentity())
    private val created = mutableListOf<RemoteSshConnection>()

    private fun connection(): RemoteSshConnection {
        val connection = mockk<RemoteSshConnection>(relaxed = true)
        var connected = false
        coEvery { connection.connect(any()) } answers { connected = true }
        every { connection.isConnected() } answers { connected }
        coEvery { connection.disconnect() } answers { connected = false }
        created += connection
        return connection
    }

    private fun TestScope.pool(factory: () -> RemoteSshConnection = ::connection) = ExecutionSshConnections(
        factory, { resolved }, backgroundScope, idleMillis = 1000, cleanupDispatcher = StandardTestDispatcher(testScheduler))

    @Test fun sameTargetSharesTransportUntilBothUsersRelease() = runTest {
        val pool = pool()
        val first = pool.acquire(binding)
        val second = pool.acquire(binding)
        assertSame(first.connection, second.connection)
        assertEquals(first.generation, second.generation)
        coVerify(exactly = 1) { created.single().connect(config) }
        first.release()
        advanceTimeBy(2000); runCurrent()
        coVerify(exactly = 0) { second.connection.disconnect() }
        assertEquals(1, pool.activeUses.value)
        second.release()
        advanceTimeBy(1001); runCurrent()
        coVerify(exactly = 1) { second.connection.disconnect() }
        assertEquals(0, pool.activeUses.value)
    }

    @Test fun independentTargetDoesNotWaitForAnotherTargetsAuthentication() = runTest {
        val blocked = connection()
        val other = connection()
        val release = CompletableDeferred<Unit>()
        coEvery { blocked.connect(config) } coAnswers { release.await() }
        var next = 0
        val pool = pool { if (next++ == 0) blocked else other }
        val first = async(start = CoroutineStart.UNDISPATCHED) { pool.acquire(config) }
        val secondConfig = config.copy(host = "second.invalid")
        val second = pool.acquire(secondConfig)
        assertFalse(first.isCompleted)
        assertSame(other, second.connection)
        release.complete(Unit)
        first.await().release(); second.release()
    }

    @Test fun configurationChangeCreatesNewGenerationWithoutClosingInFlightOldOne() = runTest {
        val pool = pool()
        val old = pool.acquire(binding)
        resolved = config.copy(auth = RemoteAuth.Password("updated"))
        val replacement = pool.acquire(binding)
        assertNotSame(old.connection, replacement.connection)
        assertTrue(replacement.generation > old.generation)
        coVerify(exactly = 0) { old.connection.disconnect() }
        old.release()
        coVerify(exactly = 1) { old.connection.disconnect() }
        coVerify(exactly = 0) { replacement.connection.disconnect() }
        assertEquals(1, pool.activeUses.value)
        replacement.release()
    }

    @Test fun disconnectedGenerationIsNotReconnectedWhileAnotherUserStillOwnsIt() = runTest {
        val pool = pool()
        val old = pool.acquire(binding)
        every { old.connection.isConnected() } returns false
        val next = pool.acquire(binding)
        assertNotSame(old.connection, next.connection)
        coVerify(exactly = 1) { old.connection.connect(config) }
        old.release()
        coVerify(exactly = 0) { next.connection.disconnect() }
        next.release()
    }

    @Test fun staleIdleTimerCannotCloseAReacquiredConnection() = runTest {
        val pool = pool()
        val first = pool.acquire(binding)
        first.release()
        advanceTimeBy(500)
        val next = pool.acquire(binding)
        advanceTimeBy(1000); runCurrent()
        assertSame(first.connection, next.connection)
        coVerify(exactly = 0) { next.connection.disconnect() }
        next.release()
        advanceTimeBy(1001); runCurrent()
        coVerify(exactly = 1) { next.connection.disconnect() }
    }

    @Test fun duplicateReleaseCannotConsumeAnotherUsersReference() = runTest {
        val pool = pool()
        val first = pool.acquire(binding)
        val second = pool.acquire(binding)
        first.release(); first.release()
        assertEquals(1, pool.activeUses.value)
        advanceTimeBy(2000); runCurrent()
        coVerify(exactly = 0) { second.connection.disconnect() }
        second.release()
    }

    @Test fun cancellationDuringConnectionReleasesAndClosesTheFailedGeneration() = runTest {
        val target = connection()
        coEvery { target.connect(any()) } coAnswers { awaitCancellation() }
        val pool = pool { target }
        val pending = async(start = CoroutineStart.UNDISPATCHED) { pool.acquire(binding) }
        assertEquals(1, pool.activeUses.value)
        pending.cancelAndJoin()
        assertEquals(0, pool.activeUses.value)
        coVerify(exactly = 1) { target.disconnect() }
    }

    @Test fun cancellingAnAuthenticationWaiterDoesNotRetireTheConnectingOwnersTransport() = runTest {
        val target = connection()
        val release = CompletableDeferred<Unit>()
        coEvery { target.connect(config) } coAnswers { release.await() }
        every { target.isConnected() } returns true
        val pool = pool { target }
        val first = async(start = CoroutineStart.UNDISPATCHED) { pool.acquire(binding) }
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { pool.acquire(binding) }
        waiting.cancelAndJoin()
        assertEquals(1, pool.activeUses.value)
        release.complete(Unit)
        val owner = first.await()
        val next = pool.acquire(binding)
        assertEquals(owner.generation, next.generation)
        coVerify(exactly = 1) { target.connect(config) }
        coVerify(exactly = 0) { target.disconnect() }
        owner.release(); next.release()
    }

    @Test fun failedConnectionDoesNotConsumeTheNextGeneration() = runTest {
        val failed = connection()
        coEvery { failed.connect(any()) } throws java.io.IOException("offline")
        var first = true
        val pool = pool { if (first) failed.also { first = false } else connection() }
        assertTrue(runCatching { pool.acquire(binding) }.isFailure)
        assertEquals(0, pool.activeUses.value)
        val next = pool.acquire(binding)
        assertNotSame(failed, next.connection)
        next.release()
    }

    @Test fun removedOrChangedIdentityFailsBeforeOpeningAnyConnection() = runTest {
        val pool = pool()
        resolved = null
        assertTrue(runCatching { pool.acquire(binding) }.isFailure)
        resolved = config.copy(host = "changed.invalid")
        assertTrue(runCatching { pool.acquire(binding) }.isFailure)
        assertTrue(created.isEmpty())
    }

    @Test fun configurationChangedDuringAuthenticationIsNotPublished() = runTest {
        val target = connection()
        coEvery { target.connect(config) } answers { resolved = config.copy(host = "changed.invalid") }
        val pool = pool { target }
        assertTrue(runCatching { pool.acquire(binding) }.isFailure)
        assertEquals(0, pool.activeUses.value)
    }

    @Test fun ifReadyNeverStartsAuthenticationAndHoldsTheExactTarget() = runTest {
        val pool = pool()
        assertNull(pool.acquireIfReady(config))
        assertTrue(created.isEmpty())
        val first = pool.acquire(binding)
        val ready = requireNotNull(pool.acquireIfReady(config))
        assertSame(first.connection, ready.connection)
        assertNull(pool.acquireIfReady(config.copy(host = "other.invalid")))
        ready.release(); first.release()
    }

    @Test fun scopedOperationFailureReleasesWithoutReplayingTheOperation() = runTest {
        val pool = pool()
        var calls = 0
        assertTrue(runCatching { pool.withConnection(binding) { calls++; throw java.io.IOException("write failed") } }.isFailure)
        assertEquals(1, calls)
        assertEquals(0, pool.activeUses.value)
    }
}
