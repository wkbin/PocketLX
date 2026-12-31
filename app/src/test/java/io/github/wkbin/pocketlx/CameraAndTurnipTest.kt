package io.github.wkbin.pocketlx

import io.github.wkbin.pocketlx.camera.HostCameraBridge
import io.github.wkbin.pocketlx.container.ContainerDistro
import io.github.wkbin.pocketlx.container.LinuxContainer
import io.github.wkbin.pocketlx.display.GpuDiagnostics
import io.github.wkbin.pocketlx.rootfs.DesktopEnvironment
import io.github.wkbin.pocketlx.settings.GpuRenderMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CameraAndTurnipTest {

    private fun toEnvMap(envArray: Array<String>): Map<String, String> =
        envArray.associate { entry ->
            val idx = entry.indexOf('=')
            entry.substring(0, idx) to entry.substring(idx + 1)
        }

    @Test
    fun cameraRotationAndOutputSelectionWork() {
        assertEquals(90, HostCameraBridge.computeFrameRotation(isFront = false, sensorOrientation = 90, displayRotationDeg = 0))
        assertEquals(0, HostCameraBridge.computeFrameRotation(isFront = false, sensorOrientation = 90, displayRotationDeg = 90))
        assertEquals(270, HostCameraBridge.computeFrameRotation(isFront = true, sensorOrientation = 270, displayRotationDeg = 0))
        assertEquals(0, HostCameraBridge.computeFrameRotation(isFront = true, sensorOrientation = 270, displayRotationDeg = 90))

        val sizes = listOf(320 to 240, 640 to 480, 1280 to 720, 1920 to 1080, 3840 to 2160)
        assertEquals(1280 to 720, HostCameraBridge.pickBestOutputSize(sizes, 1000, 600))
        assertEquals(640 to 480, HostCameraBridge.pickBestOutputSize(sizes, 640, 480))
        assertEquals(1920 to 1080, HostCameraBridge.pickBestOutputSize(sizes, 3000, 2000))
        assertNull(HostCameraBridge.pickBestOutputSize(emptyList(), 640, 480))

        val fpsRanges = listOf(7 to 15, 15 to 30, 30 to 30, 15 to 60)
        assertEquals(15 to 30, HostCameraBridge.pickBestFpsRange(fpsRanges))
        assertNull(HostCameraBridge.pickBestFpsRange(emptyList()))
    }

    @Test
    fun linuxContainerPersistsCameraAndTurnipMode() {
        val c = LinuxContainer(
            id = "ub-cam0001",
            name = "Snapdragon Lab",
            distro = ContainerDistro.UBUNTU,
            osVersion = "24.04",
            desktop = DesktopEnvironment.KDE,
            gpuMode = GpuRenderMode.TURNIP_ADRENO,
            cameraEnabled = true
        )
        val parsed = LinuxContainer.fromJson(c.toJson())
        assertEquals(c, parsed)
        assertEquals(GpuRenderMode.TURNIP_ADRENO, parsed!!.gpuMode)
        assertTrue(parsed.cameraEnabled)

        val legacy = """
            {"id":"ub-old","name":"Old","distro":"ubuntu","osVersion":"24.04","desktop":"xfce"}
        """.trimIndent()
        val parsedLegacy = LinuxContainer.fromJson(legacy)!!
        assertFalse(parsedLegacy.cameraEnabled)
        assertEquals(GpuRenderMode.ZINK_HARDWARE, parsedLegacy.gpuMode)
    }

    @Test
    fun gpuDiagnosticsDetectsAdrenoAndTurnipIcd() {
        assertTrue(GpuDiagnostics.isQualcommAdreno("SM8650"))
        assertTrue(GpuDiagnostics.isQualcommAdreno("qcom", "Qualcomm", "Adreno (TM) 750"))
        assertTrue(GpuDiagnostics.isQualcommAdreno("unknown", "", "Adreno 710"))
        assertFalse(GpuDiagnostics.isQualcommAdreno("MT6991", "ARM", "Mali-G925"))

        val root = Files.createTempDirectory("plx_turnip_test").toFile()
        try {
            assertNull(GpuDiagnostics.findTurnipIcdInRootfs(root))
            val icd = File(root, "usr/share/vulkan/icd.d/freedreno_icd.aarch64.json")
            icd.parentFile!!.mkdirs()
            icd.writeText("""{"ICD":{"library_path":"libvulkan_freedreno.so"}}""")
            assertEquals(
                "/usr/share/vulkan/icd.d/freedreno_icd.aarch64.json",
                GpuDiagnostics.findTurnipIcdInRootfs(root)
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun sessionEnvConfiguresTurnipAdrenoMode() {
        val session = PocketLxSession("/data/app/liblxloader.so", "/data/user/0/pkg/files/rootfs")
        val env = toEnvMap(
            session.buildUbuntuDesktopEnv(
                DesktopLaunchConfig(
                    gpuMode = GpuRenderMode.TURNIP_ADRENO,
                    turnipIcdPath = "/usr/share/vulkan/icd.d/freedreno_icd.aarch64.json"
                )
            )
        )
        assertEquals("turnip", env["POCKETLX_GPU_MODE"])
        assertEquals("/usr/share/vulkan/icd.d/freedreno_icd.aarch64.json", env["VK_ICD_FILENAMES"])
        assertEquals("noconform", env["TU_DEBUG"])
        assertEquals("zink", env["GALLIUM_DRIVER"])
        assertEquals("zink", env["MESA_LOADER_DRIVER_OVERRIDE"])
        assertEquals("1", env["LIBGL_KOPPER_DRI2"])
        assertFalse(env.containsKey("LIBGL_ALWAYS_SOFTWARE"))
    }
}
