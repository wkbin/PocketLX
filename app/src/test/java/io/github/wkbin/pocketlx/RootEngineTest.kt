package io.github.wkbin.pocketlx

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.wkbin.pocketlx.container.ContainerDistro
import io.github.wkbin.pocketlx.container.LinuxContainer
import io.github.wkbin.pocketlx.onboarding.DiagnosticsExporter
import io.github.wkbin.pocketlx.root.RootEngineManager
import io.github.wkbin.pocketlx.rootfs.DesktopEnvironment
import io.github.wkbin.pocketlx.settings.ContainerEngine
import io.github.wkbin.pocketlx.settings.PocketLxSettings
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
class RootEngineTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences(PocketLxSettings.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    @Test
    fun containerEngineParsingAndDefaults() {
        assertEquals(ContainerEngine.LXKERNEL, ContainerEngine.fromId(null))
        assertEquals(ContainerEngine.LXKERNEL, ContainerEngine.fromId(""))
        assertEquals(ContainerEngine.LXKERNEL, ContainerEngine.fromId("unknown"))
        assertEquals(ContainerEngine.LXKERNEL, ContainerEngine.fromId("lxkernel"))
        assertEquals(ContainerEngine.ROOT_CHROOT, ContainerEngine.fromId("root_chroot"))
        assertEquals(ContainerEngine.ROOT_CHROOT, ContainerEngine.fromId("  ROOT_CHROOT "))
        assertEquals(ContainerEngine.ROOT_PID1, ContainerEngine.fromId("root_pid1"))
        assertEquals(ContainerEngine.ROOT_PID1, ContainerEngine.fromId("  ROOT_PID1 "))
        assertFalse(ContainerEngine.LXKERNEL.isRootBased())
        assertTrue(ContainerEngine.ROOT_CHROOT.isRootBased())
        assertTrue(ContainerEngine.ROOT_PID1.isRootBased())
    }

    @Test
    fun pid1EngineJsonRoundTripAndProbeParsers() {
        val pid1Container = LinuxContainer(
            id = "ub-pid1",
            name = "Ubuntu PID1",
            distro = ContainerDistro.UBUNTU,
            osVersion = "24.04 LTS",
            desktop = DesktopEnvironment.KDE,
            engine = ContainerEngine.ROOT_PID1,
            pid1UseSystemd = true
        )
        val parsed = LinuxContainer.fromJson(pid1Container.toJson())
        assertEquals(pid1Container, parsed)
        assertTrue(parsed!!.pid1UseSystemd)
        assertTrue(parsed.subtitleText().endsWith("· PID 1"))

        val gkiCaps = RootEngineManager.parseKernelProbeOutput(
            """
                mnt_ns=1
                pid_ns=1
                uts_ns=1
                ipc_ns=1
                net_ns=1
                user_ns=0
                cgroup_v2=1
                devpts_newinstance=1
                sysvipc=1
                page_size=4096
                kernel=6.1.75-android14
                pid1_ready=1
                systemd_ready=1
            """.trimIndent()
        )
        assertTrue(gkiCaps.pid1Ready)
        assertTrue(gkiCaps.systemdReady)
        assertTrue(gkiCaps.cgroupV2)
        assertFalse(gkiCaps.userNs)
        assertEquals("6.1.75-android14", gkiCaps.kernelRelease)

        val strippedCaps = RootEngineManager.parseKernelProbeOutput(
            "mnt_ns=1\npid_ns=0\nuts_ns=0\nipc_ns=0\ncgroup_v2=0\n"
        )
        assertFalse(strippedCaps.pid1Ready)
        assertFalse(strippedCaps.systemdReady)

        val partialCaps = RootEngineManager.parseKernelProbeOutput(
            "mnt_ns=1\npid_ns=1\nuts_ns=1\nipc_ns=0\ncgroup_v2=0\n"
        )
        assertTrue(partialCaps.pid1Ready)
        assertFalse(partialCaps.systemdReady)

        val okBoot = RootEngineManager.parsePid1BootOutput("PID1_READY pid=12345 mode=systemd\n", 0)
        assertTrue(okBoot.ok)
        assertEquals(12345, okBoot.hostPid)
        assertEquals("systemd", okBoot.mode)

        val failBoot = RootEngineManager.parsePid1BootOutput("unshare failed", 124)
        assertFalse(failBoot.ok)
        assertEquals("unshare failed", failBoot.error)

        PocketLxSettings.setRootAccessGranted(context, false)
        assertEquals(
            ContainerEngine.LXKERNEL,
            RootEngineManager.resolveEffectiveEngine(context, ContainerEngine.ROOT_PID1)
        )
        PocketLxSettings.setRootAccessGranted(context, true)
        assertEquals(
            ContainerEngine.ROOT_PID1,
            RootEngineManager.resolveEffectiveEngine(context, ContainerEngine.ROOT_PID1)
        )
    }

    @Test
    fun linuxContainerEngineJsonRoundTripAndLegacyFallback() {
        val rootContainer = LinuxContainer(
            id = "ub-root0001",
            name = "Ubuntu Root",
            distro = ContainerDistro.UBUNTU,
            osVersion = "24.04 LTS",
            desktop = DesktopEnvironment.KDE,
            engine = ContainerEngine.ROOT_CHROOT
        )
        val parsedRoot = LinuxContainer.fromJson(rootContainer.toJson())
        assertEquals(rootContainer, parsedRoot)
        assertEquals(ContainerEngine.ROOT_CHROOT, parsedRoot!!.engine)
        assertTrue(parsedRoot.subtitleText().endsWith("· Root"))
        assertTrue(parsedRoot.localizedSubtitle(context).endsWith("· Root"))

        val rootlessContainer = rootContainer.copy(id = "ub-safe0001", engine = ContainerEngine.LXKERNEL)
        val parsedRootless = LinuxContainer.fromJson(rootlessContainer.toJson())
        assertEquals(ContainerEngine.LXKERNEL, parsedRootless!!.engine)
        assertFalse(parsedRootless.subtitleText().contains("Root"))
        assertFalse(parsedRootless.localizedSubtitle(context).contains("Root"))

        val legacyJson = """
            {
              "id": "ub-legacy",
              "name": "Legacy",
              "distro": "ubuntu",
              "osVersion": "24.04",
              "desktop": "xfce"
            }
        """.trimIndent()
        val parsedLegacy = LinuxContainer.fromJson(legacyJson)
        assertEquals(ContainerEngine.LXKERNEL, parsedLegacy!!.engine)
    }

    @Test
    fun settingsPersistRootAccessAndDefaultEngine() {
        assertFalse(PocketLxSettings.isRootAccessGranted(context))
        assertEquals(ContainerEngine.LXKERNEL, PocketLxSettings.getDefaultContainerEngine(context))

        PocketLxSettings.setRootAccessGranted(context, true)
        PocketLxSettings.setDefaultContainerEngine(context, ContainerEngine.ROOT_CHROOT)
        assertTrue(PocketLxSettings.isRootAccessGranted(context))
        assertEquals(ContainerEngine.ROOT_CHROOT, PocketLxSettings.getDefaultContainerEngine(context))

        RootEngineManager.revokeRootInApp(context)
        assertFalse(PocketLxSettings.isRootAccessGranted(context))
        assertEquals(ContainerEngine.LXKERNEL, PocketLxSettings.getDefaultContainerEngine(context))
    }

    @Test
    fun rootEngineManagerHelpersAndEffectiveResolution() {
        assertTrue(RootEngineManager.parseUidZero("0\n"))
        assertTrue(RootEngineManager.parseUidZero("  0  \n27.0:MAGISKSU"))
        assertTrue(RootEngineManager.parseUidZero("uid=0(root) gid=0(root)"))
        assertFalse(RootEngineManager.parseUidZero("2000\n"))
        assertFalse(RootEngineManager.parseUidZero("uid=10234(u0_a234)"))
        assertFalse(RootEngineManager.parseUidZero(""))

        assertEquals("'hello world'", RootEngineManager.shellSingleQuote("hello world"))
        assertEquals("'it'\\''s ok'", RootEngineManager.shellSingleQuote("it's ok"))

        assertTrue(RootEngineManager.isSafeRootSessionId("plx1234abcd5678ef09"))
        assertFalse(RootEngineManager.isSafeRootSessionId("ab"))
        assertFalse(RootEngineManager.isSafeRootSessionId("bad;rm -rf /"))

        PocketLxSettings.setRootAccessGranted(context, false)
        assertEquals(
            ContainerEngine.LXKERNEL,
            RootEngineManager.resolveEffectiveEngine(context, ContainerEngine.ROOT_CHROOT)
        )
        assertEquals(
            ContainerEngine.LXKERNEL,
            RootEngineManager.resolveEffectiveEngine(context, ContainerEngine.LXKERNEL)
        )

        PocketLxSettings.setRootAccessGranted(context, true)
        assertEquals(
            ContainerEngine.ROOT_CHROOT,
            RootEngineManager.resolveEffectiveEngine(context, ContainerEngine.ROOT_CHROOT)
        )
        assertEquals(
            ContainerEngine.LXKERNEL,
            RootEngineManager.resolveEffectiveEngine(context, ContainerEngine.LXKERNEL)
        )
    }

    @Test
    fun diagnosticsReportIncludesRootSettings() {
        PocketLxSettings.setRootAccessGranted(context, true)
        PocketLxSettings.setDefaultContainerEngine(context, ContainerEngine.ROOT_CHROOT)

        val tmpRootfs = File(context.cacheDir, "test_rootfs_root_engine").apply { mkdirs() }
        val report = DiagnosticsExporter.buildDiagnosticsReport(context, tmpRootfs, """{"backend":"vulkan"}""")

        assertTrue(report.contains("rootAccessGranted: true"))
        assertTrue(report.contains("defaultEngine: root_chroot"))
    }
}
