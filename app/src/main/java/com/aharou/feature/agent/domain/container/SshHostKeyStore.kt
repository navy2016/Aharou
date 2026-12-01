package com.aharou.feature.agent.domain.container

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import java.security.MessageDigest
import java.security.PublicKey
import java.util.Base64
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** SSH 主机指纹的持久化存储，key 为 `host:port`。 */
interface SshHostKeyStore {
    fun get(host: String, port: Int): String?
    fun save(host: String, port: Int, fingerprint: String)
    fun remove(host: String, port: Int)
    fun entries(): Map<String, String>
}

private const val PREFS_NAME = "ssh_host_keys"

/** 基于应用私有 SharedPreferences 的实现。 */
@Singleton
class SharedPrefsSshHostKeyStore @Inject constructor(
    @ApplicationContext context: Context
) : SshHostKeyStore {
    private val preferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun key(host: String, port: Int): String = "$host:$port"

    override fun get(host: String, port: Int): String? = preferences.getString(key(host, port), null)

    override fun save(host: String, port: Int, fingerprint: String) {
        preferences.edit().putString(key(host, port), fingerprint).apply()
    }

    override fun remove(host: String, port: Int) {
        preferences.edit().remove(key(host, port)).apply()
    }

    override fun entries(): Map<String, String> = preferences.all.mapNotNull { (key, value) ->
        (value as? String)?.let { key to it }
    }.toMap()
}

/** 计算主机公钥的 SHA-256 指纹，形如 `SHA256:<base64>`，与 ssh-keygen -lf 的格式一致。 */
fun sshHostKeyFingerprint(key: PublicKey): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(key.encoded)
    return "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(digest)
}

/** 主机密钥需要用户确认（首次连接或已保存指纹变化）。changed=false 首次，true 指纹变化。 */
class SshHostKeyPendingException(
    val host: String,
    val port: Int,
    val keyType: String,
    val fingerprint: String,
    val changed: Boolean
) : Exception("SSH 主机密钥需要确认: $host:$port")

@Singleton
class SshHostKeyVerifier @Inject constructor(
    private val store: SshHostKeyStore
) : net.schmizz.sshj.transport.verification.HostKeyVerifier {
    private val lock = Any()
    private val pending = linkedMapOf<Pair<String, Int>, SshHostKeyPendingException>()

    /** sshj 包装校验异常；连接尝试必须自行保存结果，不能消费其他连接的失败。 */
    class Attempt internal constructor(private val verifier: SshHostKeyVerifier) : net.schmizz.sshj.transport.verification.HostKeyVerifier {
        private val pending = java.util.concurrent.atomic.AtomicReference<SshHostKeyPendingException?>()

        override fun findExistingAlgorithms(hostname: String, port: Int): MutableList<String> = mutableListOf()

        override fun verify(hostname: String, port: Int, key: PublicKey): Boolean {
            pending.set(null)
            return try { verifier.verify(hostname, port, key) }
            catch (error: SshHostKeyPendingException) { pending.set(error); throw error }
        }

        fun consumePending(): SshHostKeyPendingException? = pending.getAndSet(null)?.also(verifier::consumeAlert)
    }

    fun forAttempt(): Attempt = Attempt(this)

    /** 全局待确认提醒：任意路径（工作区连接 / 文件层 / 同步 / 测试）撞到未确认指纹都会更新，
     *  由 App 根部「温柔提示」观察，引导用户确认而不是默默失败。 */
    private val _globalPending = MutableStateFlow<SshHostKeyPendingException?>(null)
    val globalPending: StateFlow<SshHostKeyPendingException?> = _globalPending.asStateFlow()

    /** 用户点过「拒绝/暂不」的指纹 → 时间戳；冷却期内不再打扰（按 host:port:fingerprint 去重）。 */
    private val dismissedAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private fun alertKey(e: SshHostKeyPendingException) = "${e.host}:${e.port}:${e.fingerprint}"

    private fun consumeAlert(request: SshHostKeyPendingException) = synchronized(lock) {
        val address = request.host to request.port
        // 本地弹窗只接手本次校验；旧失败晚到时不能清掉新指纹的提醒。
        if (pending[address] === request) pending.remove(address)
        _globalPending.value = pending.values.firstOrNull()
    }

    /** 确认回调绑定实际显示的请求，不能隐式批准并发替换后的队头。 */
    fun confirmGlobalPending(request: SshHostKeyPendingException): Boolean = synchronized(lock) {
        if (_globalPending.value !== request) return@synchronized false
        store.save(request.host, request.port, request.fingerprint)
        consumeAlert(request)
        true
    }

    fun dismissGlobalPending(request: SshHostKeyPendingException) = synchronized(lock) {
        if (_globalPending.value === request) {
            dismissedAt[alertKey(request)] = System.currentTimeMillis()
            consumeAlert(request)
        }
    }

    private companion object {
        const val DISMISS_COOLDOWN_MS = 3 * 60 * 1000L
    }

    override fun findExistingAlgorithms(hostname: String, port: Int): MutableList<String> = mutableListOf()

    override fun verify(hostname: String, port: Int, key: PublicKey): Boolean = synchronized(lock) {
        val fingerprint = sshHostKeyFingerprint(key)
        val saved = store.get(hostname, port)
        val address = hostname to port
        if (saved == fingerprint) {
            pending[address]?.takeIf { it.fingerprint == fingerprint }?.let(::consumeAlert)
            return@synchronized true
        }
        val previous = pending[address]
        val request = previous?.takeIf { it.fingerprint == fingerprint }
            ?: SshHostKeyPendingException(hostname, port, key.algorithm, fingerprint, changed = saved != null)
        if (previous !== request) pending.remove(address)
        val last = dismissedAt[alertKey(request)] ?: 0L
        if (System.currentTimeMillis() - last >= DISMISS_COOLDOWN_MS) pending[address] = request
        _globalPending.value = pending.values.firstOrNull()
        throw request
    }
}
