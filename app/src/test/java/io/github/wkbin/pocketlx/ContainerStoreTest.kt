package io.github.wkbin.pocketlx

import android.content.Context
import android.system.Os
import androidx.test.core.app.ApplicationProvider
import io.github.wkbin.pocketlx.container.ContainerDistro
import io.github.wkbin.pocketlx.container.ContainerStore
import io.github.wkbin.pocketlx.container.LinuxContainer
import io.github.wkbin.pocketlx.rootfs.DesktopEnvironment
import io.github.wkbin.pocketlx.rootfs.MirrorConfig
import io.github.wkbin.pocketlx.rootfs.RootfsManifest
import io.github.wkbin.pocketlx.rootfs.RootfsReadySentinel
import io.github.wkbin.pocketlx.settings.GpuRenderMode
import io.github.wkbin.pocketlx.settings.PocketLxSettings
import io.github.wkbin.pocketlx.settings.UiScaleMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ContainerStoreTest {

    private lateinit var context: Context
    private lateinit var store: ContainerStore

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences(PocketLxSettings.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
        store = ContainerStore(context)
        if (store.containersRoot.exists()) {
            RootfsManager(context).deleteDirectoryRecursive(store.containersRoot)
        }
        File(context.filesDir, "rootfs_ubuntu").takeIf { it.exists() }?.let {
            RootfsManager(context).deleteDirectoryRecursive(it)
        }
        File(context.filesDir, "rootfs").takeIf { it.exists() }?.let {
            RootfsManager(context).deleteDirectoryRecursive(it)
        }
    }

    @Test
    fun jsonRoundTripCoversAllDistrosAndDesktopModes() {
        for (distro in ContainerDistro.entries) {
            val container = LinuxContainer(
                id = ContainerStore.generateContainerId(distro),
                name = "${distro.displayName} Work",
                distro = distro,
                osVersion = distro.defaultVersion,
                desktop = distro.defaultDesktop,
                gpuMode = GpuRenderMode.ZINK_SAFE,
                uiScaleMode = UiScaleMode.SCALE_1_5X,
                aptMirrorId = "tuna",
                createdAtEpochMs = 1234L,
                lastLaunchedAtEpochMs = 5678L
            )
            val parsed = LinuxContainer.fromJson(container.toJson())
            assertEquals(container, parsed)
        }

        val cli = LinuxContainer(
            id = "db-11223344",
            name = "Debian Server",
            distro = ContainerDistro.DEBIAN,
            osVersion = "12",
            desktop = DesktopEnvironment.NONE
        )
        assertFalse(cli.hasDesktop())
        assertEquals("CLI", cli.desktopBadgeText())
        assertEquals(cli, LinuxContainer.fromJson(cli.toJson()))
        assertTrue(ContainerStore.generateContainerId(ContainerDistro.ARCH).startsWith("ar-"))
        assertTrue(ContainerDistro.DEBIAN.supportsOnlineDownload)
        assertTrue(ContainerDistro.ARCH.supportsOnlineDownload)
    }

    @Test
    fun containersAreStrictlyIsolatedOnDisk() {
        val c1 = LinuxContainer(
            id = "ub-11111111",
            name = "Ubuntu KDE",
            distro = ContainerDistro.UBUNTU,
            osVersion = "24.04 LTS",
            desktop = DesktopEnvironment.KDE,
            gpuMode = GpuRenderMode.ZINK_HARDWARE,
            uiScaleMode = UiScaleMode.SCALE_1_5X
        )
        val c2 = LinuxContainer(
            id = "db-22222222",
            name = "Debian XFCE",
            distro = ContainerDistro.DEBIAN,
            osVersion = "12",
            desktop = DesktopEnvironment.XFCE,
            gpuMode = GpuRenderMode.ZINK_SAFE,
            uiScaleMode = UiScaleMode.SCALE_2X
        )
        store.saveContainer(c1)
        store.saveContainer(c2)

        val r1 = store.rootfsDir(c1.id).apply { mkdirs() }
        val r2 = store.rootfsDir(c2.id).apply { mkdirs() }
        assertNotEquals(r1.absolutePath, r2.absolutePath)

        File(r1, "marker.txt").writeText("ubuntu-only")
        File(r2, "marker.txt").writeText("debian-only")

        assertTrue(store.deleteContainer(c1.id))
        assertFalse(r1.exists())
        assertTrue(r2.exists())
        assertEquals("debian-only", File(r2, "marker.txt").readText())
        assertEquals(1, store.listContainers().size)
        assertEquals(c2.id, store.listContainers().first().id)
    }

    @Test
    fun migrateLegacyIfNeededMovesUbuntuKdeAndAlpineNonDestructivelyAndIdempotently() {
        PocketLxSettings.setGpuRenderMode(context, GpuRenderMode.ZINK_SAFE)
        PocketLxSettings.setUiScaleMode(context, UiScaleMode.SCALE_1_5X)

        val legacyUbuntu = File(context.filesDir, "rootfs_ubuntu")
        File(legacyUbuntu, "usr/bin").mkdirs()
        File(legacyUbuntu, "usr/bin/startplasma-x11").writeText("#!/bin/sh\n")
        File(legacyUbuntu, "root").mkdirs()
        File(legacyUbuntu, "root/user_doc.txt").writeText("keep-me")
        RootfsManifest.writeReadySentinel(
            legacyUbuntu,
            RootfsReadySentinel(
                distro = "ubuntu-noble",
                version = "24.04",
                sha256 = "abc",
                extractedAt = 1000L,
                desktop = "kde"
            )
        )

        val legacyAlpine = File(context.filesDir, "rootfs")
        File(legacyAlpine, "bin").mkdirs()
        File(legacyAlpine, "bin/busybox").writeText("busybox-bin")

        store.migrateLegacyIfNeeded()
        // Call twice to prove idempotency
        store.migrateLegacyIfNeeded()

        assertFalse(legacyUbuntu.exists())
        assertFalse(legacyAlpine.exists())

        val migratedUbuntu = store.getContainer(ContainerStore.LEGACY_UBUNTU_ID)
        assertNotNull(migratedUbuntu)
        assertEquals(ContainerDistro.UBUNTU, migratedUbuntu!!.distro)
        assertEquals(DesktopEnvironment.KDE, migratedUbuntu.desktop)
        assertEquals(GpuRenderMode.ZINK_SAFE, migratedUbuntu.gpuMode)
        assertEquals(UiScaleMode.SCALE_1_5X, migratedUbuntu.uiScaleMode)
        assertEquals(
            "keep-me",
            File(store.rootfsDir(migratedUbuntu.id), "root/user_doc.txt").readText()
        )

        val migratedAlpine = store.getContainer(ContainerStore.LEGACY_ALPINE_ID)
        assertNotNull(migratedAlpine)
        assertEquals(ContainerDistro.ALPINE, migratedAlpine!!.distro)
        assertEquals(DesktopEnvironment.NONE, migratedAlpine.desktop)
        assertTrue(File(store.rootfsDir(migratedAlpine.id), "bin/busybox").exists())
        assertEquals(ContainerStore.LEGACY_UBUNTU_ID, PocketLxSettings.getLastContainerId(context))
    }

    @Test
    fun cloneRootfsSkipsTransientSocketsAndRegeneratesMachineId() {
        val src = File(context.cacheDir, "clone_src").apply { mkdirs() }
        val dst = File(context.cacheDir, "clone_dst")
        val mgr = RootfsManager(context)
        mgr.deleteDirectoryRecursive(src)
        mgr.deleteDirectoryRecursive(dst)
        src.mkdirs()

        File(src, "etc").mkdirs()
        File(src, "etc/machine-id").writeText("old-machine-id\n")
        File(src, "tmp").mkdirs()
        File(src, "tmp/wayland-0").writeText("stale-socket")
        File(src, "tmp/.pocketlx_gpu").writeText("stale-gpu-socket")
        File(src, "home").mkdirs()
        File(src, "home/file.txt").writeText("hello")
        runCatching { Os.symlink("file.txt", File(src, "home/link.txt").path) }

        mgr.cloneRootfs(src, dst) {}

        assertTrue(File(dst, "home/file.txt").exists())
        assertEquals("hello", File(dst, "home/file.txt").readText())
        assertFalse(File(dst, "tmp/wayland-0").exists())
        assertFalse(File(dst, "tmp/.pocketlx_gpu").exists())
        val newMachineId = File(dst, "etc/machine-id").readText().trim()
        assertTrue(newMachineId.isNotEmpty())
        assertNotEquals("old-machine-id", newMachineId)

        mgr.deleteDirectoryRecursive(src)
        mgr.deleteDirectoryRecursive(dst)
    }

    @Test
    fun ensureContainerConfigReplacesDanglingResolvConfSymlinkForArch() {
        val archRoot = File(context.cacheDir, "arch_symlink_test")
        val mgr = RootfsManager(context)
        mgr.deleteDirectoryRecursive(archRoot)
        val etcDir = File(archRoot, "etc").apply { mkdirs() }
        val resolvFile = File(etcDir, "resolv.conf")
        val createdSymlink = runCatching {
            java.nio.file.Files.createSymbolicLink(
                resolvFile.toPath(),
                java.nio.file.Paths.get("/run/systemd/resolve/stub-resolv.conf")
            )
        }.isSuccess
        if (!createdSymlink) {
            runCatching { Os.symlink("/run/systemd/resolve/stub-resolv.conf", resolvFile.path) }
        }
        val devShm = File(archRoot, "dev/shm").apply { parentFile?.mkdirs() }
        val createdShmLink = runCatching {
            java.nio.file.Files.createSymbolicLink(
                devShm.toPath(),
                java.nio.file.Paths.get("/run/shm")
            )
        }.isSuccess
        if (!createdShmLink) {
            runCatching { Os.symlink("/run/shm", devShm.path) }
        }

        mgr.ensureContainerConfig(
            targetDir = archRoot,
            distro = ContainerDistro.ARCH,
            aptMirror = MirrorConfig.APT_TUNA
        )

        assertTrue(resolvFile.exists())
        assertFalse(java.nio.file.Files.isSymbolicLink(resolvFile.toPath()))
        assertTrue(resolvFile.readText(Charsets.UTF_8).contains("nameserver 223.5.5.5"))
        assertTrue(devShm.exists())
        assertTrue(devShm.isDirectory)
        assertFalse(java.nio.file.Files.isSymbolicLink(devShm.toPath()))
        assertTrue(File(archRoot, "etc/pacman.d/mirrorlist").exists())
        assertTrue(File(archRoot, "etc/pacman.conf").exists())
        assertTrue(File(archRoot, "usr/local/bin/pocketlx-arch-init").exists())

        mgr.deleteDirectoryRecursive(archRoot)
    }
}
