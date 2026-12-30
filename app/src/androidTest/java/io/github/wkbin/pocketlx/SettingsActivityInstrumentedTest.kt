package io.github.wkbin.pocketlx

import android.content.Context
import android.content.pm.ShortcutManager
import android.view.View
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.wkbin.pocketlx.settings.GpuRenderMode
import io.github.wkbin.pocketlx.settings.PocketLxSettings
import io.github.wkbin.pocketlx.settings.SettingsActivity
import io.github.wkbin.pocketlx.settings.UiScaleMode
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SettingsActivityInstrumentedTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        PocketLxSettings.setGpuRenderMode(context, GpuRenderMode.ZINK_HARDWARE)
        PocketLxSettings.setUiScaleMode(context, UiScaleMode.AUTO)
        PocketLxSettings.setVerboseSessionLogEnabled(context, false)
    }

    @After
    fun tearDown() {
        PocketLxSettings.setGpuRenderMode(context, GpuRenderMode.ZINK_HARDWARE)
        PocketLxSettings.setUiScaleMode(context, UiScaleMode.AUTO)
        PocketLxSettings.setVerboseSessionLogEnabled(context, false)
    }

    @Test
    fun settingsActivityDisplaysControlsAndPersistsGpuMode() {
        ActivityScenario.launch(SettingsActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                assertNotNull(activity.findViewById<View>(R.id.cardGpuZink))
                assertNotNull(activity.findViewById<View>(R.id.cardGpuZinkSafe))
                assertNotNull(activity.findViewById<View>(R.id.cardGpuSoftware))
                assertNotNull(activity.findViewById<View>(R.id.btnShareLogs))
                assertNotNull(activity.findViewById<View>(R.id.btnPreviewLogs))
                assertNotNull(activity.findViewById<View>(R.id.btnRepairConfig))
                assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.btnLaunchDesktop).visibility)

                activity.findViewById<View>(R.id.cardGpuSoftware).performClick()
                assertEquals(GpuRenderMode.SOFTWARE_LLVMPIPE, PocketLxSettings.getGpuRenderMode(context))
                assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.layoutRestartNotice).visibility)

                activity.findViewById<View>(R.id.cardGpuZink).performClick()
                assertEquals(GpuRenderMode.ZINK_HARDWARE, PocketLxSettings.getGpuRenderMode(context))
            }
        }
    }

    @Test
    fun staticSettingsShortcutIsRegistered() {
        val sm = context.getSystemService(ShortcutManager::class.java)
        assertNotNull(sm)
        val hasShortcut = sm.manifestShortcuts.any { it.id == "pocketlx_settings" }
        assertTrue("Expected manifest shortcut 'pocketlx_settings' to be registered", hasShortcut)
    }
}
