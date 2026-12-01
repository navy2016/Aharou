package com.aharou.feature.agent.domain.execution

import android.content.ContextWrapper
import com.aharou.feature.agent.data.local.dao.ChatSessionDao
import com.aharou.feature.agent.data.local.dao.SessionExecutionDao
import com.aharou.feature.agent.data.local.entity.SessionExecutionEntity
import com.aharou.feature.agent.domain.container.ActiveRemoteConnectionResolver
import com.aharou.feature.agent.domain.container.CommandEngine
import com.aharou.feature.agent.domain.container.CommandResult
import com.aharou.feature.agent.domain.container.ContainerInstaller
import com.aharou.feature.agent.domain.container.ContainerProfile
import com.aharou.feature.agent.domain.container.ContainerProfileResolver
import com.aharou.feature.agent.domain.container.ExecutionSshConnections
import com.aharou.feature.agent.domain.subagent.SubAgentWriteLease
import com.aharou.feature.agent.domain.tool.WorkspaceFileLock
import com.aharou.feature.settings.data.repository.ContainerSettingsRepository
import com.aharou.feature.workspace.data.repository.WorkspaceRepository
import com.aharou.feature.workspace.domain.FileAccessProvider
import com.aharou.feature.workspace.domain.LocalFileAccess
import com.aharou.feature.workspace.domain.PathHomeResolver
import com.aharou.feature.workspace.domain.WorkspacePathMapper
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WorktreeFileIntegrationTest {
    @get:Rule val temporary = TemporaryFolder()
    private lateinit var project: File
    private lateinit var parent: ExecutionBinding
    private lateinit var local: LocalFileAccess
    private lateinit var repository: SessionExecutionRepository
    private lateinit var manager: WorktreeManager
    private val profile = ContainerProfile.BUILTIN_ALPINE
    private val rows = mutableMapOf<String, SessionExecutionEntity>()
    private var keepParentAliasInPointer = false
    private var failReadyWrite = false
    private val calls = mutableListOf<String>()
    private val leases = SubAgentWriteLease()

    private fun command(command: String, directory: File): CommandResult {
        val process = ProcessBuilder("sh", "-c", command).directory(directory).redirectErrorStream(true).start()
        if (!process.waitFor(20, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            error("Git fixture command timed out")
        }
        return CommandResult(process.inputStream.bufferedReader().readText(), process.exitValue())
    }

    @Before fun prepare() {
        project = temporary.newFolder("project")
        File(project, "state.txt").writeText("BASE\n")
        assertEquals(0, command("git init -b acceptance && git add state.txt && git -c user.name=Acceptance -c user.email=acceptance@example.invalid -c commit.gpgsign=false commit -m baseline", project).exitCode)
        val installer = mockk<ContainerInstaller>()
        every { installer.rootfsDirFor(any()) } returns temporary.newFolder("rootfs")
        every { installer.aharouDir } returns temporary.newFolder("aharou")
        every { installer.sharedDir } returns temporary.newFolder("shared")
        val workspaces = mockk<WorkspaceRepository>()
        every { workspaces.currentPath() } returns project.path
        val settings = mockk<ContainerSettingsRepository>(relaxed = true)
        every { settings.activeProfileIdFlow } returns emptyFlow()
        val mapper = WorkspacePathMapper(workspaces, installer, settings, mockk<PathHomeResolver>())
        local = LocalFileAccess(mapper)
        parent = ExecutionBinding("parent", project.path, project.path, profile.id, profile.mode.name)
        val profiles = mockk<ContainerProfileResolver>()
        coEvery { profiles.bindExecution(any()) } returns profile
        every { profiles.forExecution(any()) } returns profile
        val dao = mockk<SessionExecutionDao>()
        coEvery { dao.get(any()) } coAnswers { rows[firstArg<String>()] }
        coEvery { dao.interruptPreparing() } coAnswers {
            val pending = rows.values.filter { it.state == SessionExecutionEntity.PREPARING }
            pending.forEach { rows[it.sessionId] = it.copy(state = SessionExecutionEntity.INTERRUPTED) }
            pending.size
        }
        coEvery { dao.insert(any()) } coAnswers {
            val row = firstArg<SessionExecutionEntity>()
            rows[row.sessionId] = row
            rows.size.toLong()
        }
        coEvery { dao.update(any()) } coAnswers {
            val row = firstArg<SessionExecutionEntity>()
            rows[row.sessionId] = row
            1
        }
        coEvery { dao.updateState(any(), any(), any(), any()) } coAnswers {
            if (failReadyWrite && arg<String>(3) == SessionExecutionEntity.READY) throw java.io.IOException("database temporarily unavailable")
            val id = firstArg<String>()
            val row = rows[id]
            if (row == null || row.executionId != secondArg<String>() || row.state != thirdArg<String>()) 0
            else { rows[id] = row.copy(state = arg<String>(3)); 1 }
        }
        val files = mockk<FileAccessProvider>()
        every { files.forExecution(any(), any()) } answers { local.forExecution(firstArg(), profile) }
        val sessions = mockk<ChatSessionDao>()
        coEvery { sessions.getById(any()) } answers {
            com.aharou.feature.agent.data.local.entity.ChatSessionEntity(firstArg(), "task", 1, 1, workspacePath = project.path, executionBindingRequired = true)
        }
        repository = SessionExecutionRepository(dao, sessions, profiles,
            mockk<ActiveRemoteConnectionResolver>(), mockk<ExecutionSshConnections>(), dagger.Lazy { files }, leases)
        val engine = mockk<CommandEngine>()
        coEvery { engine.runCommandSyncUnbounded(any(), any(), any(), any()) } coAnswers {
            val script = firstArg<String>()
            calls += script
            val binding = arg<ExecutionBinding>(3)
            val root = File(binding.executionRoot)
            val result = command(script, root)
            if (result.exitCode != 0) return@coAnswers result
            val aliasIsMounted = "${binding.executionRoot}:/root/workspace" in workspaceProotArgs(binding.executionRoot, binding, profile)
            if (script.contains("worktree add -b") && (aliasIsMounted || keepParentAliasInPointer)) {
                // 普通 Linux 单一命名空间的 Git 不会自行写入只在创建期间有效的父挂载别名。
                val pointer = File(File(requireNotNull(binding.mountRoot), binding.id), ".git")
                val admin = pointer.parentFile.toPath().resolve(pointer.readText().trim().removePrefix("gitdir: ")).normalize()
                pointer.writeText("gitdir: /root/workspace/${root.toPath().relativize(admin)}\n")
            }
            if (aliasIsMounted && script.contains("--show-toplevel")) {
                result.copy(output = result.output.lineSequence().joinToString("\n") { line ->
                    if (line == root.canonicalPath || line.startsWith(root.canonicalPath + "/"))
                        "/root/workspace" + line.removePrefix(root.canonicalPath) else line
                })
            } else result
        }
        manager = WorktreeManager(object : ContextWrapper(null) { override fun getFilesDir() = temporary.root },
            repository, engine, profiles, mapper, WorkspaceFileLock())
    }

    @Test fun realGitWorktreePassesTheActualFileAndMetadataValidation() = runTest {
        File(project, "state.txt").writeText("PARENT_DIRTY\n")
        val prepared = manager.prepare("child", parent)
        val binding = prepared.binding
        assertEquals(SessionExecutionEntity.READY, rows.getValue("child").state)
        assertTrue(prepared.parentDirty)
        assertEquals(binding, repository.validate(binding))
        val access = local.forExecution(binding, profile)
        assertEquals("BASE\n", access.readFile("~/workspace/state.txt"))
        assertEquals("BASE\n", access.readFile(binding.executionRoot + "/state.txt"))
        access.writeFile("~/workspace/state.txt", "WORKTREE\n")
        assertEquals("PARENT_DIRTY\n", File(project, "state.txt").readText())
        assertEquals("WORKTREE\n", command("cat state.txt", File(binding.executionRoot)).output)
        val directory = File(binding.executionRoot)
        val admin = File(File(requireNotNull(binding.gitCommonDir), "worktrees"), binding.id)
        val pointer = File(directory, ".git")
        assertEquals(admin.toPath(), directory.toPath().resolve(pointer.readText().trim().removePrefix("gitdir: ")).normalize())
        assertEquals(pointer.toPath(), admin.toPath().resolve(File(admin, "gitdir").readText().trim()).normalize())
        assertEquals(binding.baseCommit, command("git rev-parse HEAD", directory).output.trim())
        assertEquals("refs/heads/${binding.branch}", command("git symbolic-ref HEAD", directory).output.trim())
    }

    @Test fun parentWorkspaceAliasInTheGitfileFailsBeforeReadyAndPreservesTheParent() = runTest {
        keepParentAliasInPointer = true
        File(project, "state.txt").writeText("PARENT_DIRTY\n")
        val failure = runCatching { manager.prepare("child", parent) }.exceptionOrNull() as WorktreeManager.PreparationException
        assertEquals("verify_head", failure.stage)
        val row = rows.getValue("child")
        assertEquals(SessionExecutionEntity.FAILED, row.state)
        assertTrue(File(row.executionRoot, ".git").readText().startsWith("gitdir: /root/workspace/.git/worktrees/"))
        assertEquals("PARENT_DIRTY\n", File(project, "state.txt").readText())
    }

    @Test fun reopeningRejectsRegistrationPointingAtAnotherWorktree() = runTest {
        val binding = manager.prepare("child", parent).binding
        val other = manager.prepare("other", parent).binding
        val admin = File(File(requireNotNull(binding.gitCommonDir), "worktrees"), binding.id)
        File(admin, "gitdir").writeText(File(other.executionRoot, ".git").path + "\n")
        val failure = runCatching { repository.validate(binding) }.exceptionOrNull()
        assertTrue(failure is java.io.IOException && failure.message.orEmpty().contains("registration mismatch"))
        assertEquals(other, repository.validate(other))
    }

    @Test fun independentTreesMayUseTheSameRelativeFileName() = runTest {
        val first = manager.prepare("first", parent).binding
        val second = manager.prepare("second", parent).binding
        val a = local.forExecution(first, profile)
        val b = local.forExecution(second, profile)
        a.writeFile("~/workspace/same.txt", "A")
        b.writeFile("~/workspace/same.txt", "B")
        assertFalse(a.resourceKey("~/workspace/same.txt") == b.resourceKey("~/workspace/same.txt"))
        assertEquals("A", a.readFile("~/workspace/same.txt"))
        assertEquals("B", b.readFile("~/workspace/same.txt"))
        assertFalse(File(project, "same.txt").exists())
    }

    @Test fun aChangedBranchIsRejectedByRealMetadataReads() = runTest {
        val binding = manager.prepare("child", parent).binding
        assertEquals(0, command("git switch -c changed-branch", File(binding.executionRoot)).exitCode)
        val failure = runCatching { repository.validate(binding) }.exceptionOrNull()
        assertTrue(failure is java.io.IOException)
        assertTrue(failure?.message.orEmpty().contains("branch mismatch"))
    }

    @Test fun committedChildCanBeRevalidatedWithoutReturningToItsInitialBase() = runTest {
        File(project, "state.txt").writeText("PARENT_DIRTY\n")
        val binding = manager.prepare("child", parent).binding
        val access = local.forExecution(binding, profile)
        access.writeFile("~/workspace/state.txt", "CHILD_COMMIT\n")
        val directory = File(binding.executionRoot)
        assertEquals(0, command("git add state.txt && git -c user.name=Acceptance -c user.email=acceptance@example.invalid -c commit.gpgsign=false commit -m child", directory).exitCode)
        assertFalse(binding.baseCommit == command("git rev-parse HEAD", directory).output.trim())
        assertEquals(binding, repository.validate(rows.getValue("child").binding()))
        repository.failed("child", binding)
        assertEquals(SessionExecutionEntity.READY, rows.getValue("child").state)
        assertEquals("CHILD_COMMIT\n", access.readFile("~/workspace/state.txt"))
        assertEquals("PARENT_DIRTY\n", File(project, "state.txt").readText())
    }

    @Test fun interruptedTreeRevalidationPreservesDirtyBytesAndRecordedReadOnlyScope() = runTest {
        File(project, "state.txt").writeText("PARENT_DIRTY\n")
        val binding = manager.prepare("child", parent, emptySet()).binding
        val access = local.forExecution(binding, profile)
        access.writeFile("~/workspace/state.txt", "CHILD_DIRTY\n")
        val original = rows.getValue("child").copy(state = SessionExecutionEntity.INTERRUPTED)
        rows["child"] = original
        calls.clear()
        assertEquals(binding, manager.revalidate("child", binding.id))
        assertEquals(original.copy(state = SessionExecutionEntity.READY), rows.getValue("child"))
        assertEquals("CHILD_DIRTY\n", access.readFile("~/workspace/state.txt"))
        assertEquals("PARENT_DIRTY\n", File(project, "state.txt").readText())
        assertTrue(calls.all { it.startsWith("git rev-parse") })
        repository.resolve("child")
        assertEquals(emptySet<String>(), leases.pathsFor("child"))
        assertEquals(binding, manager.revalidate("child", binding.id))
    }

    @Test fun unreadyTreeAtAnotherCommitCannotBeRecoveredButReadyTreeCanAdvance() = runTest {
        val binding = manager.prepare("child", parent).binding
        val directory = File(binding.executionRoot)
        File(directory, "state.txt").writeText("COMMITTED\n")
        assertEquals(0, command("git add state.txt && git -c user.name=Acceptance -c user.email=acceptance@example.invalid -c commit.gpgsign=false commit -m later", directory).exitCode)
        assertEquals(binding, manager.revalidate("child", binding.id))
        rows["child"] = rows.getValue("child").copy(state = SessionExecutionEntity.INTERRUPTED)
        calls.clear()
        val failure = runCatching { manager.revalidate("child", binding.id) }.exceptionOrNull()
        assertTrue(failure?.message.orEmpty().contains("HEAD mismatch"))
        assertEquals(SessionExecutionEntity.INTERRUPTED, rows.getValue("child").state)
        assertEquals("COMMITTED\n", File(directory, "state.txt").readText())
        assertTrue(calls.all { it.startsWith("git rev-parse") })
    }

    @Test fun oldUnrecordedScopeAndStaleExecutionIdCannotRecoverAWorktree() = runTest {
        val binding = manager.prepare("child", parent).binding
        val old = rows.getValue("child").copy(state = SessionExecutionEntity.FAILED, writePaths = null)
        rows["child"] = old
        calls.clear()
        assertTrue(runCatching { manager.revalidate("child", binding.id) }.exceptionOrNull()?.message.orEmpty().contains("write scope"))
        assertTrue(runCatching { manager.revalidate("child", "stale") }.isFailure)
        assertEquals(old, rows.getValue("child"))
        assertTrue(calls.isEmpty())
    }

    @Test fun alteredReverseRegistrationCannotBeRecovered() = runTest {
        val binding = manager.prepare("child", parent, setOf("src")).binding
        val other = manager.prepare("other", parent).binding
        val admin = File(File(requireNotNull(binding.gitCommonDir), "worktrees"), binding.id)
        File(admin, "gitdir").writeText(File(other.executionRoot, ".git").path + "\n")
        rows["child"] = rows.getValue("child").copy(state = SessionExecutionEntity.INTERRUPTED)
        assertTrue(runCatching { manager.revalidate("child", binding.id) }.isFailure)
        assertEquals(SessionExecutionEntity.INTERRUPTED, rows.getValue("child").state)
        assertEquals(other, repository.validate(other))
    }

    @Test fun successfulGitCreationWithFailedReadyWriteCanBeExplicitlyRevalidated() = runTest {
        failReadyWrite = true
        val failure = runCatching { manager.prepare("child", parent, setOf("src")) }.exceptionOrNull()
        assertTrue(failure is WorktreeManager.PreparationException)
        val failed = rows.getValue("child")
        assertEquals(SessionExecutionEntity.FAILED, failed.state)
        assertEquals("[\"src\"]", failed.writePaths)
        failReadyWrite = false
        calls.clear()
        val binding = manager.revalidate("child", failed.executionId)
        assertEquals(SessionExecutionEntity.READY, rows.getValue("child").state)
        assertEquals(failed.executionRoot, binding.executionRoot)
        assertTrue(calls.all { it.startsWith("git rev-parse") })
    }

    @Test fun missingPointerIsNotTreatedAsTheParentWorkspace() = runTest {
        val binding = manager.prepare("child", parent).binding
        assertTrue(File(binding.executionRoot, ".git").renameTo(File(binding.executionRoot, ".git.saved")))
        assertTrue(runCatching { repository.validate(binding) }.isFailure)
        assertEquals("BASE\n", File(project, "state.txt").readText())
    }
}
