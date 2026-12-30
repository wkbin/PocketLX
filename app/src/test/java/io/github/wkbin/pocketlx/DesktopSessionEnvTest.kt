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
        assertEquals(
            "/usr/share/vulkan/icd.d/pocketlx_icd.aarch64.json",
            env["VK_ICD_FILENAMES"]
        )
        assertEquals("zink", env["MESA_LOADER_DRIVER_OVERRIDE"])
        assertEquals("zink", env["GALLIUM_DRIVER"])
        assertEquals("1", env["LIBGL_KOPPER_DRI2"])
        assertEquals("@im=pocketlx", env["XMODIFIERS"])
        assertEquals("xim", env["GTK_IM_MODULE"])
        assertEquals("xim", env["QT_IM_MODULE"])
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
}
