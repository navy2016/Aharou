package com.aharou.feature.agent.domain.container

import com.aharou.feature.agent.domain.execution.executionIdentity
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 连接代际和 exec/SFTP 共用退避，重新创建连接不能重新获得一次认证机会。 */
@Singleton
class SshAuthCooldown @Inject constructor() {
    private class Attempt {
        val mutex = Mutex()
        val credentialMutex = Mutex()
        var config: RemoteConnectionConfig? = null
        var failedAt = 0L
        val credentialRevision = java.util.concurrent.atomic.AtomicLong()
    }
    private val attempts = ConcurrentHashMap<String, Attempt>()

    suspend fun <T> authenticate(config: RemoteConnectionConfig, connect: suspend () -> T): T {
        val identity = config.copy(remoteWorkspacePath = "")
        val attempt = attempts.getOrPut(identity.executionIdentity()) { Attempt() }
        return attempt.mutex.withLock {
            val remaining = if (attempt.config == identity) BACKOFF_MS - (System.currentTimeMillis() - attempt.failedAt) else 0
            if (attempt.failedAt != 0L && remaining > 0) throw SshAuthCooldownException(
                "SSH 认证失败：距上次失败不足 5 分钟，已暂停连接（还需 ${(remaining + 59_999) / 60_000} 分钟）")
            try {
                connect().also { attempt.config = null; attempt.failedAt = 0L }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (isSshAuthFailure(error)) {
                    attempt.config = identity
                    attempt.failedAt = System.currentTimeMillis()
                }
                throw error
            }
        }
    }

    suspend fun <T> withCredentialSync(config: RemoteConnectionConfig, block: suspend () -> T): T =
        attempts.getOrPut(config.copy(remoteWorkspacePath = "").executionIdentity()) { Attempt() }
            .credentialMutex.withLock { block() }

    fun credentialRevision(config: RemoteConnectionConfig): Long =
        attempts[config.copy(remoteWorkspacePath = "").executionIdentity()]?.credentialRevision?.get() ?: 0L

    fun credentialsChanged(config: RemoteConnectionConfig) {
        attempts.getOrPut(config.copy(remoteWorkspacePath = "").executionIdentity()) { Attempt() }.credentialRevision.incrementAndGet()
    }

    companion object { const val BACKOFF_MS = 5 * 60 * 1000L }
}

internal class SshAuthCooldownException(message: String) : IllegalStateException(message)

internal fun isSshAuthFailure(error: Throwable): Boolean =
    friendlySshError(error).contains("认证", ignoreCase = true) || error.message?.contains("auth", ignoreCase = true) == true
