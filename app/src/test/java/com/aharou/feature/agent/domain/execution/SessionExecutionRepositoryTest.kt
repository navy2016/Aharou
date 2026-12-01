package com.aharou.feature.agent.domain.execution

import com.aharou.feature.agent.data.local.dao.ChatSessionDao
import com.aharou.feature.agent.data.local.dao.SessionExecutionDao
import com.aharou.feature.agent.data.local.entity.ChatSessionEntity
import com.aharou.feature.agent.data.local.entity.SessionExecutionEntity
import com.aharou.feature.agent.domain.container.ActiveRemoteConnectionResolver
import com.aharou.feature.agent.domain.container.ContainerProfile
import com.aharou.feature.agent.domain.container.ContainerProfileResolver
import com.aharou.feature.agent.domain.container.ExecutionSshConnections
import com.aharou.feature.agent.domain.subagent.SubAgentWriteLease
import com.aharou.feature.workspace.domain.FileAccessProvider
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionExecutionRepositoryTest {
    private val dao = FakeDao()
    private val sessions = mockk<ChatSessionDao>()
    private val profiles = mockk<ContainerProfileResolver>()
    private val connections = mockk<ActiveRemoteConnectionResolver>()
    private val remote = mockk<ExecutionSshConnections>(relaxed = true)
    private val files = mockk<FileAccessProvider>(relaxed = true)
    private val leases = SubAgentWriteLease()
    private val repository = SessionExecutionRepository(dao, sessions, profiles, connections, remote,
        dagger.Lazy { files }, leases)
    private val binding = ExecutionBinding("execution", "/project", "/project", "builtin-alpine", "LOCAL_PROOT")

    init {
        coEvery { sessions.getById(any()) } answers { ChatSessionEntity(arg(0), "task", 1, 1, workspacePath = "/project") }
        coEvery { profiles.workspaceProfile(any()) } returns ContainerProfile.BUILTIN_ALPINE
        coEvery { profiles.bindExecution(any()) } returns ContainerProfile.BUILTIN_ALPINE
        every { files.forExecution(any(), any()) } returns files
        every { files.forStrictRead() } returns files
        every { files.isDirectory(any()) } returns true
        every { files.resourceKey(any()) } answers { "local\u0000${arg<String>(0)}" }
    }

    @Test fun firstResolutionPersistsSharedAndIgnoresAnUnrelatedSelectedRoot() = runTest {
        val first = repository.resolve("session", "/other")
        assertEquals("/project", first.projectRoot)
        assertEquals("shared", first.isolation)
        assertEquals(first, repository.resolve("session", "/another"))
        assertEquals(first.id, dao.rows.getValue("session").executionId)
    }

    @Test fun reopeningUsesTheOriginalBindingAndRestoresReadOnlyLease() = runTest {
        dao.rows["session"] = SessionExecutionEntity.from("session", binding).copy(writePaths = "[]")
        assertEquals(binding, repository.resolve("session"))
        assertEquals(emptySet<String>(), leases.pathsFor("session"))
        coVerify(exactly = 0) { profiles.workspaceProfile(any()) }
    }

    @Test fun aNewTaskWithMissingPreparationNeverFallsBackToTheProjectDirectory() = runTest {
        coEvery { sessions.getById("session") } returns ChatSessionEntity("session", "task", 1, 1,
            workspacePath = "/project", executionBindingRequired = true)
        assertTrue(runCatching { repository.resolve("session") }.exceptionOrNull() is java.io.IOException)
        assertTrue(dao.rows.isEmpty())
        coVerify(exactly = 0) { profiles.workspaceProfile(any()) }
    }

    @Test fun preparingWorkspaceCannotStart() = runTest {
        dao.rows["session"] = SessionExecutionEntity.from("session", binding, SessionExecutionEntity.PREPARING)
        val result = runCatching { repository.resolve("session") }
        assertTrue(result.exceptionOrNull() is java.io.IOException)
    }

    @Test fun replacingAnEstablishedBindingIsRejected() = runTest {
        repository.attach("session", binding)
        assertTrue(runCatching { repository.attach("session", binding.copy(id = "other", executionRoot = "/other")) }.isFailure)
        assertEquals(binding, dao.rows.getValue("session").binding())
    }

    @Test fun sourceProjectRenameDoesNotRecreateTheOldDirectory() = runTest {
        dao.rows["session"] = SessionExecutionEntity.from("session", binding)
        coEvery { sessions.getById("session") } returns ChatSessionEntity("session", "task", 1, 1, workspacePath = "/renamed")
        assertTrue(runCatching { repository.resolve("session") }.exceptionOrNull() is java.io.IOException)
    }

    @Test fun removedWorkspaceIsNotTreatedAsSharedFallback() = runTest {
        dao.rows["session"] = SessionExecutionEntity.from("session", binding)
        every { files.isDirectory(any()) } returns false
        assertTrue(runCatching { repository.resolve("session") }.exceptionOrNull() is java.io.IOException)
    }

    @Test fun writePathsSurviveRepositoryRecreationAndForgetDoesNotDeleteFiles() = runTest {
        repository.attach("session", binding)
        repository.saveWritePaths("session", setOf("src"), binding.id)
        val recreated = SessionExecutionRepository(dao, sessions, profiles, connections, remote, dagger.Lazy { files }, leases)
        recreated.resolve("session")
        assertEquals(setOf("src"), leases.pathsFor("session"))
        recreated.forget("session")
        assertTrue(dao.rows.isEmpty())
        coVerify(exactly = 0) { files.delete(any()) }
    }

    @Test fun writeScopePersistenceRejectsMissingSessionOrStaleExecution() = runTest {
        repository.attach("session", binding, writePaths = emptySet())
        assertTrue(runCatching { repository.saveWritePaths("session", setOf("src"), "stale") }.isFailure)
        assertEquals("[]", dao.rows.getValue("session").writePaths)
        coEvery { sessions.getById("session") } returns null
        assertTrue(runCatching { repository.saveWritePaths("session", setOf("src"), binding.id) }.isFailure)
        assertEquals("[]", dao.rows.getValue("session").writePaths)
    }

    @Test fun changedSshIdentityIsRejectedBeforeConnecting() = runTest {
        val profile = ContainerProfile.BUILTIN_ALPINE.copy(mode = com.aharou.feature.settings.data.repository.ExecutionMode.REMOTE_SSH)
        coEvery { profiles.bindExecution(any()) } returns profile
        val config = com.aharou.feature.agent.domain.container.RemoteConnectionConfig("example.invalid", 22, "user",
            com.aharou.feature.workspace.domain.remote.RemoteAuth.Password("fixture"), "/srv/projects")
        coEvery { connections.configForProfile(any()) } returns config
        assertTrue(runCatching { repository.validate(binding.copy(mode = "REMOTE_SSH", sshIdentity = "another-server")) }.isFailure)
        coVerify(exactly = 0) { remote.prepare(any()) }
    }

    @Test fun worktreeMetadataCannotBeReplacedWithAnotherRepository() = runTest {
        val worktree = binding.copy(executionRoot = "/worktrees/task", isolation = "worktree", gitCommonDir = "/project/.git", branch = "aharou/task")
        every { files.readFile("/worktrees/task/.git") } returns "gitdir: /other/.git/worktrees/task"
        assertTrue(runCatching { repository.validate(worktree) }.exceptionOrNull() is java.io.IOException)
    }

    @Test fun initializationInterruptsOldPreparationButLeavesNewRegistrationPreparing() = runTest {
        dao.rows["old"] = SessionExecutionEntity.from("old", binding, SessionExecutionEntity.PREPARING)
        repository.initialize()
        repository.attach("new", binding.copy(id = "new"), SessionExecutionEntity.PREPARING, emptySet())
        repository.initialize()
        assertEquals(SessionExecutionEntity.INTERRUPTED, dao.rows.getValue("old").state)
        assertEquals(SessionExecutionEntity.PREPARING, dao.rows.getValue("new").state)
        assertEquals("[]", dao.rows.getValue("new").writePaths)
        assertTrue(runCatching { repository.resolve("old") }.isFailure)
    }

    @Test fun explicitUnrestrictedScopeIsDifferentFromAnUnknownOldPreparation() = runTest {
        repository.attach("new", binding, SessionExecutionEntity.PREPARING)
        assertEquals("null", dao.rows.getValue("new").writePaths)
        repository.ready("new", binding)
        assertEquals(binding, repository.resolve("new"))
        assertEquals(null, leases.pathsFor("new"))
    }

    @Test fun latePreparationFailureCannotInvalidateReadyExecution() = runTest {
        repository.attach("session", binding, SessionExecutionEntity.PREPARING)
        repository.ready("session", binding)
        repository.failed("session", binding)
        assertEquals(SessionExecutionEntity.READY, dao.rows.getValue("session").state)
        assertEquals(binding, repository.resolve("session"))
    }

    @Test fun failedPreparationCannotBePromotedByALateReadyResult() = runTest {
        repository.attach("session", binding, SessionExecutionEntity.PREPARING)
        repository.failed("session", binding)
        assertTrue(runCatching { repository.ready("session", binding) }.isFailure)
        assertEquals(SessionExecutionEntity.FAILED, dao.rows.getValue("session").state)
    }

    @Test fun preparationResultCannotUpdateAnotherExecutionOrSession() = runTest {
        repository.attach("session", binding, SessionExecutionEntity.PREPARING)
        repository.attach("other", binding, SessionExecutionEntity.PREPARING)
        repository.failed("session", binding.copy(id = "stale"))
        assertTrue(runCatching { repository.ready("session", binding.copy(id = "stale")) }.isFailure)
        repository.ready("session", binding)
        assertEquals(SessionExecutionEntity.PREPARING, dao.rows.getValue("other").state)
        assertEquals(SessionExecutionEntity.READY, dao.rows.getValue("session").state)
    }

    private fun worktree(): ExecutionBinding {
        val tree = binding.copy(executionRoot = "/trees/execution", isolation = "worktree", branch = "aharou/execution",
            baseCommit = "a".repeat(40), gitCommonDir = "/project/.git", gitRepositoryRoot = "/project")
        every { files.readFile("/trees/execution/.git") } returns "gitdir: /project/.git/worktrees/execution"
        every { files.readFile("/project/.git/worktrees/execution/HEAD") } returns "ref: refs/heads/aharou/execution"
        every { files.readFile("/project/.git/worktrees/execution/commondir") } returns "../.."
        every { files.readFile("/project/.git/worktrees/execution/gitdir") } returns "/trees/execution/.git"
        return tree
    }

    @Test fun cancelledRevalidationPreservesInterruptedStateAndAllowsExplicitRetry() = runTest {
        val tree = worktree()
        val row = SessionExecutionEntity.from("session", tree, SessionExecutionEntity.INTERRUPTED).copy(writePaths = "[]")
        dao.rows["session"] = row
        val cancellation = kotlinx.coroutines.CancellationException("cancelled")
        val failure = runCatching { repository.revalidate("session", tree.id) { _, _ -> throw cancellation } }.exceptionOrNull()
        org.junit.Assert.assertSame(cancellation, failure)
        assertEquals(row, dao.rows.getValue("session"))
        assertEquals(tree, repository.revalidate("session", tree.id) { checked, preparing ->
            assertEquals(tree, checked)
            assertTrue(preparing)
        })
        assertEquals(row.copy(state = SessionExecutionEntity.READY), dao.rows.getValue("session"))
    }

    @Test fun duplicateRevalidationCommitsOnceAndTheSecondCallChecksReadyState() = runTest {
        val tree = worktree()
        dao.rows["session"] = SessionExecutionEntity.from("session", tree, SessionExecutionEntity.FAILED).copy(writePaths = "null")
        val entered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        var preparingChecks = 0
        var readyChecks = 0
        val first = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            repository.revalidate("session", tree.id) { _, preparing ->
                assertTrue(preparing)
                preparingChecks++
                entered.complete(Unit)
                release.await()
            }
        }
        entered.await()
        val second = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            repository.revalidate("session", tree.id) { _, preparing ->
                org.junit.Assert.assertFalse(preparing)
                readyChecks++
            }
        }
        org.junit.Assert.assertFalse(second.isCompleted)
        release.complete(Unit)
        assertEquals(tree, first.await())
        assertEquals(tree, second.await())
        assertEquals(1, preparingChecks)
        assertEquals(1, readyChecks)
    }

    @Test fun activePreparationCannotBeRevalidatedAndOldIdentityCannotReplaceIt() = runTest {
        val tree = worktree()
        repository.attach("session", tree, SessionExecutionEntity.PREPARING, emptySet())
        var checked = false
        assertTrue(runCatching { repository.revalidate("session", tree.id) { _, _ -> checked = true } }.isFailure)
        assertTrue(runCatching { repository.revalidate("session", "stale") { _, _ -> checked = true } }.isFailure)
        org.junit.Assert.assertFalse(checked)
        assertEquals(SessionExecutionEntity.PREPARING, dao.rows.getValue("session").state)
    }

    @Test fun sessionDeletionDuringValidationCannotRestoreTheRecord() = runTest {
        val tree = worktree()
        dao.rows["session"] = SessionExecutionEntity.from("session", tree, SessionExecutionEntity.FAILED).copy(writePaths = "[]")
        val failure = runCatching {
            repository.revalidate("session", tree.id) { _, _ -> coEvery { sessions.getById("session") } returns null }
        }.exceptionOrNull()
        assertTrue(failure is java.io.IOException)
        assertEquals(SessionExecutionEntity.FAILED, dao.rows.getValue("session").state)
    }

    @Test fun changedRemoteIdentityCannotPromoteAnInterruptedExecution() = runTest {
        val tree = worktree().copy(mode = "REMOTE_SSH", sshIdentity = "original-server")
        val profile = ContainerProfile.BUILTIN_ALPINE.copy(mode = com.aharou.feature.settings.data.repository.ExecutionMode.REMOTE_SSH)
        val config = com.aharou.feature.agent.domain.container.RemoteConnectionConfig("changed.invalid", 22, "user",
            com.aharou.feature.workspace.domain.remote.RemoteAuth.Password("fixture"), "/project")
        coEvery { profiles.bindExecution(tree.copy(ready = true)) } returns profile
        coEvery { connections.configForProfile(any()) } returns config
        val row = SessionExecutionEntity.from("session", tree, SessionExecutionEntity.INTERRUPTED).copy(writePaths = "[]")
        dao.rows["session"] = row
        var checked = false
        val failure = runCatching { repository.revalidate("session", tree.id) { _, _ -> checked = true } }.exceptionOrNull()
        assertTrue(failure?.message.orEmpty().contains("identity changed"))
        org.junit.Assert.assertFalse(checked)
        assertEquals(row, dao.rows.getValue("session"))
        coVerify(exactly = 0) { remote.prepare(any()) }
    }

    @Test fun remoteReverseRegistrationMustPointBackToTheSameTree() = runTest {
        val tree = worktree()
        val profile = ContainerProfile.BUILTIN_ALPINE.copy(mode = com.aharou.feature.settings.data.repository.ExecutionMode.REMOTE_SSH)
        val config = com.aharou.feature.agent.domain.container.RemoteConnectionConfig("example.invalid", 22, "user",
            com.aharou.feature.workspace.domain.remote.RemoteAuth.Password("fixture"), "/project")
        val remoteTree = tree.copy(mode = "REMOTE_SSH", sshIdentity = config.executionIdentity())
        coEvery { profiles.bindExecution(remoteTree) } returns profile
        coEvery { connections.configForProfile(any()) } returns config
        every { files.readFile("/project/.git/worktrees/execution/gitdir") } returns "/trees/other/.git"
        val row = SessionExecutionEntity.from("session", remoteTree, SessionExecutionEntity.INTERRUPTED).copy(writePaths = "[]")
        dao.rows["session"] = row
        assertTrue(runCatching { repository.revalidate("session", tree.id) { _, _ -> error("must not reach Git verification") } }.exceptionOrNull()?.message.orEmpty().contains("registration mismatch"))
        assertEquals(row, dao.rows.getValue("session"))
        coVerify(exactly = 1) { remote.prepare(remoteTree) }
    }

    @Test fun pipelineRegistersParentBeforePreparationAndKeepsOwnershipThroughReady() = runTest {
        repository.attachPipeline("pipeline:one", "parent", binding)
        val initial = dao.rows.getValue("pipeline:one")
        assertEquals("parent", initial.ownerSessionId)
        assertEquals(SessionExecutionEntity.PIPELINE, initial.ownerKind)
        assertEquals("null", initial.writePaths)
        val resolved = binding.copy(executionRoot = "/trees/one")
        repository.updatePreparation("pipeline:one", resolved)
        repository.ready("pipeline:one", resolved)
        val row = repository.ownedPipeline("parent", "pipeline:one")
        assertEquals(initial.ownerSessionId, row.ownerSessionId)
        assertEquals(initial.createdAt, row.createdAt)
        assertEquals(resolved, row.binding())
        assertEquals(listOf(row), repository.pipelines("parent"))
    }

    @Test fun deletedPipelineParentRejectsRegistrationAndLatePreparationResults() = runTest {
        coEvery { sessions.getById("missing") } returns null
        assertTrue(runCatching { repository.attachPipeline("pipeline:missing", "missing", binding) }.isFailure)
        repository.attachPipeline("pipeline:one", "parent", binding)
        coEvery { sessions.getById("parent") } returns null
        assertTrue(runCatching { repository.updatePreparation("pipeline:one", binding) }.isFailure)
        assertTrue(runCatching { repository.ready("pipeline:one", binding) }.isFailure)
        repository.failed("pipeline:one", binding)
        assertEquals(SessionExecutionEntity.PREPARING, dao.rows.getValue("pipeline:one").state)
    }

    @Test fun pipelineRevalidationRequiresItsRecordedParentAndExactExecution() = runTest {
        val tree = worktree()
        dao.rows["pipeline:one"] = SessionExecutionEntity.from("pipeline:one", tree, SessionExecutionEntity.INTERRUPTED)
            .copy(ownerKind = SessionExecutionEntity.PIPELINE, ownerSessionId = "parent", writePaths = "null")
        var checked = false
        assertTrue(runCatching { repository.revalidatePipeline("other", "pipeline:one", tree.id) { _, _ -> checked = true } }.isFailure)
        assertTrue(runCatching { repository.revalidatePipeline("parent", "pipeline:one", "stale") { _, _ -> checked = true } }.isFailure)
        org.junit.Assert.assertFalse(checked)
        assertEquals(tree, repository.revalidatePipeline("parent", "pipeline:one", tree.id) { _, preparing -> assertTrue(preparing) })
        assertEquals("parent", dao.rows.getValue("pipeline:one").ownerSessionId)
    }

    @Test fun legacyPipelineWithSharedExecutionIsNotAdoptedByAParent() = runTest {
        val old = SessionExecutionEntity.from("pipeline:old", worktree(), SessionExecutionEntity.INTERRUPTED)
            .copy(ownerKind = SessionExecutionEntity.PIPELINE, ownerSessionId = null, writePaths = "null")
        dao.rows[old.sessionId] = old
        dao.rows["child"] = SessionExecutionEntity.from("child", old.binding().copy(ready = true, preparationState = "ready"))
        assertTrue(repository.pipelines("parent").isEmpty())
        assertTrue(runCatching { repository.ownedPipeline("parent", old.sessionId) }.isFailure)
        assertTrue(runCatching { repository.revalidatePipeline("parent", old.sessionId, old.executionId) { _, _ -> } }.isFailure)
        assertEquals(old, dao.rows[old.sessionId])
    }

    @Test fun parentDeletionDuringPipelineValidationCannotPromoteTheRecord() = runTest {
        val row = SessionExecutionEntity.from("pipeline:one", worktree(), SessionExecutionEntity.FAILED)
            .copy(ownerKind = SessionExecutionEntity.PIPELINE, ownerSessionId = "parent", writePaths = "null")
        dao.rows[row.sessionId] = row
        assertTrue(runCatching {
            repository.revalidatePipeline("parent", row.sessionId, row.executionId) { _, _ ->
                coEvery { sessions.getById("parent") } returns null
            }
        }.isFailure)
        assertEquals(row, dao.rows[row.sessionId])
    }

    @Test fun forgettingParentRemovesOnlyOwnedPipelinesAndPreservesOtherReferences() = runTest {
        repository.attachPipeline("pipeline:owned", "parent", binding)
        repository.attachPipeline("pipeline:other", "other", binding)
        repository.attach("fork", binding)
        val unknown = SessionExecutionEntity.from("pipeline:old", binding).copy(ownerKind = SessionExecutionEntity.PIPELINE, ownerSessionId = null)
        dao.rows[unknown.sessionId] = unknown
        repository.forget("parent")
        assertEquals(setOf("pipeline:other", "pipeline:old", "fork"), dao.rows.keys)
        assertEquals(binding, repository.resolve("fork"))
        coVerify(exactly = 0) { files.delete(any()) }
    }

    @Test fun reopeningInterruptsPipelinePreparationAndPreservesItsParent() = runTest {
        val row = SessionExecutionEntity.from("pipeline:one", binding, SessionExecutionEntity.PREPARING)
            .copy(ownerKind = SessionExecutionEntity.PIPELINE, ownerSessionId = "parent", writePaths = "null")
        dao.rows[row.sessionId] = row
        repository.initialize()
        assertEquals(row.copy(state = SessionExecutionEntity.INTERRUPTED), repository.pipelines("parent").single())
    }

    private class FakeDao : SessionExecutionDao {
        val rows = mutableMapOf<String, SessionExecutionEntity>()
        override suspend fun pipelines(parentId: String) = rows.values.filter { it.ownerKind == SessionExecutionEntity.PIPELINE && it.ownerSessionId == parentId }
        override fun observePipelines(parentId: String) = flowOf(rows.values.filter { it.ownerKind == SessionExecutionEntity.PIPELINE && it.ownerSessionId == parentId })
        override suspend fun references(executionId: String) = rows.values.filter { it.executionId == executionId }.map { it.sessionId }
        override suspend fun page(after: String, limit: Int) = rows.values.filter { it.sessionId > after }.sortedBy { it.sessionId }.take(limit)
        override suspend fun deletePipelines(parentId: String) { rows.keys.removeAll { rows[it]?.let { row -> row.ownerKind == SessionExecutionEntity.PIPELINE && row.ownerSessionId == parentId } == true } }
        override suspend fun interruptPreparing(): Int {
            val pending = rows.values.filter { it.state == SessionExecutionEntity.PREPARING }
            pending.forEach { rows[it.sessionId] = it.copy(state = SessionExecutionEntity.INTERRUPTED) }
            return pending.size
        }
        override suspend fun get(sessionId: String) = rows[sessionId]
        override fun observe(sessionId: String) = flowOf(rows[sessionId])
        override suspend fun insert(entity: SessionExecutionEntity): Long {
            if (rows.containsKey(entity.sessionId)) return -1
            rows[entity.sessionId] = entity
            return rows.size.toLong()
        }
        override suspend fun update(entity: SessionExecutionEntity): Int {
            if (!rows.containsKey(entity.sessionId)) return 0
            rows[entity.sessionId] = entity
            return 1
        }
        override suspend fun updateState(sessionId: String, executionId: String, expectedState: String, state: String): Int {
            val row = rows[sessionId]?.takeIf { it.executionId == executionId && it.state == expectedState } ?: return 0
            rows[sessionId] = row.copy(state = state)
            return 1
        }
        override suspend fun getExecution(id: String) = rows.values.firstOrNull { it.executionId == id && it.state == "ready" }
        override suspend fun updateWritePaths(sessionId: String, paths: String): Int {
            val row = rows[sessionId] ?: return 0
            rows[sessionId] = row.copy(writePaths = paths)
            return 1
        }
        override suspend fun delete(sessionId: String) { rows.remove(sessionId) }
    }
}
