package com.aharou.feature.agent.domain.container

import com.aharou.feature.workspace.domain.remote.RemoteAuth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class SshAuthCooldownTest {
    private val config = RemoteConnectionConfig("example.invalid", username = "user", auth = RemoteAuth.Password("fixture"), remoteWorkspacePath = "/first")

    @Test fun anotherWorkspaceOnTheSameAccountCannotBypassAuthenticationBackoff() = runTest {
        val cooldown = SshAuthCooldown()
        var attempts = 0
        assertTrue(runCatching { cooldown.authenticate(config) { attempts++; throw java.io.IOException("authentication failed") } }.isFailure)
        val error = runCatching { cooldown.authenticate(config.copy(remoteWorkspacePath = "/second")) { attempts++ } }.exceptionOrNull()
        assertTrue(error is SshAuthCooldownException)
        assertEquals(1, attempts)
    }

    @Test fun differentAccountAndCorrectedCredentialsCanAuthenticate() = runTest {
        val cooldown = SshAuthCooldown()
        runCatching { cooldown.authenticate(config) { throw java.io.IOException("authentication failed") } }
        assertEquals("other", cooldown.authenticate(config.copy(username = "other")) { "other" })
        assertEquals("corrected", cooldown.authenticate(config.copy(auth = RemoteAuth.Password("corrected"))) { "corrected" })
    }

    @Test fun transportErrorsAndCancellationDoNotStartAuthenticationCooldown() = runTest {
        val cooldown = SshAuthCooldown()
        runCatching { cooldown.authenticate(config) { throw java.io.IOException("connection refused") } }
        assertEquals(1, cooldown.authenticate(config) { 1 })
        val cancellation = CancellationException("cancel auth")
        assertSame(cancellation, runCatching { cooldown.authenticate(config) { throw cancellation } }.exceptionOrNull())
        assertEquals(2, cooldown.authenticate(config) { 2 })
    }

    @Test fun concurrentAuthenticationWaiterSeesTheFirstFailureBeforeTryingAgain() = runTest {
        val cooldown = SshAuthCooldown()
        val release = CompletableDeferred<Unit>()
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            runCatching { cooldown.authenticate(config) { release.await(); throw java.io.IOException("authentication failed") } }
        }
        var attempts = 0
        val second = async(start = CoroutineStart.UNDISPATCHED) {
            runCatching { cooldown.authenticate(config) { attempts++ } }
        }
        assertFalse(second.isCompleted)
        release.complete(Unit)
        assertTrue(first.await().isFailure)
        assertTrue(second.await().exceptionOrNull() is SshAuthCooldownException)
        assertEquals(0, attempts)
    }

    @Test fun credentialRevisionInvalidatesOtherConnectionsForTheSameAccountOnly() {
        val cooldown = SshAuthCooldown()
        val otherWorkspace = config.copy(remoteWorkspacePath = "/other")
        assertEquals(0L, cooldown.credentialRevision(config))
        cooldown.credentialsChanged(otherWorkspace)
        assertEquals(1L, cooldown.credentialRevision(config))
        assertEquals(0L, cooldown.credentialRevision(config.copy(username = "other")))
        cooldown.credentialsChanged(config)
        assertEquals(2L, cooldown.credentialRevision(otherWorkspace))
    }

    @Test fun credentialUpdatesShareTheAccountLockAcrossWorkspaceConnections() = runTest {
        val cooldown = SshAuthCooldown()
        val release = CompletableDeferred<Unit>()
        val first = async(start = CoroutineStart.UNDISPATCHED) { cooldown.withCredentialSync(config) { release.await() } }
        var entered = false
        val second = async(start = CoroutineStart.UNDISPATCHED) {
            cooldown.withCredentialSync(config.copy(remoteWorkspacePath = "/other")) { entered = true }
        }
        assertFalse(entered)
        assertEquals("independent", cooldown.withCredentialSync(config.copy(host = "second.invalid")) { "independent" })
        release.complete(Unit)
        first.await(); second.await()
        assertTrue(entered)
    }
}
