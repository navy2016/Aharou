package com.aharou.feature.agent.presentation

import com.aharou.feature.agent.domain.workflow.AgentEvent
import org.junit.Assert.*
import org.junit.Test

class CompactionUsageTrackerTest {
    @Test fun newRequestUsageRevokesAnOlderEstimate() {
        val tracker = CompactionUsageTracker()
        val ticket = tracker.beginEstimate("session")
        val usage = AgentEvent.ContextUsage(100, 1_000, false)
        assertEquals(usage, tracker.report("session", usage, emptyMap())["session"])
        assertFalse(tracker.finishEstimate("session", ticket))
    }

    @Test fun modelSwitchAndNewEstimateDiscardLateResults() {
        val tracker = CompactionUsageTracker()
        val old = tracker.beginEstimate("session")
        tracker.invalidate("session")
        val latest = tracker.beginEstimate("session")
        assertFalse(tracker.finishEstimate("session", old))
        assertTrue(tracker.finishEstimate("session", latest))
        assertFalse(tracker.finishEstimate("session", latest))
    }

    @Test fun changingTheModelRevokesInFlightUsageIdentity() {
        val tracker = CompactionUsageTracker()
        val old = tracker.modelIdentity("session")
        tracker.modelChanged("session")
        assertNotSame(old, tracker.modelIdentity("session"))
        val updated = tracker.modelIdentity("session")
        tracker.forget("session")
        assertNotSame(updated, tracker.modelIdentity("session"))
    }

    @Test fun parallelSessionsDoNotRevokeEachOthersEstimate() {
        val tracker = CompactionUsageTracker()
        val parent = tracker.beginEstimate("parent")
        val child = tracker.beginEstimate("child")
        tracker.invalidate("parent")
        assertFalse(tracker.finishEstimate("parent", parent))
        assertTrue(tracker.finishEstimate("child", child))
    }
}
