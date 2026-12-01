package com.aharou.feature.agent.domain.subagent

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test

class SubAgentExecutionLeaseTest {
    private val leases = SubAgentWriteLease()

    @Test fun sameRelativePathInDifferentWorktreesDoesNotConflict() = runTest {
        val active = setOf("a", "b")
        assertNull(leases.claim("a", setOf("src"), setOf("local\u0000/a/src"), active))
        assertNull(leases.claim("b", setOf("src"), setOf("local\u0000/b/src"), active))
        assertNull(leases.conflictFor("b", setOf("src"), active))
    }

    @Test fun aliasesOfTheSameActualFileConflict() = runTest {
        val active = setOf("a", "b")
        leases.claim("a", setOf("alias.kt"), setOf("local\u0000/project/target.kt"), active)
        assertEquals("a", leases.claim("b", setOf("target.kt"), setOf("local\u0000/project/target.kt"), active))
    }

    @Test fun sharedConfigurationStillConflictsAcrossWorktrees() = runTest {
        val active = setOf("a", "b")
        leases.claim("a", setOf("~/.aharou/config"), setOf("local\u0000/config/global"), active)
        assertEquals("a", leases.claim("b", setOf("~/.aharou/config"), setOf("local\u0000/config/global"), active))
    }

    @Test fun pendingGrantBlocksConflictingStartsWithoutOpeningWritePermission() = runTest {
        val bus = SubAgentEventBus(MaxRunningSource { 3 }, CommunicationEnabledSource { true }, leases)
        leases.register("a", setOf("src"), setOf("local\u0000/tree/src"))
        leases.register("b", setOf("docs"), setOf("local\u0000/tree/docs"))
        val running = requireNotNull(bus.beginRun("a", "parent", 1))
        val release = CompletableDeferred<Unit>()
        var persisted: Set<String>? = null
        val grant = async(start = CoroutineStart.UNDISPATCHED) {
            bus.grantWritePaths("a", setOf("docs"), setOf("local\u0000/tree/docs")) { release.await(); persisted = it }
        }
        assertEquals(setOf("src"), leases.pathsFor("a"))
        val rejected = runCatching { bus.beginRun("b", "parent", 1) }.exceptionOrNull() as SubAgentRunRejectedException
        assertEquals("WRITE_LEASE_CONFLICT", rejected.reasonCode)
        assertTrue(bus.isCurrentRun(running))
        release.complete(Unit)
        assertNull(grant.await())
        assertEquals(setOf("src", "docs"), persisted)
        assertEquals(persisted, leases.pathsFor("a"))
    }

    @Test fun pendingGrantProtectsAnIdleOwnerAndDoesNotBlockUnrelatedStarts() = runTest {
        val bus = SubAgentEventBus(MaxRunningSource { 2 }, CommunicationEnabledSource { true }, leases)
        leases.register("idle", emptySet(), emptySet())
        leases.register("other", setOf("other"), setOf("local\u0000/tree/other"))
        val release = CompletableDeferred<Unit>()
        val grant = async(start = CoroutineStart.UNDISPATCHED) {
            bus.grantWritePaths("idle", setOf("src"), setOf("local\u0000/tree/src")) { release.await() }
        }
        val rejected = runCatching { bus.beginRun("idle", "parent", 1) }.exceptionOrNull() as SubAgentRunRejectedException
        assertEquals("WRITE_SCOPE_UPDATING", rejected.reasonCode)
        assertTrue(bus.beginRun("other", "parent", 1) != null)
        val contender = bus.reserveSpawn("contender", "parent", "task")
        assertEquals("idle", bus.claimReserved(contender, setOf("src"), setOf("local\u0000/tree/src")))
        bus.releaseReserved(contender)
        release.complete(Unit)
        grant.await()
        assertTrue(bus.beginRun("idle", "parent", 1) != null)
    }

    @Test fun failedPersistenceKeepsTheOldLeaseAndReleasesPendingConflict() = runTest {
        val bus = SubAgentEventBus(MaxRunningSource { 2 }, CommunicationEnabledSource { true }, leases)
        leases.register("a", emptySet(), emptySet())
        val failure = java.io.IOException("database failed")
        val actual = requireNotNull(runCatching {
            bus.grantWritePaths("a", setOf("src"), setOf("local\u0000/tree/src")) { throw failure }
        }.exceptionOrNull())
        // 协程堆栈恢复可复制异常；传播契约保留类型、消息和原始原因，不要求外层对象身份。
        assertEquals(failure.javaClass, actual.javaClass)
        assertEquals(failure.message, actual.message)
        assertTrue(generateSequence(actual) { it.cause }.any { it === failure })
        assertEquals(emptySet<String>(), leases.pathsFor("a"))
        assertFalse(leases.isUpdating("a"))
        val next = bus.reserveSpawn("b", "parent", "task")
        assertNull(bus.claimReserved(next, setOf("src"), setOf("local\u0000/tree/src")))
    }

