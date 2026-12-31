package io.github.wkbin.pocketlx

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import io.github.wkbin.pocketlx.container.ContainerDistro
import io.github.wkbin.pocketlx.container.ContainerProcessMonitor
import io.github.wkbin.pocketlx.container.CustomMountSpec
import io.github.wkbin.pocketlx.container.LinuxContainer
import io.github.wkbin.pocketlx.display.DesktopSurfaceController
import io.github.wkbin.pocketlx.input.InputBridge
import io.github.wkbin.pocketlx.input.InputTouchMode
import io.github.wkbin.pocketlx.input.VirtualTrackpadOverlay
import io.github.wkbin.pocketlx.rootfs.DesktopEnvironment
import io.github.wkbin.pocketlx.storage.SharedStorageHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ContainerMonitorAndMountsTest {

    private fun findChipByText(root: View, label: String): TextView? {
        if (root is TextView && root.text?.toString() == label) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                findChipByText(root.getChildAt(i), label)?.let { return it }
            }
        }
        return null
    }

    @Test
    fun processMonitorParsersHandleSpacesAndParensAndStripLoader() {
        val statusText = """
            Name:	Web Content (foo)
            State:	S (sleeping)
            PPid:	1234
            VmRSS:	  245760 kB
            Threads:	18
        """.trimIndent()
        val parsed = ContainerProcessMonitor.parseProcStatus(statusText)
        assertEquals("Web Content (foo)", parsed.name)
        assertEquals("S", parsed.state)
        assertEquals(1234, parsed.ppid)
        assertEquals(245760L, parsed.vmRssKb)
        assertEquals(18, parsed.threads)

        // utime=120, stime=35 after ')' even when comm contains spaces and nested parens
        val statText = "5678 (my app (v2)) S 1234 5678 5678 0 -1 4194304 100 0 0 0 120 35 0 0 20 0 4 0 99999 0 0"
        assertEquals(155L, ContainerProcessMonitor.parseProcStatCpuTicks(statText))

        val envBytes = "__POCKETLX_ROOTFS=/data/files/c1\u0000__POCKETLX_ELF=/usr/bin/firefox\u0000FOO=bar=baz\u0000"
            .toByteArray(Charsets.UTF_8)
        val env = ContainerProcessMonitor.parseProcEnviron(envBytes)
        assertEquals("/data/files/c1", env["__POCKETLX_ROOTFS"])
        assertEquals("/usr/bin/firefox", env["__POCKETLX_ELF"])
        assertEquals("bar=baz", env["FOO"])

        val memInfo = "MemTotal:       15728640 kB\nMemFree:         1024000 kB\nMemAvailable:    6291456 kB\n"
        assertEquals(15728640L to 6291456L, ContainerProcessMonitor.parseMemInfo(memInfo))

        val cmdBytes = "/data/app/liblxloader.so\u0000--rootfs\u0000/data/files/c1\u0000/usr/bin/python3\u0000app.py\u0000"
            .toByteArray(Charsets.UTF_8)
        val (name, cmd) = ContainerProcessMonitor.formatGuestCommand(env, cmdBytes, "liblxloader.so")
        assertEquals("python3", name)
        assertEquals("/usr/bin/python3 app.py", cmd)

        // Prefix collision check: /data/files/rootfs must NOT match /data/files/rootfs_ubuntu
        val otherCmd = "/data/app/liblxloader.so\u0000--rootfs\u0000/data/files/rootfs_ubuntu\u0000/bin/bash\u0000"
            .toByteArray(Charsets.UTF_8)
        assertFalse(
            ContainerProcessMonitor.matchesContainerRoot(
                env = emptyMap(),
                cmdBytes = otherCmd,
                canonicalRoot = "/data/files/rootfs",
                absoluteRoot = "/data/files/rootfs"
            )
        )
        assertTrue(
            ContainerProcessMonitor.matchesContainerRoot(
                env = emptyMap(),
                cmdBytes = otherCmd,
                canonicalRoot = "/data/files/rootfs_ubuntu",
                absoluteRoot = "/data/files/rootfs_ubuntu"
            )
        )
    }

    @Test
    fun customMountsSerializeValidateAndPropagateToSessionEnv() {
        assertTrue(LinuxContainer.isValidCustomGuestPath("/mnt/work"))
        assertTrue(LinuxContainer.isValidCustomGuestPath("/root/projects"))
        assertFalse(LinuxContainer.isValidCustomGuestPath("/"))
        assertFalse(LinuxContainer.isValidCustomGuestPath("/etc"))
        assertFalse(LinuxContainer.isValidCustomGuestPath("/etc/nginx"))
        assertFalse(LinuxContainer.isValidCustomGuestPath("/proc/self"))
        assertFalse(LinuxContainer.isValidCustomGuestPath("/dev/shm"))
        assertFalse(LinuxContainer.isValidCustomGuestPath("/usr/local"))
        assertFalse(LinuxContainer.isValidCustomGuestPath("/mnt/sdcard"))
        assertFalse(LinuxContainer.isValidCustomGuestPath("/mnt/sdcard/Download"))
        assertFalse(LinuxContainer.isValidCustomGuestPath("/mnt/a=b"))

        val overflowMounts = (1..20).map { i ->
            CustomMountSpec("/storage/emulated/0/Dir$i", "/mnt/d$i")
        }
        val cappedEnv = LinuxContainer(
            id = "ar-cap",
            name = "Cap Test",
            distro = ContainerDistro.ARCH,
            osVersion = "Rolling",
            desktop = DesktopEnvironment.NONE,
            customMounts = overflowMounts
        ).buildCustomMountsEnvValue()
        assertEquals(LinuxContainer.MAX_CUSTOM_MOUNTS, cappedEnv.lines().size)

        val c = LinuxContainer(
            id = "ar-aabbccdd",
            name = "Arch Dev",
            distro = ContainerDistro.ARCH,
            osVersion = "Rolling",
            desktop = DesktopEnvironment.NONE,
            customMounts = listOf(
                CustomMountSpec("/storage/emulated/0/Documents/Work", "/mnt/work"),
                CustomMountSpec("/storage/emulated/0/Code/", "/root/code/"),
                CustomMountSpec("/storage/emulated/0/Bad", "/etc/shadow")
            )
        )
        val parsed = LinuxContainer.fromJson(c.toJson())
        assertNotNull(parsed)
        assertEquals(2, parsed!!.customMounts.size)
        assertEquals("/mnt/work", parsed.customMounts[0].guestPath)
        assertEquals("/root/code", parsed.customMounts[1].guestPath)

        val envVal = parsed.buildCustomMountsEnvValue()
        assertEquals(
            "/mnt/work=/storage/emulated/0/Documents/Work\n/root/code=/storage/emulated/0/Code",
            envVal
        )

        val session = PocketLxSession("/lib/liblxloader.so", "/data/rootfs")
        val launchEnv = session.buildUbuntuDesktopEnv(
            DesktopLaunchConfig(customMountsEnv = envVal)
        )
        assertTrue(launchEnv.contains("__POCKETLX_MOUNTS=$envVal"))

        assertEquals(
            "/storage/emulated/0/Documents/Work",
            SharedStorageHelper.resolveDocumentIdToHostPath("primary:Documents/Work")
        )
        assertEquals(
            "/storage/emulated/0/Documents/MyApp",
            SharedStorageHelper.resolveDocumentIdToHostPath("home:MyApp")
        )
        assertEquals(
            "/storage/1234-5678/Projects",
            SharedStorageHelper.resolveDocumentIdToHostPath("1234-5678:Projects")
        )
        assertNull(SharedStorageHelper.resolveDocumentIdToHostPath("primary:../escape"))
    }

    @Test
    fun shortcutBarTogglesVisibilityAndSyncsTouchMode() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        ctx.getSharedPreferences(VirtualTrackpadOverlay.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()

        val overlay = VirtualTrackpadOverlay(ctx)
        val controller = DesktopSurfaceController(ctx)
        val injectedKeys = mutableListOf<Triple<Int, Boolean, Int>>()
        overlay.keyEventListenerForTest = { code, pressed, mods ->
            injectedKeys.add(Triple(code, pressed, mods))
        }
        val bridge = InputBridge.withSink(object : InputBridge.InputSink {
            override fun injectPointer(
                displayId: Int, x: Float, y: Float, dx: Float, dy: Float,
                buttons: Int, vscroll: Float, hscroll: Float, isRelative: Boolean
            ) = Unit
            override fun injectKey(linuxKeycode: Int, pressed: Boolean, modifiers: Int) = Unit
        })
        overlay.bind(controller, bridge)

        assertFalse(overlay.isShortcutBarVisible())
        overlay.setShortcutBarVisible(true)
        assertTrue(overlay.isShortcutBarVisible())

        // Shortcut bar should contain combo chips and touch mode toggle
        val btnCtrlC = findChipByText(overlay, "^C")
        val btnAltTab = findChipByText(overlay, "Alt+Tab")
        assertNotNull(btnCtrlC)
        assertNotNull(btnAltTab)
        assertNotNull(findChipByText(overlay, "F11"))

        // With sticky Ctrl active, tapping Alt+Tab must clear Ctrl first and emit a clean Alt+Tab sequence
        findChipByText(overlay, "Ctrl")!!.performClick()
        assertEquals(io.github.wkbin.pocketlx.input.KeycodeMap.MOD_CTRL, bridge.stickyModifierMask)
        injectedKeys.clear()
        btnAltTab!!.performClick()
        assertEquals(0, bridge.stickyModifierMask)
        assertEquals(
            listOf(
                Triple(io.github.wkbin.pocketlx.input.KeycodeMap.KEY_LEFTCTRL, false, 0),
                Triple(io.github.wkbin.pocketlx.input.KeycodeMap.KEY_LEFTALT, true, io.github.wkbin.pocketlx.input.KeycodeMap.MOD_ALT),
                Triple(io.github.wkbin.pocketlx.input.KeycodeMap.KEY_TAB, true, io.github.wkbin.pocketlx.input.KeycodeMap.MOD_ALT),
                Triple(io.github.wkbin.pocketlx.input.KeycodeMap.KEY_TAB, false, io.github.wkbin.pocketlx.input.KeycodeMap.MOD_ALT),
                Triple(io.github.wkbin.pocketlx.input.KeycodeMap.KEY_LEFTALT, false, 0)
            ),
            injectedKeys
        )

        val prev = overlay.getTouchMode()
        val next = overlay.toggleTouchMode()
        assertEquals(
            if (prev == InputTouchMode.TRACKPAD) InputTouchMode.DIRECT_TOUCH else InputTouchMode.TRACKPAD,
            next
        )
        overlay.setShortcutBarVisible(false)
        assertFalse(overlay.isShortcutBarVisible())
    }
}
