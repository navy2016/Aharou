package com.aharou.feature.agent.domain.container

import com.aharou.core.util.FileLogger
import com.aharou.feature.agent.domain.execution.ExecutionBinding
import com.aharou.feature.agent.domain.execution.executionIdentity
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Selected UI connections and execution connections have independent lifetimes. */
@Singleton
class ExecutionSshConnections internal constructor(
    private val create: () -> RemoteSshConnection,
    private val resolve: suspend (String) -> RemoteConnectionConfig?,
    private val scope: CoroutineScope,
    private val idleMillis: Long = 60_000L,
    private val cleanupDispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.IO
) {
    @Inject constructor(selected: RemoteSshConnection, configurations: ActiveRemoteConnectionResolver, bootstrap: RemoteBootstrapSync) :
        this({ selected.newTargetConnection().also { it.setOnBeforeDisconnect { target -> bootstrap.pullShared(target) } } },
            configurations::configForProfile, CoroutineScope(SupervisorJob() + Dispatchers.IO))

    internal class Entry(val config: RemoteConnectionConfig, val connection: RemoteSshConnection, val generation: Long) {
        val connectLock = Mutex()
        @Volatile var connected = false
        var users = 0
        var retired = false
        var idleJob: Job? = null
        var idleToken: Any? = null
    }

    class Lease internal constructor(private val pool: ExecutionSshConnections, internal val entry: Entry) {
        val connection: RemoteSshConnection get() = entry.connection
        val generation: Long get() = entry.generation
        internal var released = false
        suspend fun release() = pool.release(this)
    }

    private val lock = Any()
    private val entries = mutableMapOf<String, Entry>()
    private var generation = 0L
    private val _activeUses = MutableStateFlow(0)
    val activeUses = _activeUses.asStateFlow()

    private suspend fun configuration(binding: ExecutionBinding): RemoteConnectionConfig {
        if (binding.mode != "REMOTE_SSH") throw IOException("Execution is not remote SSH")
        val config = resolve(binding.profileId) ?: throw IOException("SSH profile is not configured")
        if (config.executionIdentity() != binding.sshIdentity) throw IOException("SSH execution identity changed; start a new task")
        return config
    }

    suspend fun acquire(binding: ExecutionBinding): Lease {
        val config = configuration(binding)
        val lease = acquire(config)
        try {
            // Settings can change while authentication is suspended; do not publish an obsolete target.
            if (configuration(binding) != config) {
                synchronized(lock) { retireLocked(lease.entry) }
                throw IOException("SSH configuration changed during connection")
            }
            return lease
        } catch (error: Throwable) {
            lease.release()
            throw error
        }
    }

    suspend fun acquire(config: RemoteConnectionConfig): Lease {
        currentCoroutineContext().ensureActive()
        val entry = synchronized(lock) {
            val key = config.executionIdentity()
            val current = entries[key]
            val chosen = if (current != null && current.config == config && (!current.connected || current.connection.isConnected())) current else {
                current?.let { retireLocked(it) }
                Entry(config, create(), ++generation).also { entries[key] = it }
            }
            chosen.idleJob?.cancel()
            chosen.idleToken = null
            chosen.users++
            _activeUses.value++
            chosen
        }
        val lease = Lease(this, entry)
        try {
            entry.connectLock.withLock {
                if (synchronized(lock) { entry.retired }) throw IOException("SSH connection was replaced")
                if (!entry.connected) {
                    try {
                        entry.connection.connect(entry.config)
                        entry.connected = true
                    } catch (error: Throwable) {
                        synchronized(lock) { retireLocked(entry) }
                        throw error
                    }
                } else if (!entry.connection.isConnected()) {
                    synchronized(lock) { retireLocked(entry) }
                    throw IOException("SSH connection was interrupted")
                }
            }
            currentCoroutineContext().ensureActive()
            return lease
        } catch (error: Throwable) {
            // A cancelled waiter owns only its reference, not another caller's in-flight authentication.
            lease.release()
            throw error
        }
    }

    suspend fun acquireIfReady(config: RemoteConnectionConfig): Lease? = synchronized(lock) {
        val entry = entries[config.executionIdentity()]
            ?.takeIf { it.config == config && it.connected && it.connection.isConnected() } ?: return@synchronized null
        entry.idleJob?.cancel()
        entry.idleToken = null
        entry.users++
        _activeUses.value++
        Lease(this, entry)
    }

    internal fun snapshot(binding: ExecutionBinding): SftpConnectionSnapshot? = synchronized(lock) {
        entries[binding.sshIdentity]?.connection?.fileAccessSnapshot
    }

    suspend fun prepare(binding: ExecutionBinding) = withConnection(binding) { Unit }

    suspend fun <T> withConnection(binding: ExecutionBinding, block: suspend (RemoteSshConnection) -> T): T {
        val lease = acquire(binding)
        return try { block(lease.connection) } finally { lease.release() }
    }

    private fun retireLocked(entry: Entry) {
        if (entry.retired) return
        entry.retired = true
        entry.idleJob?.cancel()
        entry.idleToken = null
        val key = entry.config.executionIdentity()
        if (entries[key] === entry) entries.remove(key)
        if (entry.users == 0) scope.launch { disconnect(entry) }
    }

    private suspend fun release(lease: Lease) {
        val close = synchronized(lock) {
            if (lease.released) return@synchronized false
            lease.released = true
            val entry = lease.entry
            entry.users--
            _activeUses.value--
            if (entry.users != 0) return@synchronized false
            if (entry.retired) return@synchronized true
            val token = Any()
            entry.idleToken = token
            entry.idleJob = scope.launch {
                delay(idleMillis)
                val expired = synchronized(lock) {
                    if (entry.users != 0 || entry.idleToken !== token) false else {
                        entry.retired = true
                        val key = entry.config.executionIdentity()
                        if (entries[key] === entry) entries.remove(key)
                        true
                    }
                }
                if (expired) disconnect(entry)
            }
            false
        }
        if (close) disconnect(lease.entry)
    }

    private suspend fun disconnect(entry: Entry) = withContext(NonCancellable + cleanupDispatcher) {
        try { entry.connection.disconnect() }
        catch (error: Exception) { FileLogger.w("ExecutionSsh", "SSH connection cleanup failed: generation=${entry.generation}", error) }
    }
}
