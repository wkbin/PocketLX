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

        val debianDev = LinuxAppCatalog.appsForDistro(ContainerDistro.DEBIAN, AppCategory.DEV)
        assertTrue(debianDev.any { it.id == "vscode" })
        assertTrue(debianDev.all { it.installCommand.contains("apt-get") })

        val archApps = LinuxAppCatalog.appsForDistro(ContainerDistro.ARCH)
        assertTrue(archApps.any { it.id == "arch-python" })
        assertTrue(archApps.any { it.id == "arch-build" })
        assertTrue(archApps.any { it.id == "arch-rust" })
        assertTrue(archApps.any { it.id == "arch-xfce" })
        assertTrue(archApps.all { it.installCommand.contains("pacman -Sy") && it.installCommand.contains("pocketlx-arch-init") })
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

    @Test
    fun vscodeInstallAndAutoPatchCreateSafeWrapperAndRewriteDesktopFiles() {
        val vscode = LinuxAppCatalog.appsForDistro(ContainerDistro.UBUNTU).first { it.id == "vscode" }
        assertTrue(vscode.installCommand.contains("--user-data-dir=/root/.vscode-data"))
        assertTrue(vscode.installCommand.contains("--ozone-platform=x11"))
        assertTrue(vscode.installCommand.contains("--password-store=basic"))
        assertTrue(vscode.installCommand.contains("--disable-chromium-sandbox"))
        val installWrapper = vscode.installCommand.substringAfter("cat <<'EOF' > /usr/local/bin/pocketlx-code").substringBefore("EOF")
        assertFalse("install wrapper must not pass --no-zygote", installWrapper.contains("--no-zygote"))
        assertTrue(vscode.installCommand.contains("--disable-gpu-compositing"))
        assertTrue(vscode.installCommand.contains("unset ELECTRON_RUN_AS_NODE"))
        assertTrue(vscode.installCommand.contains("XMODIFIERS"))
        assertTrue(vscode.installCommand.contains("export GTK_IM_MODULE=gtk-im-context-simple"))
        assertTrue(vscode.installCommand.contains("/usr/local/bin/pocketlx-code"))
        assertTrue(vscode.installCommand.contains("com.microsoft.VSCode.desktop"))
        assertTrue(vscode.installCommand.contains("com.microsoft.VSCode.UrlHandler.desktop"))
        assertTrue(vscode.installCommand.contains("rm -f /root/.cache/ksycoca5_*"))

        val rootfs = tmp.newFolder("rootfs_vscode")
        File(rootfs, "usr/share/code/code").apply { parentFile?.mkdirs(); writeText("bin") }
        val desktopFile = File(rootfs, "usr/share/applications/code.desktop").apply {
            parentFile?.mkdirs()
            writeText(
                """
                [Desktop Entry]
                Name=Visual Studio Code
                Exec=/usr/share/code/code --no-sandbox --disable-gpu-sandbox %F
                [Desktop Action new-empty-window]
                Exec=/usr/bin/code --new-window %F
                """.trimIndent()
            )
        }
        val msDesktopFile = File(rootfs, "usr/share/applications/com.microsoft.VSCode.desktop").apply {
            parentFile?.mkdirs()
            writeText(
                """
                [Desktop Entry]
                Name=Visual Studio Code
                Exec="/usr/share/code/code" %F
                """.trimIndent()
            )
        }
        val msUrlDesktopFile = File(rootfs, "usr/share/applications/com.microsoft.VSCode.UrlHandler.desktop").apply {
            parentFile?.mkdirs()
            writeText(
                """
                [Desktop Entry]
                Exec=/usr/share/code/code --open-url %U
                """.trimIndent()
            )
        }
        val urlDesktopFile = File(rootfs, "usr/share/applications/code-url-handler.desktop").apply {
            parentFile?.mkdirs()
            writeText(
                """
                [Desktop Entry]
                Exec=/usr/share/code/code --open-url %U
                """.trimIndent()
            )
        }
        val userDesktopFile = File(rootfs, "root/Desktop/code.desktop").apply {
            parentFile?.mkdirs()
            writeText(
                """
                [Desktop Entry]
                Exec=code %F
                """.trimIndent()
            )
        }
        val staleCache = File(rootfs, "root/.cache/ksycoca5_zh_CN_xxx").apply {
            parentFile?.mkdirs()
            writeText("stale")
        }

        RootfsManager.patchInstalledDesktopApps(rootfs)
        val wrapper = File(rootfs, "usr/local/bin/pocketlx-code")
        val shim = File(rootfs, "usr/local/bin/code")
        assertTrue(wrapper.exists())
        assertTrue(shim.exists())
        val wrapperText = wrapper.readText(Charsets.UTF_8)
        assertTrue(wrapperText.contains("--user-data-dir=/root/.vscode-data"))
        assertTrue(wrapperText.contains("--ozone-platform=x11"))
        assertTrue(wrapperText.contains("--disable-gpu"))
        assertTrue(wrapperText.contains("--disable-gpu-compositing"))
        assertTrue(wrapperText.contains("--disable-chromium-sandbox"))
        assertFalse("wrapper must not pass --no-zygote or Electron renderer hits root sandbox check", wrapperText.contains("--no-zygote"))
        assertTrue(wrapperText.contains("--disable-dev-shm-usage"))
        assertTrue(wrapperText.contains("unset ELECTRON_RUN_AS_NODE"))
        assertTrue(wrapperText.contains("XMODIFIERS"))
        assertTrue(wrapperText.contains("export GTK_IM_MODULE=gtk-im-context-simple"))
        assertTrue(wrapperText.contains("export LIBGL_ALWAYS_SOFTWARE=1"))
        assertTrue(wrapperText.contains("/tmp/pocketlx_vscode.log"))

        val patchedDesktop = desktopFile.readText(Charsets.UTF_8)
        assertTrue(patchedDesktop.contains("Exec=/usr/local/bin/pocketlx-code %F"))
        assertTrue(patchedDesktop.contains("Exec=/usr/local/bin/pocketlx-code --new-window %F"))
        assertFalse(patchedDesktop.contains("/usr/share/code/code"))
        assertFalse(patchedDesktop.contains("/usr/bin/code"))
        assertTrue(urlDesktopFile.readText(Charsets.UTF_8).contains("Exec=/usr/local/bin/pocketlx-code --open-url %U"))
        assertTrue(msDesktopFile.readText(Charsets.UTF_8).contains("Exec=/usr/local/bin/pocketlx-code %F"))
        assertTrue(msUrlDesktopFile.readText(Charsets.UTF_8).contains("Exec=/usr/local/bin/pocketlx-code --open-url %U"))
        assertTrue(userDesktopFile.readText(Charsets.UTF_8).contains("Exec=/usr/local/bin/pocketlx-code %F"))
        assertFalse("stale ksycoca5 cache should be deleted after patch", staleCache.exists())

        // Idempotency check: fresh ksycoca5 cache must NOT be deleted when nothing changed
        val freshCache = File(rootfs, "root/.cache/ksycoca5_zh_CN_new").apply {
            parentFile?.mkdirs()
            writeText("fresh")
        }
        RootfsManager.patchInstalledDesktopApps(rootfs)
        assertTrue(desktopFile.readText(Charsets.UTF_8) == patchedDesktop)
        assertTrue("fresh ksycoca5 cache should remain when no files changed", freshCache.exists())
    }

    @Test
    fun linuxQqAndWeChatInstallAndAutoPatchConfigureSafeWrappers() {
        val officeApps = LinuxAppCatalog.appsForDistro(ContainerDistro.UBUNTU, AppCategory.OFFICE_MEDIA)
        val qq = officeApps.first { it.id == "linuxqq" }
        val wechat = officeApps.first { it.id == "wechat" }

        assertTrue(qq.installCommand.contains("linuxConfig.js"))
        assertTrue(qq.installCommand.contains("UrlSign/GetSign"))
        assertTrue(qq.installCommand.contains("/usr/local/bin/pocketlx-qq"))
        assertTrue(qq.installCommand.contains("GTK_IM_MODULE=gtk-im-context-simple"))
        assertTrue(qq.installCommand.contains("XMODIFIERS"))
        val qqInstallWrapper = qq.installCommand.substringAfter("cat <<'EOF' > /usr/local/bin/pocketlx-qq").substringBefore("EOF")
        assertFalse("QQ install wrapper must not pass --no-zygote", qqInstallWrapper.contains("--no-zygote"))

        assertTrue(wechat.installCommand.contains("WeChatLinux_arm64.deb"))
        assertTrue(wechat.installCommand.contains("WeChatLinux_x86_64.deb"))
        assertTrue(wechat.installCommand.contains("libatomic1"))
        assertTrue(wechat.installCommand.contains("libxcb-icccm4"))
        assertTrue(wechat.installCommand.contains("/usr/local/bin/pocketlx-wechat"))
        assertTrue(wechat.installCommand.contains("QT_QPA_PLATFORM=xcb"))
        assertTrue(wechat.installCommand.contains("QTWEBENGINE_DISABLE_SANDBOX=1"))

        val vscode = LinuxAppCatalog.appsForDistro(ContainerDistro.UBUNTU).first { it.id == "vscode" }
        for (spec in listOf(vscode, qq, wechat)) {
            assertFalse("${spec.id} must not use '|' sed delimiter with ERE alternation", spec.installCommand.contains("sed -i -E 's|"))
            assertTrue("${spec.id} should use '#' sed delimiter", spec.installCommand.contains("sed -i -E 's#"))
        }

        val rootfs = tmp.newFolder("rootfs_qq_wechat")
        File(rootfs, "opt/QQ/qq").apply { parentFile?.mkdirs(); writeText("qqbin") }
        File(rootfs, "opt/wechat/wechat").apply { parentFile?.mkdirs(); writeText("wxbin") }

        val qqDesktop = File(rootfs, "usr/share/applications/qq.desktop").apply {
            parentFile?.mkdirs()
            writeText(
                """
                [Desktop Entry]
                Name=QQ
                Exec=/opt/QQ/qq %U
                """.trimIndent()
            )
        }
        val wechatDesktop = File(rootfs, "usr/share/applications/wechat.desktop").apply {
            parentFile?.mkdirs()
            writeText(
                """
                [Desktop Entry]
                Name=WeChat
                Exec=/usr/bin/wechat %U
                """.trimIndent()
            )
        }
        val staleCache = File(rootfs, "root/.cache/ksycoca5_zh_CN_old").apply {
            parentFile?.mkdirs()
            writeText("stale")
        }

        RootfsManager.patchInstalledDesktopApps(rootfs)

        val qqWrapper = File(rootfs, "usr/local/bin/pocketlx-qq")
        val qqShim = File(rootfs, "usr/local/bin/qq")
        val wechatWrapper = File(rootfs, "usr/local/bin/pocketlx-wechat")
        val wechatShim = File(rootfs, "usr/local/bin/wechat")
        assertTrue(qqWrapper.exists())
        assertTrue(qqShim.exists())
        assertTrue(wechatWrapper.exists())
        assertTrue(wechatShim.exists())
        assertTrue(qqWrapper.readText(Charsets.UTF_8).contains("GTK_IM_MODULE=gtk-im-context-simple"))
        assertFalse(qqWrapper.readText(Charsets.UTF_8).contains("--no-zygote"))
        assertTrue(wechatWrapper.readText(Charsets.UTF_8).contains("QT_QPA_PLATFORM=xcb"))
        assertTrue(wechatWrapper.readText(Charsets.UTF_8).contains("QTWEBENGINE_DISABLE_SANDBOX=1"))

        val patchedQqDesktop = qqDesktop.readText(Charsets.UTF_8)
        val patchedWechatDesktop = wechatDesktop.readText(Charsets.UTF_8)
        assertTrue(patchedQqDesktop.contains("Exec=/usr/local/bin/pocketlx-qq %U"))
        assertTrue(patchedWechatDesktop.contains("Exec=/usr/local/bin/pocketlx-wechat %U"))
        assertFalse("stale ksycoca5 cache should be deleted after patch", staleCache.exists())

        // Idempotency check
        val freshCache = File(rootfs, "root/.cache/ksycoca5_zh_CN_new").apply {
            parentFile?.mkdirs()
            writeText("fresh")
        }
        RootfsManager.patchInstalledDesktopApps(rootfs)
        assertTrue(qqDesktop.readText(Charsets.UTF_8) == patchedQqDesktop)
        assertTrue(wechatDesktop.readText(Charsets.UTF_8) == patchedWechatDesktop)
        assertTrue("fresh ksycoca5 cache should remain when no files changed", freshCache.exists())
    }
}
