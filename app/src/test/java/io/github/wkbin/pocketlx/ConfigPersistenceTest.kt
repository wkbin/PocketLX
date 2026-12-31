package io.github.wkbin.pocketlx

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ConfigPersistenceTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun upsertIniKeyPreservesUserThemeAndUpdatesOnlyTargetKey() {
        val original = """
            [General]
            ColorScheme=BreezeLight
            font=Inter,11,-1,5,50,0,0,0,0,0

            [Icons]
            Theme=Papirus

            [org.kde.kdecoration2]
            theme=McMojave
        """.trimIndent() + "\n"

        val withScale = RootfsManager.upsertIniKey(original, "KScreen", "ScaleFactor", "1.5")
        assertTrue(withScale.contains("ColorScheme=BreezeLight"))
        assertTrue(withScale.contains("Theme=Papirus"))
        assertTrue(withScale.contains("theme=McMojave"))
        assertEquals("1.5", RootfsManager.readIniKey(withScale, "KScreen", "ScaleFactor"))

        val updatedScale = RootfsManager.upsertIniKey(withScale, "KScreen", "ScaleFactor", "2")
        assertEquals("2", RootfsManager.readIniKey(updatedScale, "KScreen", "ScaleFactor"))
        assertEquals("Papirus", RootfsManager.readIniKey(updatedScale, "Icons", "Theme"))
    }

    @Test
    fun readIniKeyReadsCustomCursorThemeOrReturnsNull() {
        val ini = """
            [Mouse]
            cursorSize=36
            cursorTheme=Bibata-Modern-Ice
        """.trimIndent()
        assertEquals("Bibata-Modern-Ice", RootfsManager.readIniKey(ini, "Mouse", "cursorTheme"))
        assertNull(RootfsManager.readIniKey(ini, "Mouse", "missingKey"))
    }

    @Test
    fun updateXfconfPropertyPreservesThemeAndIcons() {
        val xml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <channel name="xsettings" version="1.0">
              <property name="Net" type="empty">
                <property name="ThemeName" type="string" value="Nordic"/>
                <property name="IconThemeName" type="string" value="Tela"/>
                <property name="CursorThemeName" type="string" value="Bibata"/>
              </property>
              <property name="Gdk" type="empty">
                <property name="WindowScalingFactor" type="int" value="1"/>
              </property>
              <property name="Xft" type="empty">
                <property name="DPI" type="int" value="96"/>
              </property>
            </channel>
        """.trimIndent()

        var updated = RootfsManager.updateXfconfProperty(xml, "WindowScalingFactor", "int", "2")
        updated = RootfsManager.updateXfconfProperty(updated, "DPI", "int", "144")

        assertTrue(updated.contains("""<property name="ThemeName" type="string" value="Nordic"/>"""))
        assertTrue(updated.contains("""<property name="IconThemeName" type="string" value="Tela"/>"""))
        assertTrue(updated.contains("""<property name="CursorThemeName" type="string" value="Bibata"/>"""))
        assertTrue(updated.contains("""<property name="WindowScalingFactor" type="int" value="2"/>"""))
        assertTrue(updated.contains("""<property name="DPI" type="int" value="144"/>"""))
    }

    @Test
    fun desktopEnvRespectsCursorThemeOverride() {
        val session = PocketLxSession("/data/app/liblxloader.so", "/data/user/0/pkg/files/rootfs")
        val env = session.buildUbuntuDesktopEnv(
            DesktopLaunchConfig(
                desktop = io.github.wkbin.pocketlx.rootfs.DesktopEnvironment.KDE,
                cursorThemeOverride = "Bibata-Modern-Ice"
            )
        ).associate {
            val idx = it.indexOf('=')
            it.substring(0, idx) to it.substring(idx + 1)
        }
        assertEquals("Bibata-Modern-Ice", env["XCURSOR_THEME"])
    }

    @Test
    fun repairMissingWallpaperPathsKeepsValidAndFixesBrokenUris() {
        val rootfs = tmp.newFolder("rootfs_wp")
        val validImg = File(rootfs, "root/.local/share/wallpapers/custom.png").apply {
            parentFile?.mkdirs()
            writeText("img")
        }
        assertTrue(validImg.exists())
        val fallbackUri = "file:///usr/share/wallpapers/PocketLX/contents/images/2688x1512.jpg"
        val appletsRc = File(rootfs, "root/.config/plasma-org.kde.plasma.desktop-appletsrc").apply {
            parentFile?.mkdirs()
            writeText(
                """
                [Containments][1][Wallpaper][org.kde.image][General]
                Image=file:///root/.local/share/wallpapers/custom.png

                [Containments][2][Wallpaper][org.kde.image][General]
                Image=file:///usr/share/wallpapers/MissingTheme/contents/images/1920x1080.png
                """.trimIndent() + "\n"
            )
        }

        val changed = RootfsManager.repairMissingWallpaperPaths(rootfs, appletsRc, fallbackUri)
        assertTrue(changed)
        val out = appletsRc.readText(Charsets.UTF_8)
        assertTrue(out.contains("Image=file:///root/.local/share/wallpapers/custom.png"))
        assertTrue(out.contains("Image=$fallbackUri"))
        assertFalse(RootfsManager.repairMissingWallpaperPaths(rootfs, appletsRc, fallbackUri))
    }

    @Test
    fun patchSessionStartScriptContentStripsKdeZinkSyncAndProtectsSetU() {
        val input = """
            if [ "${'$'}POCKETLX_GPU_MODE" = "zink_safe" ]; then
                export ZINK_DEBUG="${'$'}{ZINK_DEBUG:-sync}"
                export MESA_SHADER_CACHE_DISABLE="${'$'}{MESA_SHADER_CACHE_DISABLE:-1}"
                export QSG_RENDER_LOOP="${'$'}{QSG_RENDER_LOOP:-basic}"
            fi
            if [ "${'$'}SESSION_DESKTOP" = "kde" ]; then
                export XLIB_SKIP_ARGB_VISUALS="1"
                export QSG_RENDER_LOOP="${'$'}{QSG_RENDER_LOOP:-basic}"
                export QT_QUICK_BACKEND="software"
                if [ "${'$'}POCKETLX_GPU_MODE" != "software" ]; then
                    export ZINK_DEBUG="${'$'}{ZINK_DEBUG:-sync}"
                fi
            fi
            log_msg "Starting session (XDG_RUNTIME_DIR=${'$'}XDG_RUNTIME_DIR WAYLAND_DISPLAY=${'$'}WAYLAND_DISPLAY DISPLAY=${'$'}DISPLAY VK_ICD_FILENAMES=${'$'}VK_ICD_FILENAMES GALLIUM_DRIVER=${'$'}GALLIUM_DRIVER)"
        """.trimIndent() + "\n"

        val out = RootfsManager.patchSessionStartScriptContent(input)
        assertTrue(out.contains("if [ \"\$POCKETLX_GPU_MODE\" = \"zink_safe\" ]; then\n    export ZINK_DEBUG=\"\${ZINK_DEBUG:-sync}\""))
        assertFalse(out.contains("if [ \"\$POCKETLX_GPU_MODE\" != \"software\" ]; then"))
        assertFalse(out.contains("QT_QUICK_BACKEND"))
        assertTrue(out.contains("VK_ICD_FILENAMES=\${VK_ICD_FILENAMES:-none}"))
        assertTrue(out.contains("GALLIUM_DRIVER=\${GALLIUM_DRIVER:-}"))
    }

    @Test
    fun patchSessionStartScriptContentInjectsPocketLxXcompIdempotently() {
        val input = """
            if [ "${'$'}SESSION_DESKTOP" = "kde" ]; then
                export KWIN_COMPOSE="N"
                export QV4_FORCE_INTERPRETER="1"
                export XLIB_SKIP_ARGB_VISUALS="1"
                export QSG_RENDER_LOOP="${'$'}{QSG_RENDER_LOOP:-basic}"
            fi
            if [ "${'$'}SESSION_DESKTOP" = "kde" ]; then
                log_msg "Launching startplasma-x11..."
                startplasma-x11 >>"${'$'}LOG_FILE" 2>&1 &
            fi
        """.trimIndent() + "\n"

        val once = RootfsManager.patchSessionStartScriptContent(input)
        assertTrue(once.contains("if ! command -v pocketlx-xcomp >/dev/null 2>&1; then"))
        assertTrue(once.contains("unset XLIB_SKIP_ARGB_VISUALS || true"))
        assertTrue(once.contains("pocketlx-xcomp >/tmp/pocketlx-xcomp.log 2>&1 &"))
        assertTrue(once.contains("XCOMP_PID=\$!"))
        assertTrue(once.contains("CHILD_PIDS+=(\"\$XCOMP_PID\")"))
        assertTrue(once.contains("log_msg \"Started pocketlx-xcomp (pid=\$XCOMP_PID)\""))
        assertFalse("patched script must never contain literal \${'\$'}", once.contains("\${'\$'}"))
        val xcompIdx = once.indexOf("pocketlx-xcomp >/tmp/pocketlx-xcomp.log")
        val kdeIdx = once.indexOf("Launching startplasma-x11...")
        assertTrue("pocketlx-xcomp must launch before startplasma-x11", xcompIdx in 0 until kdeIdx)

        val twice = RootfsManager.patchSessionStartScriptContent(once)
        assertEquals("patching must be idempotent", once, twice)

        val corrupted = once
            .replace("XCOMP_PID=\$!", "XCOMP_PID=\${'\$'}!")
            .replace("\$XCOMP_PID", "\${'\$'}XCOMP_PID")
        assertTrue(corrupted.contains("\${'\$'}!"))
        assertEquals("corrupted script must self-heal", once, RootfsManager.patchSessionStartScriptContent(corrupted))
    }
}
