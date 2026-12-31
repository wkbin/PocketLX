package io.github.wkbin.pocketlx

import io.github.wkbin.pocketlx.rootfs.GuestArch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DesktopSessionEnvTest {

    private fun toEnvMap(envArray: Array<String>): Map<String, String> {
        return envArray.associate { entry ->
            val idx = entry.indexOf('=')
            require(idx > 0) { "Malformed env entry: $entry" }
            entry.substring(0, idx) to entry.substring(idx + 1)
        }
    }

    @Test
    fun buildUbuntuDesktopEnvSetsWaylandZinkIcdAndImeVarsWithoutSoftwareFallback() {
        val session = PocketLxSession("/data/app/liblxloader.so", "/data/user/0/pkg/files/rootfs_ubuntu")
        val env = toEnvMap(session.buildUbuntuDesktopEnv())

        assertEquals("wayland-0", env["WAYLAND_DISPLAY"])
        assertEquals(":0", env["DISPLAY"])
        assertEquals("/tmp", env["XDG_RUNTIME_DIR"])
        assertEquals("/bin/bash", env["SHELL"])
        assertEquals(
            "/usr/share/vulkan/icd.d/pocketlx_icd.aarch64.json",
            env["VK_ICD_FILENAMES"]
        )
        assertEquals("zink", env["MESA_LOADER_DRIVER_OVERRIDE"])
        assertEquals("zink", env["GALLIUM_DRIVER"])
        assertEquals("1", env["LIBGL_KOPPER_DRI2"])
        assertEquals("xcb_egl", env["QT_XCB_GL_INTEGRATION"])
        assertEquals("@im=pocketlx", env["XMODIFIERS"])
        assertEquals("xim", env["GTK_IM_MODULE"])
        assertEquals("xim", env["QT_IM_MODULE"])
        assertEquals("0", env["MOZ_ENABLE_WAYLAND"])
        assertEquals("1", env["MOZ_DISABLE_CONTENT_SANDBOX"])
        assertEquals("1", env["MOZ_DISABLE_RDD_SANDBOX"])
        assertEquals("1", env["MOZ_DISABLE_GMP_SANDBOX"])
        assertEquals("1", env["MOZ_DISABLE_UTILITY_SANDBOX"])
        assertEquals("1", env["MOZ_DISABLE_GPU_SANDBOX"])
        assertEquals("1", env["MOZ_DISABLE_SOCKET_PROCESS_SANDBOX"])
        assertEquals("1", env["MOZ_FAKE_NO_SANDBOX"])
        assertEquals("system", env["MOZ_GTK_TITLEBAR_DECORATION"])
        assertFalse(
            "ZINK_DEBUG must not be forced in XFCE ZINK_HARDWARE mode",
            env.containsKey("ZINK_DEBUG")
        )
        assertFalse(
            "LIBGL_ALWAYS_SOFTWARE must never be present",
            env.containsKey("LIBGL_ALWAYS_SOFTWARE")
        )
    }

    @Test
    fun buildUbuntuDesktopEnvBlocksSoftwareOverrideInExtraEnv() {
        val session = PocketLxSession("/data/app/liblxloader.so", "/data/user/0/pkg/files/rootfs_ubuntu")
        val config = DesktopLaunchConfig(
            extraEnv = mapOf(
                "LIBGL_ALWAYS_SOFTWARE" to "1",
                "GALLIUM_DRIVER" to "llvmpipe",
                "MESA_LOADER_DRIVER_OVERRIDE" to "softpipe",
                "POCKETLX_TEST_EXTRA" to "enabled"
            )
        )
        val env = toEnvMap(session.buildUbuntuDesktopEnv(config))

        assertFalse(env.containsKey("LIBGL_ALWAYS_SOFTWARE"))
        assertEquals("zink", env["GALLIUM_DRIVER"])
        assertEquals("zink", env["MESA_LOADER_DRIVER_OVERRIDE"])
        assertEquals("enabled", env["POCKETLX_TEST_EXTRA"])
        assertTrue(env.containsKey("VK_ICD_FILENAMES"))
    }

    @Test
    fun buildUbuntuDesktopEnvSelectsArchSpecificVulkanIcd() {
        val session = PocketLxSession("/data/app/liblxloader.so", "/data/user/0/pkg/files/rootfs_ubuntu")
        val armEnv = toEnvMap(session.buildUbuntuDesktopEnv(arch = GuestArch.ARM64))
        val amdEnv = toEnvMap(session.buildUbuntuDesktopEnv(arch = GuestArch.AMD64))

        assertEquals("/usr/share/vulkan/icd.d/pocketlx_icd.aarch64.json", armEnv["VK_ICD_FILENAMES"])
        assertEquals("/usr/share/vulkan/icd.d/pocketlx_icd.x86_64.json", amdEnv["VK_ICD_FILENAMES"])
    }

    @Test
    fun buildUbuntuDesktopEnvAppliesIntegerUiScaleWhenGreaterThanOne() {
        val session = PocketLxSession("/data/app/liblxloader.so", "/data/user/0/pkg/files/rootfs_ubuntu")
        val defaultEnv = toEnvMap(session.buildUbuntuDesktopEnv())
        assertFalse(defaultEnv.containsKey("GDK_SCALE"))
        assertFalse(defaultEnv.containsKey("QT_SCALE_FACTOR"))
        assertEquals("24", defaultEnv["XCURSOR_SIZE"])
        assertEquals("Adwaita", defaultEnv["XCURSOR_THEME"])

        val hidpiEnv = toEnvMap(session.buildUbuntuDesktopEnv(DesktopLaunchConfig(uiScale = 2.0f)))
        assertEquals("2", hidpiEnv["GDK_SCALE"])
        assertEquals("1", hidpiEnv["GDK_DPI_SCALE"])
        assertEquals("2", hidpiEnv["QT_SCALE_FACTOR"])
        assertEquals("2", hidpiEnv["ELM_SCALE"])
        assertEquals("48", hidpiEnv["XCURSOR_SIZE"])
        assertEquals("Adwaita", hidpiEnv["XCURSOR_THEME"])

        val midEnv = toEnvMap(session.buildUbuntuDesktopEnv(DesktopLaunchConfig(uiScale = 1.5f)))
        assertEquals("1", midEnv["GDK_SCALE"])
        assertEquals("1.5", midEnv["GDK_DPI_SCALE"])
        assertEquals("1.5", midEnv["QT_SCALE_FACTOR"])
        assertEquals("1.5", midEnv["ELM_SCALE"])
        assertEquals("36", midEnv["XCURSOR_SIZE"])
        assertEquals("Adwaita", midEnv["XCURSOR_THEME"])

        val midKdeEnv = toEnvMap(
            session.buildUbuntuDesktopEnv(
                DesktopLaunchConfig(
                    desktop = io.github.wkbin.pocketlx.rootfs.DesktopEnvironment.KDE,
                    uiScale = 1.5f
                )
            )
        )
        assertEquals("1.5", midKdeEnv["QT_SCALE_FACTOR"])
        assertEquals("36", midKdeEnv["XCURSOR_SIZE"])
        assertEquals("breeze_cursors", midKdeEnv["XCURSOR_THEME"])
    }

    @Test
    fun buildUbuntuDesktopEnvConfiguresKdePlasmaAndNoCompositor() {
        val session = PocketLxSession("/data/app/liblxloader.so", "/data/user/0/pkg/files/rootfs_ubuntu")
        val env = toEnvMap(
            session.buildUbuntuDesktopEnv(
                DesktopLaunchConfig(
                    desktop = io.github.wkbin.pocketlx.rootfs.DesktopEnvironment.KDE,
                    uiScale = 2.0f
                )
            )
        )
        assertEquals("kde", env["POCKETLX_DESKTOP"])
        assertEquals("KDE", env["XDG_CURRENT_DESKTOP"])
        assertEquals("plasma", env["DESKTOP_SESSION"])
        assertEquals("5", env["KDE_SESSION_VERSION"])
        assertEquals("true", env["KDE_FULL_SESSION"])
        assertEquals("1", env["PLASMA_USE_QT_SCALING"])
        assertEquals("0", env["QT_AUTO_SCREEN_SCALE_FACTOR"])
        assertEquals("N", env["KWIN_COMPOSE"])
        assertEquals("basic", env["QSG_RENDER_LOOP"])
        assertFalse(env.containsKey("ZINK_DEBUG"))
        assertFalse(env.containsKey("QT_QUICK_BACKEND"))
        assertEquals("zink", env["GALLIUM_DRIVER"])
        assertEquals("2", env["QT_SCALE_FACTOR"])
        assertEquals("2", env["GDK_SCALE"])
        assertEquals("48", env["XCURSOR_SIZE"])
        assertEquals("breeze_cursors", env["XCURSOR_THEME"])
    }

    @Test
    fun buildUbuntuDesktopEnvSupportsZinkSafeMode() {
        val session = PocketLxSession("/data/app/liblxloader.so", "/data/user/0/pkg/files/rootfs_ubuntu")
        val env = toEnvMap(
            session.buildUbuntuDesktopEnv(
                DesktopLaunchConfig(gpuMode = io.github.wkbin.pocketlx.settings.GpuRenderMode.ZINK_SAFE)
            )
        )
        assertEquals("zink_safe", env["POCKETLX_GPU_MODE"])
        assertEquals("zink", env["GALLIUM_DRIVER"])
        assertEquals("sync", env["ZINK_DEBUG"])
        assertEquals("1", env["MESA_SHADER_CACHE_DISABLE"])
        assertEquals("basic", env["QSG_RENDER_LOOP"])
        assertFalse(env.containsKey("LIBGL_ALWAYS_SOFTWARE"))
    }

    @Test
    fun buildUbuntuDesktopEnvSupportsSoftwareLlvmPipeMode() {
        val session = PocketLxSession("/data/app/liblxloader.so", "/data/user/0/pkg/files/rootfs_ubuntu")
        val env = toEnvMap(
            session.buildUbuntuDesktopEnv(
                DesktopLaunchConfig(gpuMode = io.github.wkbin.pocketlx.settings.GpuRenderMode.SOFTWARE_LLVMPIPE)
            )
        )
        assertEquals("software", env["POCKETLX_GPU_MODE"])
        assertEquals("1", env["LIBGL_ALWAYS_SOFTWARE"])
        assertEquals("llvmpipe", env["GALLIUM_DRIVER"])
        assertEquals("llvmpipe", env["MESA_LOADER_DRIVER_OVERRIDE"])
        assertFalse(env.containsKey("ZINK_DEBUG"))
        assertFalse(env.containsKey("VK_ICD_FILENAMES"))
        assertFalse(env.containsKey("LIBGL_KOPPER_DRI2"))
    }

    @Test
    fun buildUbuntuDesktopEnvConfiguresDeepinDde() {
        val session = PocketLxSession("/data/app/liblxloader.so", "/data/user/0/pkg/files/rootfs_deepin")
        val env = toEnvMap(
            session.buildUbuntuDesktopEnv(
                DesktopLaunchConfig(
                    desktop = io.github.wkbin.pocketlx.rootfs.DesktopEnvironment.DDE,
                    uiScale = 1.5f
                )
            )
        )
        assertEquals("dde", env["POCKETLX_DESKTOP"])
        assertEquals("Deepin", env["XDG_CURRENT_DESKTOP"])
        assertEquals("deepin", env["DESKTOP_SESSION"])
        assertEquals("true", env["DDE_SESSION"])
        assertEquals("xcb", env["QT_QPA_PLATFORM"])
        assertEquals("0", env["QT_AUTO_SCREEN_SCALE_FACTOR"])
        assertEquals("1.5", env["QT_SCALE_FACTOR"])
    }
}
