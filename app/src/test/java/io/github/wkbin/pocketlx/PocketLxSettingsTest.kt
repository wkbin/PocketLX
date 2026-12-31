package io.github.wkbin.pocketlx

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.wkbin.pocketlx.display.DesktopResolutionScaler
import io.github.wkbin.pocketlx.extdisplay.ExternalDisplayMode
import io.github.wkbin.pocketlx.onboarding.DiagnosticsExporter
import io.github.wkbin.pocketlx.settings.AppLanguage
import io.github.wkbin.pocketlx.settings.CapsLockRemap
import io.github.wkbin.pocketlx.settings.DesktopMenuTrigger
import io.github.wkbin.pocketlx.settings.GpuRenderMode
import io.github.wkbin.pocketlx.settings.PocketLxSettings
import io.github.wkbin.pocketlx.settings.UiScaleMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PocketLxSettingsTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences(PocketLxSettings.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    @Test
    fun defaultsAndPersistenceWork() {
        assertEquals(GpuRenderMode.ZINK_HARDWARE, PocketLxSettings.getGpuRenderMode(context))
        assertEquals(UiScaleMode.AUTO, PocketLxSettings.getUiScaleMode(context))
        assertFalse(PocketLxSettings.isVerboseSessionLogEnabled(context))

        PocketLxSettings.setGpuRenderMode(context, GpuRenderMode.ZINK_SAFE)
        PocketLxSettings.setUiScaleMode(context, UiScaleMode.SCALE_1X)
        PocketLxSettings.setVerboseSessionLogEnabled(context, true)

        assertEquals(GpuRenderMode.ZINK_SAFE, PocketLxSettings.getGpuRenderMode(context))
        assertEquals(UiScaleMode.SCALE_1X, PocketLxSettings.getUiScaleMode(context))
        assertTrue(PocketLxSettings.isVerboseSessionLogEnabled(context))

        PocketLxSettings.setGpuRenderMode(context, GpuRenderMode.SOFTWARE_LLVMPIPE)
        assertEquals(GpuRenderMode.SOFTWARE_LLVMPIPE, PocketLxSettings.getGpuRenderMode(context))

        PocketLxSettings.setUiScaleMode(context, UiScaleMode.SCALE_1_5X)
        assertEquals(UiScaleMode.SCALE_1_5X, PocketLxSettings.getUiScaleMode(context))

        assertFalse(PocketLxSettings.isAutoStartLastContainerEnabled(context))
        assertEquals(DesktopMenuTrigger.BUTTON, PocketLxSettings.getDesktopMenuTrigger(context))
        assertEquals(null, PocketLxSettings.getLastContainerId(context))

        PocketLxSettings.setAutoStartLastContainerEnabled(context, true)
        PocketLxSettings.setDesktopMenuTrigger(context, DesktopMenuTrigger.THREE_FINGER)
        PocketLxSettings.setLastContainerId(context, "ubuntu-legacy")
        assertTrue(PocketLxSettings.isAutoStartLastContainerEnabled(context))
        assertEquals(DesktopMenuTrigger.THREE_FINGER, PocketLxSettings.getDesktopMenuTrigger(context))
        assertEquals("ubuntu-legacy", PocketLxSettings.getLastContainerId(context))

        PocketLxSettings.setDesktopMenuTrigger(context, DesktopMenuTrigger.BOTH)
        assertEquals(DesktopMenuTrigger.BOTH, PocketLxSettings.getDesktopMenuTrigger(context))
        PocketLxSettings.setLastContainerId(context, null)
        assertEquals(null, PocketLxSettings.getLastContainerId(context))

        assertTrue(PocketLxSettings.isAutoCheckUpdatesEnabled(context))
        PocketLxSettings.setAutoCheckUpdatesEnabled(context, false)
        assertFalse(PocketLxSettings.isAutoCheckUpdatesEnabled(context))

        assertEquals(AppLanguage.SYSTEM, PocketLxSettings.getAppLanguage(context))
        PocketLxSettings.setAppLanguage(context, AppLanguage.EN)
        assertEquals(AppLanguage.EN, PocketLxSettings.getAppLanguage(context))
        PocketLxSettings.setAppLanguage(context, AppLanguage.ZH)
        assertEquals(AppLanguage.ZH, PocketLxSettings.getAppLanguage(context))
        PocketLxSettings.setAppLanguage(context, AppLanguage.SYSTEM)
        assertEquals(AppLanguage.SYSTEM, PocketLxSettings.getAppLanguage(context))

        // External display & peripheral preferences
        assertEquals(ExternalDisplayMode.TOUCHPAD_CONTROLLER, PocketLxSettings.getExternalDisplayMode(context))
        assertTrue(PocketLxSettings.isAutoPointerCaptureEnabled(context))
        assertEquals(1.0f, PocketLxSettings.getMousePointerSpeed(context), 0.001f)
        assertFalse(PocketLxSettings.isNaturalScrollEnabled(context))
        assertTrue(PocketLxSettings.isPhysicalBackAsEscEnabled(context))
        assertEquals(CapsLockRemap.NONE, PocketLxSettings.getCapsLockRemap(context))

        PocketLxSettings.setExternalDisplayMode(context, ExternalDisplayMode.MIRROR_OR_INDEPENDENT)
        PocketLxSettings.setAutoPointerCaptureEnabled(context, false)
        PocketLxSettings.setMousePointerSpeed(context, 9.0f) // clamped to 2.5f
        PocketLxSettings.setNaturalScrollEnabled(context, true)
        PocketLxSettings.setPhysicalBackAsEscEnabled(context, false)
        PocketLxSettings.setCapsLockRemap(context, CapsLockRemap.SUPER)

        assertEquals(ExternalDisplayMode.MIRROR_OR_INDEPENDENT, PocketLxSettings.getExternalDisplayMode(context))
        assertFalse(PocketLxSettings.isAutoPointerCaptureEnabled(context))
        assertEquals(2.5f, PocketLxSettings.getMousePointerSpeed(context), 0.001f)
        assertTrue(PocketLxSettings.isNaturalScrollEnabled(context))
        assertFalse(PocketLxSettings.isPhysicalBackAsEscEnabled(context))
        assertEquals(CapsLockRemap.SUPER, PocketLxSettings.getCapsLockRemap(context))

        PocketLxSettings.setMousePointerSpeed(context, 0.1f) // clamped to 0.5f
        assertEquals(0.5f, PocketLxSettings.getMousePointerSpeed(context), 0.001f)
    }

    @Test
    fun resolutionScalerHonorsUiScaleOverride() {
        val forced1x = DesktopResolutionScaler.compute(2198, 1002, 480, uiScaleOverride = 1.0f)
        assertEquals(1.0f, forced1x.uiScale, 0.001f)
        assertEquals(96, forced1x.xftDpi)

        val forced15x = DesktopResolutionScaler.compute(1280, 720, 160, uiScaleOverride = 1.5f)
        assertEquals(1.5f, forced15x.uiScale, 0.001f)
        assertEquals(144, forced15x.xftDpi)

        val forced2x = DesktopResolutionScaler.compute(1280, 720, 160, uiScaleOverride = 2.0f)
        assertEquals(2.0f, forced2x.uiScale, 0.001f)
        assertEquals(96, forced2x.xftDpi)
    }

    @Test
    fun diagnosticsReportIncludesSettingsSection() {
        PocketLxSettings.setGpuRenderMode(context, GpuRenderMode.ZINK_SAFE)
        PocketLxSettings.setUiScaleMode(context, UiScaleMode.SCALE_2X)
        PocketLxSettings.setVerboseSessionLogEnabled(context, true)

        val tmpRootfs = File(context.cacheDir, "test_rootfs").apply { mkdirs() }
        val report = DiagnosticsExporter.buildDiagnosticsReport(context, tmpRootfs, """{"backend":"vulkan"}""")

        assertTrue(report.contains("=== PocketLX Settings ==="))
        assertTrue(report.contains("gpuMode: zink_safe"))
        assertTrue(report.contains("uiScaleMode: 2x"))
        assertTrue(report.contains("verboseSessionLog: true"))
        assertTrue(report.contains("=== Recent Process Exit Reasons ==="))
    }
}
