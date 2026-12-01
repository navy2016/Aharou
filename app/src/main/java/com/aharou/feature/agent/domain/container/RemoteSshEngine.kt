package com.aharou.feature.agent.domain.container

import com.aharou.core.util.BoundedLineReader
import com.aharou.core.util.FileLogger
import com.aharou.core.util.LINE_TRUNCATED_NOTE
import com.aharou.core.util.shellQuote
import com.aharou.feature.agent.domain.execution.ExecutionBinding
import com.aharou.feature.agent.domain.execution.executionIdentity
import com.aharou.feature.agent.domain.container.CommandEngine
import com.aharou.feature.credentials.data.CredentialInjectSettingsRepository
import com.aharou.feature.credentials.domain.repository.CredentialRepository
import com.aharou.feature.settings.data.repository.ExecutionMode
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import net.schmizz.sshj.connection.channel.direct.Session
import java.io.InputStream
import java.io.InputStreamReader
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject

private const val TAG = "RemoteSshEngine"

/**
 * [CommandEngine] 的远程 SSH 实现：用 sshj exec channel 在远程服务器上执行命令。
 *
 * 从 [ExecutionSshConnections] 取得目标连接并持有到命令收尾；同目标的文件读写使用
 * 独立的 SFTP transport（见 [RemoteSshConnection.sftp]），两者隔离互不影响。
 *
 * 与 [LinuxContainerEngine] 的语义对应：
 * - [ensureInstalled]：建立/维持 SSH 连接（对应本地解压 rootfs）；
 * - [isContainerInstalled]：SSH 连接是否存活（对应本地 rootfs 是否就绪）；
 * - [isProvisioned]：恒 true（远程工具由用户自行保证，对应本地 apk 装包完成）；
 * - [defaultShell]：/bin/bash（远程服务器通常有 bash）。
 */
