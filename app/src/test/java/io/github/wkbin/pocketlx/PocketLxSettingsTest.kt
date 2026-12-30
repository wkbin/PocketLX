package io.github.wkbin.pocketlx

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.wkbin.pocketlx.display.DesktopResolutionScaler
import io.github.wkbin.pocketlx.onboarding.DiagnosticsExporter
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
    }

    @Test
    fun resolutionScalerHonorsUiScaleOverride() {
        val forced1x = DesktopResolutionScaler.compute(2198, 1002, 480, uiScaleOverride = 1)
        assertEquals(1, forced1x.uiScale)
        assertEquals(96, forced1x.xftDpi)

        val forced2x = DesktopResolutionScaler.compute(1280, 720, 160, uiScaleOverride = 2)
        assertEquals(2, forced2x.uiScale)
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
