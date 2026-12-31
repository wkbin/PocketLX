package io.github.wkbin.pocketlx

import io.github.wkbin.pocketlx.apps.AppCategory
import io.github.wkbin.pocketlx.apps.LinuxAppCatalog
import io.github.wkbin.pocketlx.container.ContainerDistro
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class LinuxAppCatalogTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun filtersAppsByDistroAndCategory() {
        val ubuntuDev = LinuxAppCatalog.appsForDistro(ContainerDistro.UBUNTU, AppCategory.DEV)
        assertTrue(ubuntuDev.any { it.id == "vscode" })
        assertTrue(ubuntuDev.any { it.id == "python3-dev" })
        assertTrue(ubuntuDev.all { it.installCommand.contains("APT::Sandbox::User=root") || it.installCommand.contains("apt-get") })

        val alpineApps = LinuxAppCatalog.appsForDistro(ContainerDistro.ALPINE)
        assertTrue(alpineApps.isNotEmpty())
        assertTrue(alpineApps.all { it.installCommand.startsWith("apk add") })
        assertFalse(alpineApps.any { it.id == "vscode" })
    }

    @Test
    fun detectsInstalledBinaryInRootfs() {
        val rootfs = tmp.newFolder("rootfs")
        val spec = LinuxAppCatalog.appsForDistro(ContainerDistro.UBUNTU).first { it.id == "python3-dev" }
        assertFalse(spec.isInstalled(rootfs))

        val py = File(rootfs, "usr/bin/python3")
        py.parentFile?.mkdirs()
        py.writeText("fake")
        assertTrue(spec.isInstalled(rootfs))
    }
}