    @Test fun cancellationAtCommitDoesNotLeaveDatabaseAndLeaseDiverged() = runTest {
        val bus = SubAgentEventBus(MaxRunningSource { 2 }, CommunicationEnabledSource { true }, leases)
        leases.register("a", emptySet(), emptySet())
        val release = CompletableDeferred<Unit>()
        var persisted: Set<String>? = null
        val grant = async(start = CoroutineStart.UNDISPATCHED) {
            bus.grantWritePaths("a", setOf("src"), setOf("local\u0000/tree/src")) { release.await(); persisted = it }
        }
        grant.cancel()
        assertTrue(leases.isUpdating("a"))
        release.complete(Unit)
        grant.join()
        assertTrue(grant.isCancelled)
        assertEquals(setOf("src"), persisted)
        assertEquals(persisted, leases.pathsFor("a"))
        assertFalse(leases.isUpdating("a"))
    }

    @Test fun deletedOwnerCannotBeResurrectedByALateGrantCompletion() = runTest {
        val bus = SubAgentEventBus(MaxRunningSource { 2 }, CommunicationEnabledSource { true }, leases)
        leases.register("a", emptySet(), emptySet())
        val run = requireNotNull(bus.beginRun("a", "parent", 1))
        val release = CompletableDeferred<Unit>()
        val grant = async(start = CoroutineStart.UNDISPATCHED) {
            runCatching { bus.grantWritePaths("a", setOf("src"), setOf("local\u0000/tree/src")) { release.await() } }
        }
        bus.finishRun(run, SubAgentEvent("a", "parent", SubAgentEventType.DELETED, runId = run.runId))
        release.complete(Unit)
        assertTrue(grant.await().isFailure)
        assertNull(leases.pathsFor("a"))
        assertFalse(leases.isUpdating("a"))
        assertNull(bus.beginRun("a", "parent", 2))
        var saved = false
        assertTrue(runCatching { bus.grantWritePaths("a", setOf("src"), emptySet()) { saved = true } }.isFailure)
        assertFalse(saved)
    }

    @Test fun staleRestoreAndSecondGrantCannotReplaceAnInFlightGrant() = runTest {
        val bus = SubAgentEventBus(MaxRunningSource { 2 }, CommunicationEnabledSource { true }, leases)
        leases.register("a", setOf("old"), setOf("local\u0000/tree/old"))
        val release = CompletableDeferred<Unit>()
        val grant = async(start = CoroutineStart.UNDISPATCHED) {
            bus.grantWritePaths("a", setOf("new"), setOf("local\u0000/tree/new")) { release.await() }
        }
        leases.restore("a", null, null)
        assertEquals(setOf("old"), leases.pathsFor("a"))
        var saved = false
        assertTrue(runCatching { bus.grantWritePaths("a", setOf("second"), emptySet()) { saved = true } }.isFailure)
        assertFalse(saved)
        release.complete(Unit)
        grant.await()
        assertEquals(setOf("old", "new"), leases.pathsFor("a"))
    }

    @Test fun cancellationReportedByPersistenceKeepsOldPermissionsAndClearsPendingScope() = runTest {
        leases.register("a", emptySet(), emptySet())
        val cancellation = kotlinx.coroutines.CancellationException("database cancelled")
        val actual = requireNotNull(runCatching {
            leases.grantIfAvailable("a", setOf("src"), setOf("local\u0000/tree/src"), { emptySet() }) { throw cancellation }
        }.exceptionOrNull())
        assertEquals(cancellation.javaClass, actual.javaClass)
        assertEquals(cancellation.message, actual.message)
        assertTrue(generateSequence(actual) { it.cause }.any { it === cancellation })
        assertEquals(emptySet<String>(), leases.pathsFor("a"))
        assertFalse(leases.isUpdating("a"))
    }

    @Test fun grantingToATextOnlyRestoredLeaseDoesNotLoseItsEarlierConflictRange() = runTest {
        val bus = SubAgentEventBus(MaxRunningSource { 2 }, CommunicationEnabledSource { true }, leases)
        leases.register("a", setOf("old"))
        leases.register("b", setOf("old/file.kt"))
        assertTrue(bus.beginRun("a", "parent", 1) != null)
        assertNull(bus.grantWritePaths("a", setOf("new"), setOf("local\u0000/tree/new")) {})
        val failure = runCatching { bus.beginRun("b", "parent", 1) }.exceptionOrNull() as SubAgentRunRejectedException
        assertEquals("WRITE_LEASE_CONFLICT", failure.reasonCode)
        assertEquals(setOf("old", "new"), leases.pathsFor("a"))
    }

    @Test fun manyIdleRegistrationsDoNotEraseAnActiveReadOnlyScope() {
        leases.register("readonly", emptySet(), emptySet())
        repeat(250) { leases.register("idle-$it", setOf("file-$it"), setOf("local\u0000/tree/file-$it")) }
        assertEquals(emptySet<String>(), leases.pathsFor("readonly"))
        assertEquals(setOf("file-0"), leases.pathsFor("idle-0"))
    }

    @Test fun aRejectedGrantDoesNotPersistOrExpandTheLease() = runTest {
        val active = setOf("a", "b")
        leases.claim("a", setOf("a.kt"), setOf("local\u0000/project/a.kt"), active)
        leases.claim("b", setOf("b.kt"), setOf("local\u0000/project/b.kt"), active)
        var writes = 0
        assertEquals("a", leases.grantIfAvailable("b", setOf("a.kt"), setOf("local\u0000/project/a.kt"), { active }) { writes++ })
        assertEquals(0, writes)
        assertEquals(setOf("b.kt"), leases.pathsFor("b"))
    }
}
