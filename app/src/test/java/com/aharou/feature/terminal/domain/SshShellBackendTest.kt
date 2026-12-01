package com.aharou.feature.terminal.domain

import com.aharou.core.util.FileLogger
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import net.schmizz.sshj.connection.channel.direct.Session
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class SshShellBackendTest {
    @Before fun setUp() { mockkObject(FileLogger); every { FileLogger.w(any(), any(), any()) } returns Unit }
    @After fun tearDown() { unmockkObject(FileLogger) }

    @Test fun eofWithoutCommandMarkerIsNotReportedAsSuccessfulExit() {
        val shell = mockk<Session.Shell>(relaxed = true)
        val releases = AtomicInteger()
        val backend = SshShellBackend(shell) { releases.incrementAndGet() }
        assertEquals(-1, backend.waitForExit())
        backend.close()
        assertEquals(1, releases.get())
        verify(exactly = 1) { shell.close() }
    }

    @Test fun channelFailureStillReleasesItsConnectionOnce() {
        val shell = mockk<Session.Shell>(relaxed = true)
        every { shell.join() } throws java.io.IOException("connection lost")
        val releases = AtomicInteger()
        val backend = SshShellBackend(shell) { releases.incrementAndGet() }
        assertEquals(-1, backend.waitForExit())
        backend.close()
        assertEquals(1, releases.get())
        verify(exactly = 1) { shell.close() }
    }

    @Test fun explicitCloseAndWaiterRaceShareOneResourceRelease() {
        val shell = mockk<Session.Shell>(relaxed = true)
        val closed = CountDownLatch(1)
        val released = CountDownLatch(1)
        every { shell.close() } answers { closed.countDown() }
        every { shell.join() } answers { check(closed.await(5, TimeUnit.SECONDS)) }
        val releases = AtomicInteger()
        val backend = SshShellBackend(shell) { releases.incrementAndGet(); released.countDown() }
        backend.close()
        assertEquals(-1, backend.waitForExit())
        assertTrue(released.await(5, TimeUnit.SECONDS))
        backend.close()
        assertEquals(1, releases.get())
        verify(exactly = 1) { shell.close() }
    }
}
