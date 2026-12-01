package com.aharou.feature.agent.presentation

import com.aharou.feature.agent.data.local.dao.AgentMessageDao
import com.aharou.feature.agent.data.local.entity.AgentMessageEntity
import com.aharou.feature.agent.domain.session.MessagePersistenceUseCase
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class MessageRegeneratorTest {
    private val dao = mockk<AgentMessageDao>(relaxed = true)
    private val persistence = mockk<MessagePersistenceUseCase>(relaxed = true)
    private val records = mutableListOf<AgentMessageEntity>()
    private val selections = mutableListOf<Pair<String, Int>>()
    private lateinit var regenerator: MessageRegenerator

    private fun user(id: String = "user", time: Long = 1) = AgentMessageEntity(id, "session", "USER", "request", time)
    private fun reply(id: String = "reply", time: Long = 2) = AgentMessageEntity(id, "session", "ASSISTANT", "answer", time)

    @Before fun prepare() {
        coEvery { dao.getMessagesBySessionOnce("session") } coAnswers { records.sortedBy { it.timestamp }.toList() }
        coEvery { persistence.restore(any()) } coAnswers { firstArg() }
        coEvery { persistence.updateVariants("session", any(), any()) } coAnswers {
            val updated = thirdArg<(List<AgentMessageEntity>) -> List<AgentMessageEntity>>()(records.toList()).associateBy { it.id }
            records.indices.forEach { i -> updated[records[i].id]?.let { records[i] = it } }
        }
        regenerator = MessageRegenerator(dao, persistence)
    }

    @Test fun userMessageRegeneratesWithoutDeletingOrDuplicatingInput() = runTest {
        records += user().copy(attachmentsJson = "[{\"fileName\":\"a.txt\"}]")
        records += reply()
        var cancellations = 0
        regenerator.regenerate("session", "user", { cancellations++ }, { input ->
            assertEquals("user", input.id)
            assertEquals(records.first().attachmentsJson, input.attachmentsJson)
            assertTrue(records.single { it.id == "reply" }.isContextExcluded)
            records += reply("new", 3)
        }, { group, position -> selections += group to position })
        assertEquals(1, cancellations)
        assertEquals(1, records.count { it.role == "USER" })
        assertEquals(0, records.single { it.id == "reply" }.variantIndex)
        assertEquals(1, records.single { it.id == "new" }.variantIndex)
        assertEquals("reply" to 1, selections.single())
        coVerify(exactly = 0) { dao.deleteMessageById(any()) }
    }

    @Test fun unansweredLastInputCanBeRegenerated() = runTest {
        records += user()
        regenerator.regenerate("session", "user", {}, { records += reply() }, { group, position -> selections += group to position })
        assertFalse(records.last().isContextExcluded)
        assertEquals(0, records.last().variantIndex)
        assertEquals(0, selections.single().second)
    }

    @Test fun assistantEntryReusesTheSameUserAndKeepsItsPriorVersion() = runTest {
        records += listOf(user(), reply())
        var cancellations = 0
        regenerator.regenerate("session", "reply", { cancellations++ }, { input ->
            assertEquals("user", input.id)
            records += reply("new", 3)
        }, { group, position -> selections += group to position })
        assertEquals(1, cancellations)
        assertEquals(1, records.count { it.role == "USER" })
        assertTrue(records.single { it.id == "reply" }.isContextExcluded)
        assertEquals("reply" to 1, selections.single())
    }

    @Test fun userEntryWaitsForSoftStopAndIncludesTheLateAnswer() = runTest {
        records += user()
        val old = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        val jobs = mutableMapOf<String, kotlinx.coroutines.Job>("session" to old)
        val stops = mutableMapOf("session" to stopped)
        val handoff = SessionTurnHandoff(jobs, stops)
        var restarts = 0
        val request = async(start = CoroutineStart.UNDISPATCHED) {
            handoff.withRestart("session") {
                regenerator.regenerate("session", "user", { assertTrue(handoff.settleForRestart("session")) }, {
                    restarts++
                    assertTrue(records.single { it.id == "late" }.isContextExcluded)
                    records += reply("new", 3)
                }, { group, position -> selections += group to position })
            }
        }
        assertEquals(0, restarts)
        assertTrue(old.isActive)
        records += reply("late", 2)
        old.complete(Unit)
        stops.remove("session")
        stopped.complete(Unit)
        request.await()
        assertEquals(1, restarts)
        assertFalse(old.isCancelled)
        assertEquals("late" to 1, selections.single())
    }

    @Test fun oldTurnAndSystemMessagesAreNotRegenerated() = runTest {
        records += listOf(user("first", 1), reply("old", 2), user("last", 3))
        var called = false
        regenerator.regenerate("session", "first", { called = true }, { called = true }, { _, _ -> called = true })
        regenerator.regenerate("session", "old", { called = true }, { called = true }, { _, _ -> called = true })
        assertFalse(called)
        records += user("notice", 4).copy(content = BACKGROUND_NOTIFICATION_PREFIX + "done")
        assertEquals("last", regenerationUser(records, "last")?.id)
        assertNull(regenerationUser(records, "notice"))
    }

    @Test fun failureRestoresPreviouslySelectedAnswer() = runTest {
        records += user()
        records += reply("first", 2).copy(variantGroupId = "group", variantIndex = 0)
        records += reply("other", 3).copy(variantGroupId = "group", variantIndex = 2, isContextExcluded = true)
        regenerator.regenerate("session", "user", {}, {}, { group, position -> selections += group to position })
        assertFalse(records.single { it.id == "first" }.isContextExcluded)
        assertTrue(records.single { it.id == "other" }.isContextExcluded)
        assertEquals("group" to 0, selections.single())
    }

    @Test fun attachmentReloadFailureRestoresTheOriginalAnswerBeforeReporting() = runTest {
        records += listOf(user(), reply())
        val failure = java.io.IOException("worktree image unavailable")
        val caught = runCatching {
            regenerator.regenerate("session", "user", {}, { throw failure }, { group, position -> selections += group to position })
        }.exceptionOrNull()
        org.junit.Assert.assertSame(failure, caught)
        assertFalse(records.single { it.id == "reply" }.isContextExcluded)
        assertEquals(1, records.count { it.role == "USER" })
        assertEquals(2, records.size)
        assertEquals("reply" to 0, selections.single())
    }

    @Test fun sparseVariantIndicesSelectCorrectPosition() = runTest {
        records += user()
        records += reply("first", 2).copy(variantGroupId = "group", variantIndex = 0, isContextExcluded = true)
        records += reply("last", 3).copy(variantGroupId = "group", variantIndex = 2)
        regenerator.regenerate("session", "user", {}, { records += reply("new", 4) }, { group, position -> selections += group to position })
        assertEquals(3, records.last().variantIndex)
        assertEquals("group" to 2, selections.single())
    }

    @Test fun cancelledRegenerationRestoresPriorContext() = runTest {
        records += listOf(user(), reply())
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val job = async(start = CoroutineStart.UNDISPATCHED) {
            regenerator.regenerate("session", "user", {}, { started.complete(Unit); finish.await() }, { _, _ -> })
        }
        started.await()
        job.cancelAndJoin()
        assertFalse(records.single { it.id == "reply" }.isContextExcluded)
    }

    @Test fun failedGenerationDoesNotOverrideAConcurrentVariantSelection() = runTest {
        records += user()
        records += reply("old", 2).copy(variantGroupId = "g")
        records += reply("selected", 3).copy(variantGroupId = "g", variantIndex = 1, isContextExcluded = true)
        regenerator.regenerate("session", "user", {}, {
            records.indices.forEach { i -> if (records[i].id == "selected") records[i] = records[i].copy(isContextExcluded = false) }
        }, { group, position -> selections += group to position })
        assertTrue(records.single { it.id == "old" }.isContextExcluded)
        assertFalse(records.single { it.id == "selected" }.isContextExcluded)
        assertTrue(selections.isEmpty())
    }

    @Test fun summariesAndMarkersNeverBecomeAnswerVariants() = runTest {
        val marker = user("marker", 3).copy(isCompactionMarker = true)
        val summary = reply("summary", 4).copy(isContextSummary = true)
        records += listOf(user(), reply(), marker, summary)
        regenerator.regenerate("session", "user", {}, {
            records += reply("new", 5)
            records += user("next-marker", 6).copy(isCompactionMarker = true)
            records += reply("next-summary", 7).copy(isContextSummary = true)
        }, { _, _ -> })
        assertTrue(records.filter { it.isContextSummary || it.isCompactionMarker }.all { it.variantGroupId == null && !it.isContextExcluded })
        assertTrue(records.single { it.id == "new" }.variantGroupId != null)
    }

    @Test fun duplicateClicksDoNotStartConcurrentRegeneration() = runTest {
        records += user()
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        var restarts = 0
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            regenerator.regenerate("session", "user", {}, { restarts++; started.complete(Unit); finish.await() }, { _, _ -> })
        }
        started.await()
        try {
            regenerator.regenerate("session", "user", {}, { restarts++ }, { _, _ -> })
            assertEquals(1, restarts)
        } finally {
            finish.complete(Unit)
            first.await()
        }
    }
}
