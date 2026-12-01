package com.aharou.feature.agent.domain.workflow

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class CompactionDeadlineTest {
    @Test fun firstLevelTimeoutLeavesTimeForSecondLevel() = runTest {
        val deadline = CompactionDeadline(120_000) { testScheduler.currentTime }
        val result = deadline.total {
            assertTrue(runCatching { deadline.model(2) { awaitCancellation() } }.exceptionOrNull() is CompactionTimeout)
            deadline.model(1) { delay(20_000); "summary" }
        }
        assertEquals("summary", result)
        assertEquals(77_500L, testScheduler.currentTime)
    }

    @Test fun configuredTotalBoundsAllBlocksAndRetries() = runTest {
        val deadline = CompactionDeadline(20_000) { testScheduler.currentTime }
        val result = runCatching { deadline.total { deadline.model(1) { delay(10_000); delay(10_000) } } }
        assertTrue(result.exceptionOrNull() is CompactionTimeout)
        assertEquals(18_000L, testScheduler.currentTime)
    }

    @Test fun unlimitedDoesNotHideTheOldTwoMinuteLimit() = runTest {
        val deadline = CompactionDeadline(0) { testScheduler.currentTime }
        assertEquals("done", deadline.total { deadline.prepare { delay(200_000) }; deadline.model(1) { delay(400_000); "done" } })
        assertEquals(600_000L, testScheduler.currentTime)
    }

    @Test fun userCancellationNeverStartsFallback() = runTest {
        val started = CompletableDeferred<Unit>()
        var fallback = false
        val job = async {
            val deadline = CompactionDeadline(120_000) { testScheduler.currentTime }
            deadline.total {
                try { deadline.model(2) { started.complete(Unit); awaitCancellation() } }
                catch (_: CompactionTimeout) { fallback = true }
            }
        }
        started.await()
        job.cancelAndJoin()
        assertFalse(fallback)
        assertTrue(job.isCancelled)
    }

    @Test fun preparationCannotUseTheWholeDeadline() = runTest {
        val deadline = CompactionDeadline(120_000) { testScheduler.currentTime }
        val failure = runCatching { deadline.total { deadline.prepare { awaitCancellation() } } }.exceptionOrNull()
        assertEquals("preparation", (failure as CompactionTimeout).phase)
        assertEquals(30_000L, testScheduler.currentTime)
    }

    @Test fun nullableResultIsNotMistakenForTimeout() = runTest {
        val deadline = CompactionDeadline(120_000) { testScheduler.currentTime }
        assertNull(deadline.total { deadline.model(1) { null } })
    }
}
