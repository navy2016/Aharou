package com.aharou.feature.backup.data

import com.aharou.feature.backup.domain.BackupMetadata
import com.aharou.feature.settings.data.repository.GeneralSettingsRepository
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
    private val restore = BackupRestoreSettings(mockk(relaxed = true), mockk(relaxed = true),
        mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
        general, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true))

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
        changes.rollback(IllegalStateException("later section failed"))
        assertEquals(600, seconds)
    }

    @Test fun chatOnlyBackupDoesNotTouchDeadline() = runTest {
        restore.apply(BackupMetadata(82, createdAt = 0, includesAppSettings = false, compactionTimeoutSec = 0),
            BackupRestoreChanges(temporary.newFolder()))
        coVerify(exactly = 0) { general.restoreBackupState(any(), any()) }
    }
}
