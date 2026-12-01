package com.aharou.feature.backup.data

import com.aharou.feature.backup.domain.BackupMetadata
import com.aharou.feature.settings.data.repository.AgentSoundSettingsRepository
import com.aharou.feature.settings.data.repository.CompactionModelSettingsRepository
import com.aharou.feature.settings.data.repository.GeneralSettingsRepository
import com.aharou.feature.settings.data.repository.KeepaliveSettingsRepository
import com.aharou.feature.settings.data.repository.ScreenOnSettingsRepository
import com.aharou.feature.settings.data.repository.ThemeSettingsRepository
import com.aharou.feature.settings.data.repository.VisionModelSettingsRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CompactionTimeoutRestoreTest {
    @get:Rule val temporary = TemporaryFolder()
    private val general = mockk<GeneralSettingsRepository>(relaxed = true)
    private val undo: suspend () -> Unit = {}
    private val theme = mockk<ThemeSettingsRepository> { coEvery { restoreBackupState(any(), any()) } returns undo }
    private val keepalive = mockk<KeepaliveSettingsRepository> { coEvery { restoreBackupState(any(), any()) } returns undo }
    private val screen = mockk<ScreenOnSettingsRepository> { coEvery { restoreBackupState(any(), any()) } returns undo }
    private val sound = mockk<AgentSoundSettingsRepository> { coEvery { restoreBackupState(any(), any()) } returns undo }
    private val vision = mockk<VisionModelSettingsRepository> { coEvery { restoreBackupSelection(any(), any(), any()) } returns undo }
    private val compaction = mockk<CompactionModelSettingsRepository> { coEvery { restoreBackupSelection(any(), any(), any()) } returns undo }
    private val restore = BackupRestoreSettings(mockk(), mockk(), theme, keepalive, screen, sound,
        general, mockk(), vision, compaction, mockk())

    @Test fun appSettingsRestoreIncludesDeadlineAndParticipatesInRollback() = runTest {
        var seconds = 600
        coEvery { general.restoreBackupState(any(), any()) } answers {
            val old = seconds
            seconds = firstArg<Map<String, Any?>>().getValue("compaction_timeout_sec") as Int
            val undo: suspend () -> Unit = { seconds = old }
            undo
        }
        val changes = BackupRestoreChanges(temporary.newFolder())
        restore.apply(BackupMetadata(82, createdAt = 0, includesAppSettings = true, compactionTimeoutSec = 0), changes)
        assertEquals(0, seconds)
        coVerify(exactly = 1) { general.restoreBackupState(match { it["compaction_timeout_sec"] == 0 }, any()) }
        changes.rollback(IllegalStateException("later section failed"))
        assertEquals(600, seconds)
        org.junit.Assert.assertFalse(changes.rollbackFailed)
    }

    @Test fun chatOnlyBackupDoesNotTouchDeadline() = runTest {
        restore.apply(BackupMetadata(82, createdAt = 0, includesAppSettings = false, compactionTimeoutSec = 0),
            BackupRestoreChanges(temporary.newFolder()))
        coVerify(exactly = 0) { general.restoreBackupState(any(), any()) }
    }
}