class RemoteSshEngine @Inject constructor(
    private val connection: RemoteSshConnection,
    private val executionConnections: ExecutionSshConnections,
    private val profileResolver: ContainerProfileResolver,
    private val connectionResolver: ActiveRemoteConnectionResolver,
    private val bootstrapSync: RemoteBootstrapSync,
    private val credentialRepository: CredentialRepository,
    private val injectSettings: CredentialInjectSettingsRepository
) : CommandEngine {

    private companion object {
        const val TAG = "RemoteSshEngine"
    }

    init {
        // 断开前把远端 ~/shared 的改动拉回手机：连上时只铺一次，期间 AI 在远端写的
        // 信箱/待办靠这一步带回，否则只推不拉会让那些内容永远回不到手机。
        connection.setOnBeforeDisconnect { target -> bootstrapSync.pullShared(target) }
    }

    private val _initProgress = MutableStateFlow<ContainerInitState>(ContainerInitState.Idle)
    override val initProgress: StateFlow<ContainerInitState> = _initProgress.asStateFlow()

    private val connectMutex = Mutex()

    private class Injection { val lock = Mutex(); var signature: String? = null; var revision = -1L }
    private val injections = java.util.WeakHashMap<RemoteSshConnection, Injection>()

    /**
     * 按本次执行所属工作区取得连接令牌，持续持有到命令输出和通道全部收尾。
     *
     * 不能依赖全局 active_profile 那条：容器可以按工作区指定，全局仍是本地时那条收集器
     * 根本不建立连接，执行会报「SSH 连接失败: 未配置 SSH 连接」。
     */
    private suspend fun acquireFor(projectPath: String?, execution: ExecutionBinding?): ExecutionSshConnections.Lease {
        val profile = execution?.let(profileResolver::forExecution) ?: profileResolver.forWorkspace(projectPath)
        if (profile.mode != ExecutionMode.REMOTE_SSH)
            throw IllegalStateException("工作区 ${projectPath.orEmpty()} 解析出的容器 ${profile.name} 不是远程 SSH 类型")
        val lease = if (execution != null) executionConnections.acquire(execution) else {
            val cfg = connectionResolver.configForProfile(profile.id) ?: throw IllegalStateException("SSH profile is not configured")
            executionConnections.acquire(cfg)
        }
        try {
            val target = lease.connection
            bootstrapSync.syncIfNeeded(target)
            // 每条命令前回拉小文件，同时固定凭据同步的目标，不能跟随界面选中的服务器。
            bootstrapSync.pullShared(target)
            syncGitCredentialsIfEnabled(target)
            return lease
        } catch (error: Throwable) {
            lease.release()
            throw error
        }
    }

    /** 用户为该服务器开了「自动注入」时，把 App 的 git 凭据铺到远端；关闭时什么都不做。 */
    private suspend fun syncGitCredentialsIfEnabled(target: RemoteSshConnection) {
        val injection = synchronized(injections) { injections.getOrPut(target) { Injection() } }
        injection.lock.withLock {
            runCatching {
                val cfg = target.config ?: return@runCatching
                val host = cfg.host
                val port = cfg.port
                val key = injectSettings.serverKey(host, port)
                if (!injectSettings.isAutoInjectEnabled(key)) {
                    // 关掉开关后凭据页会撤销远端文件，指纹必须一并作废，
                    // 否则重新打开时签名没变会跳过上传，远端就一直是空的。
                    injection.signature = null
                    return@runCatching
                }
                val creds = credentialRepository.getAll().first()
                val workspaceRoot = cfg.remoteWorkspacePath.orEmpty()
                if (workspaceRoot.isBlank() || creds.isEmpty()) return@runCatching
                // 指纹去重：内容没变就不重写远端文件；开关关闭后重新打开（或凭据改了）指纹会变。
                val signature = buildString {
                    append(key).append('|').append(workspaceRoot).append('|')
                    creds.sortedBy { it.host }.forEach { append(it.host).append(':').append(it.username).append(':').append(it.token.hashCode()).append(',') }
                }
                val revision = target.credentialRevision
                if (signature == injection.signature && injection.revision == revision) return@runCatching
                val uploaded = target.uploadGitCredentialConfig(creds, workspaceRoot) { injectSettings.isAutoInjectEnabled(key) }
                // Keep the revision returned under the account lock, not a later writer's revision.
                if (uploaded != null) {
                    injection.signature = signature
                    injection.revision = uploaded
                    FileLogger.i(TAG, "已向远程注入 ${creds.size} 条 git 凭据（$host:$port）")
                }
            }.onFailure { if (it is CancellationException) throw it; FileLogger.w(TAG, "远程 git 凭据注入失败", it) }
        }
    }

    override fun runCommandStream(
        command: String,
        projectPath: String?,
        timeoutMs: Long, execution: ExecutionBinding?
    ): Flow<CommandEvent> = flow {
        val lease = acquireFor(projectPath, execution)
        try { emitAll(streamExec(command, projectPath, timeoutMs, execution, lease.connection)) }
        finally { lease.release() }
    }.flowOn(Dispatchers.IO)

    private fun streamExec(
        command: String,
        projectPath: String?,
        timeoutMs: Long, execution: ExecutionBinding?, target: RemoteSshConnection
    ): Flow<CommandEvent> = channelFlow {
        val effectiveTimeout = timeoutMs.coerceIn(1L, CommandEngine.MAX_TIMEOUT_MS)
        FileLogger.d(TAG, "执行命令(远程流式) cwd=$projectPath timeout=${effectiveTimeout}ms: ${sanitizeCommandForLog(command)}")
        val session = target.startBoundExecSession(buildCdCommand(command, projectPath, execution, target), execution?.sshIdentity)
        val timedOut = AtomicBoolean(false)
        val watchScope = CoroutineScope(Dispatchers.IO + Job())
        val watchdog = watchScope.launch {
            delay(effectiveTimeout)
            if (session.isOpen) {
                timedOut.set(true)
                FileLogger.w(TAG, "命令超时(${effectiveTimeout}ms)已终止: ${sanitizeCommandForLog(command)}")
                runCatching { session.close() }
            }
        }
        // 取消监听挂在当前 job 下、用 awaitCancellation 挂起：父 job 一取消就立刻走到 finally。
        // 不能用 invokeOnCompletion——它只在 job 完成时回调，而命令卡在阻塞读流上时协程停在
        // cancelling 永不完成，钩子便永远不触发，session 也就关不掉（本地引擎踩过同一个坑）。
        val cancellationCloser = CoroutineScope(currentCoroutineContext()).launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                if (session.isOpen) {
                    FileLogger.i(TAG, "命令被取消，关闭 session: ${sanitizeCommandForLog(command)}")
                    runCatching { session.close() }
                }
            }
        }
        try {
            // stdout 与 stderr 并发逐行 emit：本地引擎 redirectErrorStream(true) 是合并语义，
            // 远程 exec 通道两路分离，不读 stderr 会丢掉 `command not found`、编译错误、--progress 等。
            pumpMergedOutput(session) { send(CommandEvent.Line(it)) }
            // sshj 的 exitStatus 在流 EOF 后未必就绪，close 后才保证有值（与同步路径一致）
            runCatching { session.close() }
            val exitCode = session.exitStatus
            watchdog.cancel()
            if (timedOut.get()) {
                send(CommandEvent.Line("[命令执行超时：超过 ${effectiveTimeout}ms 已被强制终止]"))
                send(CommandEvent.Exit(null))
            } else {
                when {
                    exitCode == null -> FileLogger.w(TAG, "命令未收到退出码: ${sanitizeCommandForLog(command)}")
                    exitCode != 0 -> FileLogger.w(TAG, "命令退出码=$exitCode: ${sanitizeCommandForLog(command)}")
                    else -> FileLogger.v(TAG, "命令完成(退出码 0): ${sanitizeCommandForLog(command)}")
                }
                send(CommandEvent.Exit(exitCode))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            watchdog.cancel()
            if (timedOut.get()) {
                send(CommandEvent.Line("[命令执行超时：超过 ${effectiveTimeout}ms 已被强制终止]"))
                send(CommandEvent.Exit(null))
            } else {
                FileLogger.e(TAG, "命令读输出异常(已保留此前输出): ${sanitizeCommandForLog(command)}", e)
                send(CommandEvent.Line("[命令执行异常：${e.message}]"))
                send(CommandEvent.Exit(null))
            }
        } finally {
            cancellationCloser.cancel()
            watchdog.cancel()
            watchScope.cancel()
            runCatching { session.close() }
        }
    }.flowOn(Dispatchers.IO)

    override suspend fun runCommandSync(
        command: String,
        projectPath: String?,
        timeoutMs: Long, execution: ExecutionBinding?
    ): String = withContext(Dispatchers.IO) {
        val lease = acquireFor(projectPath, execution)
        try { execCaptured(command, projectPath, timeoutMs, execution = execution, target = lease.connection).output }
        finally { lease.release() }
    }

    override suspend fun runCommandSyncWithExit(
        command: String,
        projectPath: String?,
        timeoutMs: Long, execution: ExecutionBinding?
    ): CommandResult = withContext(Dispatchers.IO) {
        val lease = acquireFor(projectPath, execution)
        try { execCaptured(command, projectPath, timeoutMs, execution = execution, target = lease.connection) }
        finally { lease.release() }
    }

    override suspend fun runCommandSyncIfReady(
        command: String,
        projectPath: String?,
        timeoutMs: Long, execution: ExecutionBinding?
    ): CommandResult? {
        val profile = execution?.let(profileResolver::forExecution) ?: profileResolver.forWorkspace(projectPath)
        val config = connectionResolver.configForProfile(profile.id) ?: return null
        if (execution != null && config.executionIdentity() != execution.sshIdentity) return null
        val lease = executionConnections.acquireIfReady(config) ?: return null
        return try { execCaptured(command, projectPath, timeoutMs, execution = execution, target = lease.connection) }
        catch (error: CancellationException) { throw error }
        catch (error: Exception) {
            FileLogger.w(TAG, "远程命令执行失败(连接可能已断): ${sanitizeCommandForLog(command)}", error)
            null
        } finally { lease.release() }
    }

    override suspend fun runCommandSyncUnbounded(
        command: String,
        projectPath: String?,
        timeoutMs: Long, execution: ExecutionBinding?
    ): CommandResult = withContext(Dispatchers.IO) {
        val lease = acquireFor(projectPath, execution)
        try { execCaptured(command, projectPath, timeoutMs, unbounded = true, execution = execution, target = lease.connection) }
        finally { lease.release() }
    }

    private suspend fun execCaptured(
        command: String,
        projectPath: String?,
        timeoutMs: Long,
        unbounded: Boolean = false, execution: ExecutionBinding? = null, target: RemoteSshConnection
    ): CommandResult = withContext(Dispatchers.IO) {
        val effectiveTimeout = timeoutMs.coerceIn(1L, CommandEngine.MAX_TIMEOUT_MS)
        FileLogger.d(TAG, "执行命令(远程同步) cwd=$projectPath timeout=${effectiveTimeout}ms: ${sanitizeCommandForLog(command)}")
        val session = target.startBoundExecSession(buildCdCommand(command, projectPath, execution, target), execution?.sshIdentity)
        val output = if (unbounded) BoundedOutput.hardCapped(MAX_UNBOUNDED_CHARS) else BoundedOutput()
        var exitCode: Int? = null
        // Blocking output reads need a cancellation sibling to close the channel before this coroutine can finish.
        val cancellationCloser = CoroutineScope(currentCoroutineContext()).launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { runCatching { session.close() } }
        }
        try {
            coroutineScope {
                val watchdog = launch {
                    delay(effectiveTimeout)
                    if (session.isOpen) {
                        FileLogger.w(TAG, "命令超时(${effectiveTimeout}ms)已终止: ${sanitizeCommandForLog(command)}")
                        runCatching { session.close() }
                    }
                }
                try {
                    // 并发读 stdout/stderr 并按行合并（共用 pumpMergedOutput，与流式路径一致）
                    pumpMergedOutput(session) { line -> output.append("$line\n") }
                } finally {
                    watchdog.cancel()
                }
                // sshj 的 exitStatus 在流 EOF 后未必就绪，close 后才保证有值
                runCatching { session.close() }
                exitCode = session.exitStatus
            }
        } finally {
            cancellationCloser.cancel()
            runCatching { session.close() }
        }
        FileLogger.v(TAG, "命令完成(远程, 退出码 $exitCode，输出 ${output.totalChars} 字符): ${sanitizeCommandForLog(command)}")
        CommandResult(output.build(), exitCode, output.truncated)
    }

    /**
     * 并发读取 [session] 的 stdout 与 stderr，逐行回调 [onLine]（已处理超长行截断）。
     * 本地引擎用 redirectErrorStream(true) 合并两路输出；远程 exec 通道二者分离，
     * 不并发读会把 `command not found`、编译错误、`git clone --progress` 等 stderr 输出静默丢弃。
     * 回调可能从两个协程并发触发，调用方自行保证线程安全（[BoundedOutput.append] 已同步）。
     */
    private suspend fun pumpMergedOutput(
        session: Session.Command,
        onLine: suspend (String) -> Unit
    ) = coroutineScope {
        suspend fun pump(stream: InputStream) {
            val reader = BoundedLineReader(InputStreamReader(stream))
            try {
                while (true) {
                    val line = reader.readLine() ?: break
                    onLine(if (line.truncated) "${line.text}\n$LINE_TRUNCATED_NOTE" else line.text)
                }
            } finally {
                runCatching { reader.close() }
            }
        }
        val stdout = launch { pump(session.inputStream) }
        val stderr = launch { pump(session.errorStream) }
        stdout.join()
        stderr.join()
    }

    override fun isContainerInstalled(): Boolean = connection.isConnected()

    override fun isProvisioned(): Boolean = true

    override fun defaultShell(): String = "/bin/bash"

    override suspend fun ensureInstalled() = connectMutex.withLock {        if (connection.isConnected()) {
            _initProgress.value = ContainerInitState.Ready
            return@withLock
        }
        _initProgress.value = ContainerInitState.InstallingPackages(line = "正在连接 SSH 服务器…")
        try {
            connection.connect()
            _initProgress.value = ContainerInitState.Ready
        } catch (e: Exception) {
            FileLogger.e(TAG, "SSH 连接失败", e)
            val friendly = friendlySshError(e)
            _initProgress.value = ContainerInitState.Failed(friendly)
            throw RuntimeException(friendly, e)
        }
    }

    /** 拼接 cd 到 projectPath 再执行 command 的完整命令；projectPath 为 null 则直接执行。
     *  先 cd 到服务器上的真实工作区路径，再在 `~/workspace` 指向**同一个物理目录**时才切过去，
     *  让 AI 执行 pwd 时看到 ~/workspace。
     *
     *  不能像从前那样先试 `cd ~/workspace`：服务器上那个路径本来就可能是用户自己的真实目录
     *  （建链时 updateWorkspaceSymlink 会跳过真实目录），此时第一条 cd 必然成功，而文件工具走的是
     *  base/<工作区名>——命令与读写作用在两个不同目录。
     *  注入 GIT_CONFIG_GLOBAL 指向 App 管理的 ~/.aharou/gitconfig：
     *  仅当用户开启「自动注入」时该文件存在（含 include 用户全局配置 + includeIf 限定工作区根），
     *  文件不存在时 git 静默跳过——不影响用户在服务器上手动 git。 */
    private fun buildCdCommand(command: String, projectPath: String?, execution: ExecutionBinding?, targetConnection: RemoteSshConnection): String {
        val prefix = "export GIT_CONFIG_GLOBAL=\"\$HOME/.aharou/gitconfig\"; "
        if (execution != null) return prefix + "cd ${shellQuote(execution.executionRoot)} || exit 1; " + command
        if (projectPath == null) return prefix + command
        // cd 失败就不要往下跑了：路径写错时在 $HOME 里执行命令，比直接报错危险得多。
        // 路径用单引号包并转义内部单引号，避免路径含特殊字符时被 shell 拆成别的参数。
        //
        // 目标必须换算成**服务器上的路径**：projectPath 是本地工作区路径（/data/data/.../projects/x），
        // 服务器上没有那个目录，照搬会让每条命令都 exit 1。规则：remoteWorkspacePath/<工作区目录名>，
        // 不存在就建（首次连上去时远程还没这套目录）。
        val target = targetConnection.remoteWorkspaceFor(projectPath)
        val mk = if (target != null) "mkdir -p ${shellQuote(target)} 2>/dev/null; " else ""
        val cdTarget = shellQuote(target ?: projectPath)
        return prefix + mk +
            "cd $cdTarget 2>/dev/null || exit 1; " +
            // 两者物理路径一致时再切到 ~/workspace，只为让 pwd 好看；不一致就留在真实路径。
            "if [ \"\$(cd ~/workspace 2>/dev/null && pwd -P)\" = \"\$(pwd -P)\" ]; then cd ~/workspace; fi; " +
            command
    }

}
