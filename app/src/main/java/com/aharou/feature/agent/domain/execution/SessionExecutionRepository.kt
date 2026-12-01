package com.aharou.feature.agent.domain.execution

import com.aharou.feature.agent.data.local.dao.ChatSessionDao
import com.aharou.feature.agent.data.local.dao.SessionExecutionDao
import com.aharou.feature.agent.data.local.entity.SessionExecutionEntity
import com.aharou.feature.agent.domain.container.ActiveRemoteConnectionResolver
import com.aharou.feature.agent.domain.container.ContainerProfileResolver
import com.aharou.feature.settings.data.repository.ExecutionMode
import java.io.IOException
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.encodeToString
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

@Singleton
class SessionExecutionRepository @Inject constructor(
    private val dao: SessionExecutionDao,
    private val sessions: ChatSessionDao,
    private val profiles: ContainerProfileResolver,
    private val connections: ActiveRemoteConnectionResolver,
    private val remoteConnections: com.aharou.feature.agent.domain.container.ExecutionSshConnections,
    private val files: dagger.Lazy<com.aharou.feature.workspace.domain.FileAccessProvider>,
    private val leases: com.aharou.feature.agent.domain.subagent.SubAgentWriteLease
) {
    private val lock = Mutex()
    private var initialized = false

    private suspend fun initializeLocked() {
        if (initialized) return
        dao.interruptPreparing()
        initialized = true
    }

    suspend fun initialize() = lock.withLock { initializeLocked() }

    fun observe(sessionId: String) = dao.observe(sessionId).onStart { initialize() }.map { entity ->
        val binding = try { entity?.binding() ?: resolve(sessionId) } catch (error: Exception) {
            if (error is CancellationException) throw error
            null
        }
        if (binding != null) try { profiles.bindExecution(binding) } catch (error: Exception) {
            if (error is CancellationException) throw error
            com.aharou.core.util.FileLogger.w("SessionExecution", "执行环境不可用: ${binding.executionRoot}", error)
        }
        binding
    }

    suspend fun resolve(sessionId: String, requestedRoot: String = ""): ExecutionBinding = lock.withLock {
        initializeLocked()
        val session = sessions.getById(sessionId) ?: throw IOException("Session no longer exists")
        dao.get(sessionId)?.let { entity ->
            if (session.workspacePath.isNotBlank() && session.workspacePath != entity.projectRoot) throw IOException("Execution project path changed; start a new task")
            if (entity.state != SessionExecutionEntity.READY) throw IOException("Execution workspace is not ready: ${entity.state}")
            val binding = validate(entity.binding())
            entity.writePaths?.let { serialized ->
                val paths = Json.decodeFromString<Set<String>?>(serialized)
                val resources = paths?.let {
                    val access = files.get().forExecution(binding).forStrictRead()
                    it.mapTo(linkedSetOf()) { path -> access.resourceKey(if (path == "*") "." else path) }
                }
                leases.restore(sessionId, paths, resources)
            }
            return@withLock binding
        }
        if (session.executionBindingRequired) throw IOException("Execution preparation is missing; the original workspace was not used")
        val root = session.workspacePath.ifBlank { requestedRoot }
        if (root.isBlank()) throw IOException("No workspace is bound to this session")
        val profile = profiles.workspaceProfile(root)
        val remote = if (profile.mode == ExecutionMode.REMOTE_SSH) connections.configForProfile(profile.id)
            ?: throw IOException("SSH profile is not configured") else null
        val executionRoot = remote?.let {
            val base = it.remoteWorkspacePath.trimEnd('/')
            if (root == base || root.startsWith("$base/")) root else "$base/${root.trimEnd('/').substringAfterLast('/')}"
        } ?: root
        val binding = ExecutionBinding(UUID.randomUUID().toString(), root, executionRoot, profile.id,
            profile.mode.name, remote?.executionIdentity(), projectExecutionRoot = executionRoot)
        check(dao.insert(SessionExecutionEntity.from(sessionId, binding)) >= 0)
        validate(binding)
    }

    suspend fun validate(binding: ExecutionBinding): ExecutionBinding {
        if (!binding.ready) throw IOException("Execution workspace is still preparing")
        val profile = profiles.bindExecution(binding)
        if (profile.mode == ExecutionMode.REMOTE_SSH) {
            val remote = connections.configForProfile(profile.id) ?: throw IOException("SSH profile is not configured")
            if (remote.executionIdentity() != binding.sshIdentity) throw IOException("SSH execution identity changed; start a new task")
            remoteConnections.prepare(binding)
        }
        if (!files.get().forExecution(binding).forStrictRead().isDirectory("~/workspace")) throw IOException("Execution workspace is not a directory: ${binding.executionRoot}")
        if (binding.isWorktree) validateWorktree(binding)
        return binding
    }

    private fun validateWorktree(binding: ExecutionBinding) {
        val access = files.get().forExecution(binding).forStrictRead()
        if (!access.isDirectory(binding.executionRoot)) throw IOException("Execution worktree is not a directory: ${binding.executionRoot}")
        val root = java.nio.file.Paths.get(binding.executionRoot)
        val gitFile = root.resolve(".git")
        val pointer = access.readFile(gitFile.toString()).trim()
        if (!pointer.startsWith("gitdir: ")) throw IOException("Execution worktree Git metadata changed")
        val gitDir = root.resolve(pointer.removePrefix("gitdir: ")).normalize()
        val common = binding.gitCommonDir ?: throw IOException("Execution worktree Git metadata is missing")
        if (!gitDir.toString().startsWith(common.trimEnd('/') + "/worktrees/"))
            throw IOException("Execution worktree repository mismatch: gitDir=$gitDir expectedCommon=$common")
        val head = access.readFile(gitDir.resolve("HEAD").toString()).trim()
        if (head != "ref: refs/heads/${binding.branch}")
            throw IOException("Execution worktree branch mismatch: actual=$head expected=${binding.branch}")
        val relative = access.readFile(gitDir.resolve("commondir").toString()).trim()
        val actualCommon = gitDir.resolve(relative).normalize().toString()
        if (access.resourceKey(actualCommon) != access.resourceKey(common))
            throw IOException("Execution worktree common directory mismatch: actual=$actualCommon expected=$common")
        val registered = gitDir.resolve(access.readFile(gitDir.resolve("gitdir").toString()).trim()).normalize()
        if (access.resourceKey(registered.toString()) != access.resourceKey(gitFile.toString()))
            throw IOException("Execution worktree registration mismatch: actual=$registered expected=$gitFile")
    }

    suspend fun attach(sessionId: String, binding: ExecutionBinding, state: String = SessionExecutionEntity.READY,
        writePaths: Set<String>? = null) = lock.withLock {
        initializeLocked()
        val existing = dao.get(sessionId)
        if (existing != null) {
            check(existing.binding() == binding && existing.state == state) { "Session execution binding cannot be replaced" }
        } else check(dao.insert(SessionExecutionEntity.from(sessionId, binding, state)
            .copy(writePaths = Json.encodeToString(writePaths))) >= 0)
    }

    suspend fun attachPipeline(ownerId: String, parentId: String, binding: ExecutionBinding) = lock.withLock {
        initializeLocked()
        require(ownerId.startsWith("pipeline:"))
        val row = SessionExecutionEntity.from(ownerId, binding, SessionExecutionEntity.PREPARING)
            .copy(ownerKind = SessionExecutionEntity.PIPELINE, ownerSessionId = parentId, writePaths = "null")
        requirePipelineOwner(row)
        check(dao.insert(row) >= 0) { "Pipeline execution already exists" }
    }

    private suspend fun requirePipelineOwner(row: SessionExecutionEntity) {
        if (row.ownerKind != SessionExecutionEntity.PIPELINE) return
        val parent = row.ownerSessionId?.let { sessions.getById(it) }
            ?: throw IOException("Pipeline parent is unavailable; ownership cannot be inferred")
        if (parent.workspacePath != row.projectRoot) throw IOException("Pipeline parent workspace changed")
    }

    fun observePipelines(parentId: String) = dao.observePipelines(parentId).onStart { initialize() }

    suspend fun pipelines(parentId: String): List<SessionExecutionEntity> {
        initialize()
        return dao.pipelines(parentId)
    }

    suspend fun references(executionId: String): List<String> = dao.references(executionId)

    suspend fun ownedPipeline(parentId: String, ownerId: String): SessionExecutionEntity {
        val row = record(ownerId) ?: throw IOException("Pipeline execution is unavailable")
        if (row.ownerKind != SessionExecutionEntity.PIPELINE || row.ownerSessionId != parentId)
            throw IOException("Pipeline does not belong to this session")
        requirePipelineOwner(row)
        return row
    }

    suspend fun updatePreparation(sessionId: String, binding: ExecutionBinding) = lock.withLock {
        val existing = dao.get(sessionId) ?: throw IOException("Execution preparation was removed")
        check(existing.executionId == binding.id && existing.state == SessionExecutionEntity.PREPARING)
        requirePipelineOwner(existing)
        check(dao.update(SessionExecutionEntity.from(sessionId, binding, SessionExecutionEntity.PREPARING)
            .copy(createdAt = existing.createdAt, writePaths = existing.writePaths,
                ownerKind = existing.ownerKind, ownerSessionId = existing.ownerSessionId)) == 1)
    }

    suspend fun ready(sessionId: String, binding: ExecutionBinding) = lock.withLock {
        val row = dao.get(sessionId) ?: throw IOException("Execution preparation was removed")
        requirePipelineOwner(row)
        check(dao.updateState(sessionId, binding.id, SessionExecutionEntity.PREPARING, SessionExecutionEntity.READY) == 1)
    }

    suspend fun failed(sessionId: String, binding: ExecutionBinding) = lock.withLock {
        val row = dao.get(sessionId)
        if (row?.ownerKind == SessionExecutionEntity.PIPELINE && row.ownerSessionId?.let { sessions.getById(it) } == null) return@withLock
        dao.updateState(sessionId, binding.id, SessionExecutionEntity.PREPARING, SessionExecutionEntity.FAILED)
        Unit
    }

    suspend fun record(sessionId: String): SessionExecutionEntity? {
        initialize()
        return dao.get(sessionId)
    }

    suspend fun get(sessionId: String): ExecutionBinding? = record(sessionId)
        ?.takeIf { it.state == SessionExecutionEntity.READY }?.binding()

    suspend fun revalidate(sessionId: String, executionId: String,
        verify: suspend (ExecutionBinding, Boolean) -> Unit): ExecutionBinding =
        revalidateOwner(sessionId, executionId, null, verify)

    suspend fun revalidatePipeline(parentId: String, ownerId: String, executionId: String,
        verify: suspend (ExecutionBinding, Boolean) -> Unit): ExecutionBinding =
        revalidateOwner(ownerId, executionId, parentId, verify)

    private suspend fun revalidateOwner(sessionId: String, executionId: String, parentId: String?,
        verify: suspend (ExecutionBinding, Boolean) -> Unit): ExecutionBinding = lock.withLock {
        initializeLocked()
        val row = dao.get(sessionId) ?: throw IOException("Execution preparation is missing")
        if (parentId != null) {
            if (row.ownerKind != SessionExecutionEntity.PIPELINE || row.ownerSessionId != parentId)
                throw IOException("Pipeline does not belong to this session")
            requirePipelineOwner(row)
        } else if (row.ownerKind != SessionExecutionEntity.SESSION) throw IOException("Pipeline parent is required")
        val session = sessions.getById(parentId ?: sessionId) ?: throw IOException("Session no longer exists")
        if (row.executionId != executionId) throw IOException("Execution binding changed")
        if (session.workspacePath != row.projectRoot) throw IOException("Execution project path changed")
        if (row.state !in setOf(SessionExecutionEntity.READY, SessionExecutionEntity.FAILED, SessionExecutionEntity.INTERRUPTED))
            throw IOException("Execution workspace is still preparing")
        if (row.isolation != ExecutionBinding.WORKTREE) throw IOException("Execution is not a worktree")
        // SQL NULL is an older incomplete registration; JSON null records an explicitly unrestricted task.
        if (row.state != SessionExecutionEntity.READY && row.writePaths == null)
            throw IOException("Original task write scope was not recorded; revalidation cannot restore it")
        row.writePaths?.let { Json.decodeFromString<Set<String>?>(it) }
        val candidate = row.binding().copy(ready = true, preparationState = SessionExecutionEntity.READY)
        validate(candidate)
        verify(candidate, row.state != SessionExecutionEntity.READY)
        val currentSession = sessions.getById(parentId ?: sessionId) ?: throw IOException("Session no longer exists")
        if (currentSession.workspacePath != row.projectRoot) throw IOException("Execution project path changed")
        if (dao.get(sessionId) != row) throw IOException("Execution binding changed during validation")
        if (row.state != SessionExecutionEntity.READY)
            check(dao.updateState(sessionId, executionId, row.state, SessionExecutionEntity.READY) == 1)
        candidate
    }

    suspend fun getExecution(id: String): ExecutionBinding = dao.getExecution(id)?.binding()
        ?: throw IOException("Execution workspace is unavailable")

    suspend fun saveWritePaths(sessionId: String, paths: Set<String>, executionId: String) = lock.withLock {
        val row = dao.get(sessionId) ?: throw IOException("Execution binding was removed")
        if (row.executionId != executionId || row.state != SessionExecutionEntity.READY || sessions.getById(sessionId) == null)
            throw IOException("Execution binding changed while updating write scope")
        check(dao.updateWritePaths(sessionId, Json.encodeToString(paths)) == 1)
    }

    suspend fun forget(sessionId: String) = lock.withLock {
        // Other sessions may still refer to the same tree; removing ownership never removes Git files.
        dao.deletePipelines(sessionId)
        dao.delete(sessionId)
        leases.release(sessionId)
    }
}
