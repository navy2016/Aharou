package com.aharou.feature.agent.domain.subagent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WorktreeReservationTest {
    private var limit = 1
    private val bus = SubAgentEventBus(MaxRunningSource { limit }, CommunicationEnabledSource { true })

    @Test fun preparationReservesConcurrencyBeforePublishingAWorkflow() {
        val run = bus.reserveSpawn("first", "parent", "prepare")
        assertEquals(1, bus.activeCount)
        assertTrue(run.version == 0L)
        assertTrue(runCatching { bus.reserveSpawn("second", "parent", "prepare") }.isFailure)
        assertTrue(bus.releaseReserved(run))
        assertEquals(0, bus.activeCount)
    }

    @Test fun disablingDuringPreparationPreventsPublicationAndReleasesTheSlot() {
        val run = bus.reserveSpawn("first", "parent", "prepare")
        limit = 0
        assertFalse(bus.publishSpawn(run, "ready"))
        assertTrue(bus.releaseReserved(run))
        assertEquals(0, bus.activeCount)
    }

    @Test fun cancelledPreparationCannotClaimOrReleaseANewerReservation() {
        val old = bus.reserveSpawn("first", "parent", "old")
        bus.releaseReserved(old)
        val next = bus.reserveSpawn("first", "parent", "new")
        val failure = runCatching { bus.claimReserved(old, setOf("src"), setOf("local\u0000/tree/src")) }.exceptionOrNull()
        assertEquals("SPAWN_CANCELLED", (failure as SubAgentRunRejectedException).reasonCode)
        assertFalse(bus.releaseReserved(old))
        assertEquals(next, bus.currentRun("first"))
        assertEquals(1, bus.activeCount)
    }

    @Test fun twoReservedTreesClaimIndependentResourcesButSharedPathsConflict() {
        limit = 2
        val first = bus.reserveSpawn("first", "parent", "prepare")
        val second = bus.reserveSpawn("second", "parent", "prepare")
        org.junit.Assert.assertNull(bus.claimReserved(first, setOf("src"), setOf("local\u0000/a/src")))
        org.junit.Assert.assertNull(bus.claimReserved(second, setOf("src"), setOf("local\u0000/b/src")))
        assertEquals("first", bus.claimReserved(second, setOf("src"), setOf("local\u0000/a/src")))
        assertEquals(2, bus.activeCount)
    }

    @Test fun disabledOrReducedCapacityRejectsClaimBeforePublication() {
        val run = bus.reserveSpawn("first", "parent", "prepare")
        limit = 0
        val failure = runCatching { bus.claimReserved(run, emptySet(), emptySet()) }.exceptionOrNull()
        assertEquals("SPAWN_CANCELLED", (failure as SubAgentRunRejectedException).reasonCode)
        assertTrue(bus.releaseReserved(run))
        assertEquals(0, bus.activeCount)
    }

    @Test fun pipelineLayerReservesAllCapacityBeforeAnyChildExists() {
        limit = 2
        val pipeline = bus.openPipeline("parent")
        val layer = bus.reservePipelineLayer(pipeline, 2)
        assertEquals(0, bus.activeCount)
        assertTrue(bus.isFull)
        assertTrue(runCatching { bus.reserveSpawn("other", "another", "work") }.isFailure)
        bus.releasePipelineLayer(layer)
        assertFalse(bus.isFull)
        assertTrue(bus.pipelineActive(pipeline.ownerId))
        bus.closePipeline(pipeline)
        assertFalse(bus.pipelineActive(pipeline.ownerId))
    }

    @Test fun pipelineTransferDoesNotDoubleCountAndClosingDoesNotReleaseTransferredRuns() {
        limit = 2
        val pipeline = bus.openPipeline("parent")
        val layer = bus.reservePipelineLayer(pipeline, 2)
        val first = bus.transferPipelineSlot(layer, "first", "work")
        assertTrue(bus.isFull)
        assertEquals(1, bus.activeCount)
        val second = bus.transferPipelineSlot(layer, "second", "work")
        assertEquals(2, bus.activeCount)
        bus.releasePipelineLayer(layer)
        bus.closePipeline(pipeline)
        assertEquals(first, bus.currentRun("first"))
        assertEquals(second, bus.currentRun("second"))
        assertTrue(bus.isFull)
    }

    @Test fun partiallyUsedLayerReleasesOnlyUnusedCapacity() {
        limit = 3
        val pipeline = bus.openPipeline("parent")
        val layer = bus.reservePipelineLayer(pipeline, 3)
        val transferred = bus.transferPipelineSlot(layer, "first", "work")
        bus.releasePipelineLayer(layer)
        bus.reserveSpawn("second", "another", "work")
        bus.reserveSpawn("third", "another", "work")
        assertTrue(bus.isFull)
        assertEquals(transferred, bus.currentRun("first"))
    }

    @Test fun staleLayerCannotConsumeOrReleaseTheNextLayer() {
        val pipeline = bus.openPipeline("parent")
        val old = bus.reservePipelineLayer(pipeline, 1)
        bus.releasePipelineLayer(old)
        val next = bus.reservePipelineLayer(pipeline, 1)
        assertTrue(runCatching { bus.transferPipelineSlot(old, "stale", "work") }.isFailure)
        bus.releasePipelineLayer(old)
        assertTrue(bus.isFull)
        assertEquals("next", bus.transferPipelineSlot(next, "next", "work").sessionId)
    }

    @Test fun reductionAndDisableRejectTransferButAllowOwnReservationCleanup() {
        limit = 2
        val pipeline = bus.openPipeline("parent")
        val layer = bus.reservePipelineLayer(pipeline, 2)
        limit = 1
        assertTrue(runCatching { bus.transferPipelineSlot(layer, "first", "work") }.isFailure)
        limit = 0
        assertTrue(runCatching { bus.transferPipelineSlot(layer, "second", "work") }.isFailure)
        bus.releasePipelineLayer(layer)
        limit = 1
        assertFalse(bus.isFull)
        bus.closePipeline(pipeline)
    }

    @Test fun deletingParentRevokesItsPipelineWithoutReleasingAnotherParentsCapacity() {
        limit = 2
        val first = bus.openPipeline("first")
        val old = bus.reservePipelineLayer(first, 1)
        val other = bus.openPipeline("other")
        bus.reservePipelineLayer(other, 1)
        bus.forgetParent("first")
        assertFalse(bus.pipelineActive(first.ownerId))
        assertTrue(bus.pipelineActive(other.ownerId))
        assertTrue(runCatching { bus.transferPipelineSlot(old, "late", "work") }.isFailure)
        assertTrue(runCatching { bus.openPipeline("first") }.isFailure)
        bus.reserveSpawn("new", "another", "work")
        assertTrue(bus.isFull)
    }

    @Test fun processRecreationDoesNotRestoreRuntimePipelineReservations() {
        val pipeline = bus.openPipeline("parent")
        bus.reservePipelineLayer(pipeline, 1)
        val restarted = SubAgentEventBus(MaxRunningSource { limit }, CommunicationEnabledSource { true })
        assertFalse(restarted.isFull)
        assertFalse(restarted.pipelineActive(pipeline.ownerId))
    }

    @Test fun validationBlocksNewRunsAndInheritedChildrenUntilItsTokenIsReleased() = kotlinx.coroutines.test.runTest {
        bus.withExecutionValidation("pipeline:one", "execution", listOf("child", "fork")) {
            assertTrue(runCatching { bus.beginRun("child", "parent", 1) }.isFailure)
            assertTrue(runCatching { bus.reserveSpawn("new", "fork", "work") }.isFailure)
            assertTrue(runCatching { bus.openPipeline("fork") }.isFailure)
        }
        assertTrue(bus.beginRun("child", "parent", 1) != null)
    }

    @Test fun activeReferencePreventsValidationAndCancellationReleasesItsGuard() = kotlinx.coroutines.test.runTest {
        val child = bus.reserveSpawn("child", "parent", "work")
        assertTrue(runCatching { bus.withExecutionValidation("pipeline:one", "execution", listOf("child")) {} }.isFailure)
        bus.releaseReserved(child)
        val cancellation = kotlinx.coroutines.CancellationException("cancel validation")
        val failure = runCatching { bus.withExecutionValidation("pipeline:one", "execution", listOf("child")) { throw cancellation } }.exceptionOrNull()
        org.junit.Assert.assertSame(cancellation, failure)
        assertTrue(bus.beginRun("child", "parent", 1) != null)
    }

    @Test fun rootChatReferenceBlocksValidationWithoutConsumingSubagentCapacity() = kotlinx.coroutines.test.runTest {
        val use = bus.acquireExecutionUse("fork", "execution")
        assertEquals(0, bus.activeCount)
        assertFalse(bus.isFull)
        assertTrue(runCatching { bus.withExecutionValidation("pipeline:one", "execution", emptyList()) {} }.isFailure)
        bus.releaseExecutionUse(use)
        bus.withExecutionValidation("pipeline:one", "execution", emptyList()) {
            assertTrue(runCatching { bus.acquireExecutionUse("new-fork", "execution") }.isFailure)
            val other = bus.acquireExecutionUse("other", "other-execution")
            bus.releaseExecutionUse(other)
        }
        bus.releaseExecutionUse(bus.acquireExecutionUse("fork", "execution"))
    }

    @Test fun cancelledReservationCannotBePublishedLater() {
        val run = bus.reserveSpawn("first", "parent", "prepare")
        bus.releaseReserved(run)
        assertFalse(bus.publishSpawn(run, "late"))
        assertEquals(0, bus.activeCount)
    }
}
