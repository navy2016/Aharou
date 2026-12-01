package com.aharou.feature.settings.data

import android.app.Application
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.aharou.core.config.ConfigError
import com.aharou.core.config.ConfigRegistry
import com.aharou.core.config.ConfigValue
import com.aharou.feature.settings.data.repository.GeneralSettingsRepository
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(application = Application::class)
class CompactionTimeoutSettingsTest {
    private lateinit var settings: GeneralSettingsRepository
    private lateinit var registry: ConfigRegistry

    @Before fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        settings = GeneralSettingsRepository(context)
        registry = ConfigRegistry::class.java.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
        ConfigAppFields(context, mockk(relaxed = true), settings, mockk(relaxed = true),
            mockk(relaxed = true), mockk(relaxed = true)).registerInto(registry)
    }

    @Test fun defaultIsTwoMinutesAndIndependentOfFirstByteTimeout() = runBlocking {
        assertEquals(120, settings.compactionTimeoutSec())
        settings.setFirstByteTimeoutSec(600)
        assertEquals(120, settings.compactionTimeoutSec())
    }

    @Test fun configAndUiShareTheSamePersistedSetting() = runBlocking {
        val field = requireNotNull(registry.resolveField("app.compaction_timeout_sec"))
        field.write(ConfigValue.Int(600))
        assertEquals(600, settings.compactionTimeoutSec())
        settings.setCompactionTimeoutSec(0)
        assertEquals(ConfigValue.Int(0), field.read())
        assertEquals(0, GeneralSettingsRepository(RuntimeEnvironment.getApplication()).compactionTimeoutSec())
    }

    @Test fun configRejectsNegativeDeadline() {
        val field = requireNotNull(registry.resolveField("app.compaction_timeout_sec"))
        assertThrows(ConfigError.OutOfRange::class.java) { field.write(ConfigValue.Int(-1)) }
    }
}
