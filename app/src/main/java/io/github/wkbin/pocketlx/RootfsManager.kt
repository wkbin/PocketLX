package io.github.wkbin.pocketlx

import android.content.Context
import android.net.Uri
import android.os.StatFs
import android.system.Os
import android.util.Log
import io.github.wkbin.pocketlx.container.ContainerDistro
import io.github.wkbin.pocketlx.container.LinuxContainer
import io.github.wkbin.pocketlx.network.ContainerNetworkConfigHelper
import io.github.wkbin.pocketlx.rootfs.AptMirrorPreset
import io.github.wkbin.pocketlx.rootfs.DesktopEnvironment
import io.github.wkbin.pocketlx.rootfs.Distro
import io.github.wkbin.pocketlx.rootfs.GuestArch
import io.github.wkbin.pocketlx.rootfs.MirrorConfig
import io.github.wkbin.pocketlx.rootfs.MirrorPreset
import io.github.wkbin.pocketlx.rootfs.RootfsManifest
import io.github.wkbin.pocketlx.rootfs.RootfsReadySentinel
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.util.Arrays
import java.util.UUID
import java.util.regex.Matcher
import java.util.zip.GZIPInputStream

class RootfsManager(private val context: Context) {

    companion object {
        private const val TAG = "PocketLX"
        const val ALPINE_VERSION = "3.21.3"

        fun alpineUrl(arch: GuestArch = GuestArch.host()): String =
            "https://dl-cdn.alpinelinux.org/alpine/v3.21/releases/${arch.alpineArch}/alpine-minirootfs-$ALPINE_VERSION-${arch.alpineArch}.tar.gz"

        val ALPINE_URL: String
            get() = alpineUrl(GuestArch.host())

        const val UBUNTU_VERSION = "24.04"
        const val UBUNTU_MIN_FREE_BYTES = 3_500_000_000L
        const val UBUNTU_DOWNLOAD_MIN_FREE_BYTES = 4_100_000_000L

        const val DEBIAN_VERSION = "12"
        const val DEBIAN_MIN_FREE_BYTES = 3_200_000_000L
        const val DEBIAN_DOWNLOAD_MIN_FREE_BYTES = 3_800_000_000L

        const val DEEPIN_VERSION = "27.0.0"
        const val DEEPIN_MIN_FREE_BYTES = 8_000_000_000L
        const val DEEPIN_DOWNLOAD_MIN_FREE_BYTES = 10_000_000_000L

        const val ARCH_VERSION = "Rolling"
        const val ARCH_MIN_FREE_BYTES = 2_800_000_000L
        const val ARCH_DOWNLOAD_MIN_FREE_BYTES = 3_800_000_000L

        internal fun repairMissingWallpaperPaths(
            targetDir: File,
            appletsRc: File,
            fallbackWallpaperUri: String
        ): Boolean {
            if (!appletsRc.exists() || !appletsRc.isFile) return false
            return runCatching {
                val content = appletsRc.readText(Charsets.UTF_8)
                val uriRegex = Regex("""(?m)^(Image=file://)(/[^\r\n]+?)\s*$""")
                val updated = uriRegex.replace(content) { m ->
                    val rawPath = m.groupValues[2]
                    val decoded = runCatching {
                        java.net.URLDecoder.decode(rawPath.replace("+", "%2B"), "UTF-8")
                    }.getOrDefault(rawPath)
                    val rel = decoded.trimStart('/')
                    if (rel.isEmpty() || rel.contains("..")) {
                        m.value
                    } else {
                        val hostFile = File(targetDir, rel)
                        if (hostFile.exists()) {
                            m.value
                        } else {
                            "Image=$fallbackWallpaperUri"
                        }
                    }
                }
                if (updated != content) {
                    appletsRc.writeText(updated, Charsets.UTF_8)
                    true
                } else {
                    false
                }
            }.getOrDefault(false)
        }

        internal const val POCKETLX_CODE_WRAPPER = "#!/bin/sh\n" +
            "mkdir -p /root/.vscode-data\n" +
            "unset ELECTRON_RUN_AS_NODE WAYLAND_DISPLAY VK_ICD_FILENAMES MESA_LOADER_DRIVER_OVERRIDE GALLIUM_DRIVER LIBGL_KOPPER_DRI2 XMODIFIERS\n" +
            "export ELECTRON_DISABLE_SANDBOX=1\n" +
            "export ELECTRON_OZONE_PLATFORM_HINT=x11\n" +
            "export GTK_IM_MODULE=gtk-im-context-simple\n" +
            "export LIBGL_ALWAYS_SOFTWARE=1\n" +
            "if [ ! -t 2 ]; then\n" +
            "    exec /usr/share/code/code \\\n" +
            "        --no-sandbox \\\n" +
            "        --disable-chromium-sandbox \\\n" +
            "        --disable-gpu-sandbox \\\n" +
            "        --disable-gpu \\\n" +
            "        --disable-gpu-compositing \\\n" +
            "        --disable-dev-shm-usage \\\n" +
            "        --ozone-platform=x11 \\\n" +
            "        --password-store=basic \\\n" +
            "        --user-data-dir=/root/.vscode-data \\\n" +
            "        \"\$@\" >/tmp/pocketlx_vscode.log 2>&1\n" +
            "fi\n" +
            "exec /usr/share/code/code \\\n" +
            "    --no-sandbox \\\n" +
            "    --disable-chromium-sandbox \\\n" +
            "    --disable-gpu-sandbox \\\n" +
            "    --disable-gpu \\\n" +
            "    --disable-gpu-compositing \\\n" +
            "    --disable-dev-shm-usage \\\n" +
            "    --ozone-platform=x11 \\\n" +
            "    --password-store=basic \\\n" +
            "    --user-data-dir=/root/.vscode-data \\\n" +
            "    \"\$@\"\n"

        internal const val POCKETLX_QQ_WRAPPER = "#!/bin/sh\n" +
            "unset ELECTRON_RUN_AS_NODE WAYLAND_DISPLAY VK_ICD_FILENAMES MESA_LOADER_DRIVER_OVERRIDE GALLIUM_DRIVER LIBGL_KOPPER_DRI2 XMODIFIERS\n" +
            "export ELECTRON_DISABLE_SANDBOX=1\n" +
            "export ELECTRON_OZONE_PLATFORM_HINT=x11\n" +
            "export GTK_IM_MODULE=gtk-im-context-simple\n" +
            "export LIBGL_ALWAYS_SOFTWARE=1\n" +
            "if [ ! -t 2 ]; then\n" +
            "    exec /opt/QQ/qq \\\n" +
            "        --no-sandbox \\\n" +
            "        --disable-chromium-sandbox \\\n" +
            "        --disable-gpu-sandbox \\\n" +
            "        --disable-gpu \\\n" +
            "        --disable-gpu-compositing \\\n" +
            "        --disable-dev-shm-usage \\\n" +
            "        --ozone-platform=x11 \\\n" +
            "        --password-store=basic \\\n" +
            "        \"\$@\" >/tmp/pocketlx_qq.log 2>&1\n" +
            "fi\n" +
            "exec /opt/QQ/qq \\\n" +
            "    --no-sandbox \\\n" +
            "    --disable-chromium-sandbox \\\n" +
            "    --disable-gpu-sandbox \\\n" +
            "    --disable-gpu \\\n" +
            "    --disable-gpu-compositing \\\n" +
            "    --disable-dev-shm-usage \\\n" +
            "    --ozone-platform=x11 \\\n" +
            "    --password-store=basic \\\n" +
            "    \"\$@\"\n"

        internal const val POCKETLX_WECHAT_WRAPPER = "#!/bin/sh\n" +
            "unset WAYLAND_DISPLAY VK_ICD_FILENAMES MESA_LOADER_DRIVER_OVERRIDE GALLIUM_DRIVER LIBGL_KOPPER_DRI2 XMODIFIERS QT_IM_MODULE\n" +
            "export QT_QPA_PLATFORM=xcb\n" +
            "export QT_AUTO_SCREEN_SCALE_FACTOR=0\n" +
            "export QT_OPENGL=software\n" +
            "export QTWEBENGINE_DISABLE_SANDBOX=1\n" +
            "export QTWEBENGINE_CHROMIUM_FLAGS=\"--no-sandbox --disable-gpu-sandbox --disable-gpu --disable-dev-shm-usage\"\n" +
            "export ELECTRON_DISABLE_SANDBOX=1\n" +
            "export LIBGL_ALWAYS_SOFTWARE=1\n" +
            "if [ ! -t 2 ]; then\n" +
            "    exec /opt/wechat/wechat \"\$@\" >/tmp/pocketlx_wechat.log 2>&1\n" +
            "fi\n" +
            "exec /opt/wechat/wechat \"\$@\"\n"

        private data class DesktopAppPatchSpec(
            val checkRelPaths: List<String>,
            val wrapperNames: List<String>,
            val primaryWrapperPath: String,
            val wrapperContent: String,
            val execRegex: Regex,
            val legacyFlags: Set<String>
        )

        private val LEGACY_CODE_FLAGS = setOf(
            "--no-sandbox",
            "--disable-chromium-sandbox",
            "--no-zygote",
            "--disable-gpu-sandbox",
            "--disable-gpu",
            "--disable-gpu-compositing",
            "--disable-dev-shm-usage",
            "--ozone-platform=x11",
            "--password-store=basic",
            "--user-data-dir=/root/.vscode-data"
        )

        private val LEGACY_QQ_FLAGS = setOf(
            "--no-sandbox",
            "--disable-chromium-sandbox",
            "--no-zygote",
            "--disable-gpu-sandbox",
            "--disable-gpu",
            "--disable-gpu-compositing",
            "--disable-dev-shm-usage",
            "--ozone-platform=x11",
            "--password-store=basic"
        )

        private val LEGACY_WECHAT_FLAGS = setOf(
            "--no-sandbox",
            "--disable-gpu-sandbox",
            "--disable-gpu",
            "--disable-dev-shm-usage"
        )

        private val CODE_EXEC_LINE_REGEX =
            Regex("""^Exec=(?:"/usr/share/code/code"|/usr/share/code/code|"/usr/bin/code"|/usr/bin/code|code)(?=\s|$)(.*)$""")

        private val QQ_EXEC_LINE_REGEX =
            Regex("""^Exec=(?:"/opt/QQ/qq"|/opt/QQ/qq|"/usr/bin/qq"|/usr/bin/qq|qq)(?=\s|$)(.*)$""")

        private val WECHAT_EXEC_LINE_REGEX =
            Regex("""^Exec=(?:"/opt/wechat/wechat"|/opt/wechat/wechat|"/usr/bin/wechat"|/usr/bin/wechat|wechat)(?=\s|$)(.*)$""")

        private val DESKTOP_APP_PATCH_SPECS = listOf(
            DesktopAppPatchSpec(
                checkRelPaths = listOf("usr/share/code/code"),
                wrapperNames = listOf("pocketlx-code", "code"),
                primaryWrapperPath = "/usr/local/bin/pocketlx-code",
                wrapperContent = POCKETLX_CODE_WRAPPER,
                execRegex = CODE_EXEC_LINE_REGEX,
                legacyFlags = LEGACY_CODE_FLAGS
            ),
            DesktopAppPatchSpec(
                checkRelPaths = listOf("opt/QQ/qq"),
                wrapperNames = listOf("pocketlx-qq", "qq"),
                primaryWrapperPath = "/usr/local/bin/pocketlx-qq",
                wrapperContent = POCKETLX_QQ_WRAPPER,
                execRegex = QQ_EXEC_LINE_REGEX,
                legacyFlags = LEGACY_QQ_FLAGS
            ),
            DesktopAppPatchSpec(
                checkRelPaths = listOf("opt/wechat/wechat", "usr/bin/wechat"),
                wrapperNames = listOf("pocketlx-wechat", "wechat"),
                primaryWrapperPath = "/usr/local/bin/pocketlx-wechat",
                wrapperContent = POCKETLX_WECHAT_WRAPPER,
                execRegex = WECHAT_EXEC_LINE_REGEX,
                legacyFlags = LEGACY_WECHAT_FLAGS
            )
        )

        internal fun patchInstalledDesktopApps(targetDir: File) {
            try {
                val activeSpecs = DESKTOP_APP_PATCH_SPECS.filter { spec ->
                    spec.checkRelPaths.any { rel -> File(targetDir, rel).exists() }
                }
                if (activeSpecs.isEmpty()) return

                var anyChanged = false
                val binDir = File(targetDir, "usr/local/bin")
                binDir.mkdirs()
                for (spec in activeSpecs) {
                    for (name in spec.wrapperNames) {
                        val wrapper = File(binDir, name)
                        if (!wrapper.exists() || wrapper.readText(Charsets.UTF_8) != spec.wrapperContent) {
                            wrapper.writeText(spec.wrapperContent, Charsets.UTF_8)
                            anyChanged = true
                        }
                        try {
                            Os.chmod(wrapper.path, 0b111_101_101)
                        } catch (_: Throwable) {
                        }
                        wrapper.setExecutable(true, false)
                    }
                }

                val desktopFiles = linkedMapOf<String, File>()
                for (relDir in listOf("usr/share/applications", "root/.local/share/applications", "root/Desktop")) {
                    val dir = File(targetDir, relDir)
                    if (dir.isDirectory) {
                        dir.listFiles { f ->
                            f.isFile && f.name.endsWith(".desktop")
                        }?.forEach { f ->
                            val key = runCatching { f.canonicalPath }.getOrDefault(f.absolutePath)
                            desktopFiles[key] = f
                        }
                    }
                }
                for (desktopFile in desktopFiles.values) {
                    if (!desktopFile.exists() || !desktopFile.isFile) continue
                    val content = desktopFile.readText(Charsets.UTF_8)
                    val updated = content.lineSequence().joinToString("\n") { line ->
                        var rewritten = line
                        for (spec in activeSpecs) {
                            val match = spec.execRegex.matchEntire(rewritten)
                            if (match != null) {
                                val rest = match.groupValues[1].trim()
                                val keptArgs = rest.split(Regex("""\s+"""))
                                    .filter { it.isNotEmpty() && it !in spec.legacyFlags }
                                    .joinToString(" ")
                                rewritten = if (keptArgs.isNotEmpty()) {
                                    "Exec=${spec.primaryWrapperPath} $keptArgs"
                                } else {
                                    "Exec=${spec.primaryWrapperPath}"
                                }
                                break
                            }
                        }
                        rewritten
                    }
                    if (updated != content) {
                        desktopFile.writeText(updated, Charsets.UTF_8)
                        anyChanged = true
                    }
                }

                if (anyChanged) {
                    val cacheDir = File(targetDir, "root/.cache")
                    if (cacheDir.isDirectory) {
                        cacheDir.listFiles { f ->
                            f.isFile && f.name.startsWith("ksycoca5_")
                        }?.forEach { runCatching { it.delete() } }
                    }
                }
            } catch (t: Throwable) {
                runCatching { Log.w(TAG, "patchInstalledDesktopApps failed: ${t.message}") }
            }
        }

        internal fun patchSessionStartScriptContent(content: String): String {
            var updated = content

            if (!updated.contains("POCKETLX_GPU_MODE")) {
                val gpuBlockReplacement = """
export POCKETLX_GPU_MODE="${'$'}{POCKETLX_GPU_MODE:-zink}"
if [ "${'$'}POCKETLX_GPU_MODE" = "software" ]; then
    unset VK_ICD_FILENAMES || true
    export LIBGL_ALWAYS_SOFTWARE="1"
    export MESA_LOADER_DRIVER_OVERRIDE="llvmpipe"
    export GALLIUM_DRIVER="llvmpipe"
else
    unset LIBGL_ALWAYS_SOFTWARE || true
    DEFAULT_VK_ICD="/usr/share/vulkan/icd.d/pocketlx_icd.aarch64.json"
    if [ "${'$'}(uname -m)" = "x86_64" ] && [ -f "/usr/share/vulkan/icd.d/pocketlx_icd.x86_64.json" ]; then
        DEFAULT_VK_ICD="/usr/share/vulkan/icd.d/pocketlx_icd.x86_64.json"
    fi
    if [ -z "${'$'}{VK_ICD_FILENAMES:-}" ]; then
        export VK_ICD_FILENAMES="${'$'}DEFAULT_VK_ICD"
    elif [[ "${'$'}{VK_ICD_FILENAMES}" == /usr/share/vulkan/icd.d/pocketlx_icd.*.json ]] && [ ! -f "${'$'}{VK_ICD_FILENAMES}" ]; then
        export VK_ICD_FILENAMES="${'$'}DEFAULT_VK_ICD"
    else
        export VK_ICD_FILENAMES
    fi
    export MESA_LOADER_DRIVER_OVERRIDE="${'$'}{MESA_LOADER_DRIVER_OVERRIDE:-zink}"
    export GALLIUM_DRIVER="${'$'}{GALLIUM_DRIVER:-zink}"
    export LIBGL_KOPPER_DRI2="${'$'}{LIBGL_KOPPER_DRI2:-1}"
    if [ "${'$'}POCKETLX_GPU_MODE" = "zink_safe" ]; then
        export ZINK_DEBUG="${'$'}{ZINK_DEBUG:-sync}"
        export MESA_SHADER_CACHE_DISABLE="${'$'}{MESA_SHADER_CACHE_DISABLE:-1}"
        export QSG_RENDER_LOOP="${'$'}{QSG_RENDER_LOOP:-basic}"
    fi
fi
                """.trimIndent()

                updated = updated.replace(
                    Regex("(?m)^# Never allow software GL override\\s*\\nunset LIBGL_ALWAYS_SOFTWARE \\|\\| true\\s*\\n"),
                    ""
                )
                val vkBlockRegex = Regex(
                    """(?s)DEFAULT_VK_ICD=.*?export LIBGL_KOPPER_DRI2="[^"]*""""
                )
                if (vkBlockRegex.containsMatchIn(updated)) {
                    updated = vkBlockRegex.replace(updated, Matcher.quoteReplacement(gpuBlockReplacement))
                } else {
                    val fallbackRegex = Regex(
                        """(?m)^export MESA_LOADER_DRIVER_OVERRIDE=.*\nexport GALLIUM_DRIVER=.*(?:\nexport LIBGL_KOPPER_DRI2=.*)?"""
                    )
                    if (fallbackRegex.containsMatchIn(updated)) {
                        updated = fallbackRegex.replace(updated, Matcher.quoteReplacement(gpuBlockReplacement))
                    }
                }
            }

            if (!updated.contains("QT_XCB_GL_INTEGRATION")) {
                val qtPlatformRegex = Regex("""(?m)^export QT_QPA_PLATFORM=.*$""")
                val match = qtPlatformRegex.find(updated)
                if (match != null) {
                    val inserted = match.value + "\nexport QT_XCB_GL_INTEGRATION=\"\${QT_XCB_GL_INTEGRATION:-xcb_egl}\""
                    updated = updated.replaceRange(match.range, inserted)
                }
            }

            val kdeXlibMatch = Regex("""(?m)^([ \t]*export XLIB_SKIP_ARGB_VISUALS="1"[ \t]*)$""").find(updated)
            if (kdeXlibMatch != null) {
                val afterLine = updated.substring(kdeXlibMatch.range.last + 1).take(240)
                if (!afterLine.contains("QSG_RENDER_LOOP")) {
                    val indent = Regex("""^[ \t]*""").find(kdeXlibMatch.value)?.value.orEmpty()
                    val inserted = kdeXlibMatch.value + "\n${indent}export QSG_RENDER_LOOP=\"\${QSG_RENDER_LOOP:-basic}\""
                    updated = updated.replaceRange(kdeXlibMatch.range, inserted)
                }
            }

            // Strip any previously injected KDE ZINK_DEBUG=sync block while keeping the zink_safe block intact
            updated = updated.replace(
                Regex("""(?m)^[ \t]*if \[ "\${'$'}POCKETLX_GPU_MODE" != "software" \]; then\r?\n[ \t]*export ZINK_DEBUG="\${'$'}\{ZINK_DEBUG:-sync\}"\r?\n[ \t]*fi\r?\n"""),
                ""
            )
            updated = updated.replace(Regex("""(?m)^[ \t]*export QT_QUICK_BACKEND="[^\r\n]*"\r?\n"""), "")

            // Allow 32-bit ARGB visuals when pocketlx-xcomp XRender compositor is present so
            // Qt/GTK/Electron windows alpha-blend instead of drawing solid black shadow borders.
            if (!updated.contains("if ! command -v pocketlx-xcomp")) {
                val xlibLineRegex = Regex("""(?m)^([ \t]*)export XLIB_SKIP_ARGB_VISUALS="1"[ \t]*$""")
                updated = xlibLineRegex.replace(updated) { match ->
                    val ind = match.groupValues[1]
                    "${ind}if ! command -v pocketlx-xcomp >/dev/null 2>&1; then\n" +
                        "${ind}    export XLIB_SKIP_ARGB_VISUALS=\"1\"\n" +
                        "${ind}else\n" +
                        "${ind}    unset XLIB_SKIP_ARGB_VISUALS || true\n" +
                        "${ind}fi"
                }
            }

            if (!updated.contains("pocketlx-xcomp >/tmp/pocketlx-xcomp.log")) {
                val launchKdeRegex = Regex("""(?m)^([ \t]*)log_msg "Launching startplasma-x11\.\.\."$""")
                updated = launchKdeRegex.replace(updated) { match ->
                    val ind = match.groupValues[1]
                    "${ind}if command -v pocketlx-xcomp >/dev/null 2>&1; then\n" +
                        "${ind}    pocketlx-xcomp >/tmp/pocketlx-xcomp.log 2>&1 &\n" +
                        "${ind}    XCOMP_PID=\$!\n" +
                        "${ind}    CHILD_PIDS+=(\"\$XCOMP_PID\")\n" +
                        "${ind}    log_msg \"Started pocketlx-xcomp (pid=\$XCOMP_PID)\"\n" +
                        "${ind}    sleep 0.15\n" +
                        "${ind}fi\n" +
                        match.value
                }
            }
            // Self-heal scripts previously patched with literal ${'$'}! / ${'$'}XCOMP_PID
            updated = updated
                .replace("\${'\$'}!", "\$!")
                .replace("\${'\$'}XCOMP_PID", "\$XCOMP_PID")

            // Avoid bash `set -u` unbound variable crash when software mode unsets VK_ICD_FILENAMES
            updated = updated.replace(
                "VK_ICD_FILENAMES=\$VK_ICD_FILENAMES",
                "VK_ICD_FILENAMES=\${VK_ICD_FILENAMES:-none}"
            )
            updated = updated.replace(
                "GALLIUM_DRIVER=\$GALLIUM_DRIVER",
                "GALLIUM_DRIVER=\${GALLIUM_DRIVER:-}"
            )

            if (updated.contains("dbus-update-activation-environment") &&
                !updated.contains("POCKETLX_GPU_MODE LIBGL_ALWAYS_SOFTWARE")
            ) {
                updated = updated.replace(
                    "dbus-update-activation-environment DISPLAY WAYLAND_DISPLAY XDG_RUNTIME_DIR ",
                    "dbus-update-activation-environment DISPLAY WAYLAND_DISPLAY XDG_RUNTIME_DIR POCKETLX_GPU_MODE LIBGL_ALWAYS_SOFTWARE GALLIUM_DRIVER MESA_LOADER_DRIVER_OVERRIDE ZINK_DEBUG MESA_SHADER_CACHE_DISABLE QSG_RENDER_LOOP "
                )
            }

            val dbusLineRegex = Regex("""(?m)^(\s*dbus-update-activation-environment\s+)(.*)$""")
            updated = dbusLineRegex.replace(updated) { match ->
                var args = match.groupValues[2]
                if (!args.contains("QT_XCB_GL_INTEGRATION")) {
                    args = "QT_XCB_GL_INTEGRATION $args"
                }
                args = args.replace(Regex("""\bQT_QUICK_BACKEND\s+"""), "")
                args = args.replace(Regex("""\s+QT_QUICK_BACKEND\b"""), "")
                if (!args.contains("XCURSOR_SIZE")) {
                    args = "XCURSOR_SIZE XCURSOR_THEME $args"
                }
                if (!args.contains("PULSE_SERVER")) {
                    args = "PULSE_SERVER PULSE_COOKIE $args"
                }
                match.groupValues[1] + args
            }

            if (!updated.contains("xrdb -merge")) {
                val xwaylandReady = """log_msg "Xwayland ready on ${'$'}DISPLAY (pid=${'$'}XWAYLAND_PID)""""
                if (updated.contains(xwaylandReady)) {
                    updated = updated.replace(
                        xwaylandReady,
                        xwaylandReady + "\n\nif command -v xrdb >/dev/null 2>&1 && [ -f \"${'$'}HOME/.Xresources\" ]; then\n    xrdb -merge \"${'$'}HOME/.Xresources\" 2>/dev/null || true\nfi"
                    )
                }
            }

            return updated
        }

        internal fun readIniKey(content: String, section: String, key: String): String? {
            var inSection = false
            for (rawLine in content.lineSequence()) {
                val trimmed = rawLine.trim()
                if (trimmed.startsWith('[') && trimmed.endsWith(']')) {
                    inSection = trimmed.substring(1, trimmed.length - 1).trim() == section
                    continue
                }
                if (!inSection || trimmed.isEmpty() || trimmed.startsWith('#') || trimmed.startsWith(';')) {
                    continue
                }
                val eq = trimmed.indexOf('=')
                if (eq > 0 && trimmed.substring(0, eq).trim() == key) {
                    val value = trimmed.substring(eq + 1).trim()
                    return value.ifEmpty { null }
                }
            }
            return null
        }

        internal fun upsertIniKey(
            content: String,
            section: String,
            key: String,
            value: String
        ): String {
            val newline = if (content.contains("\r\n")) "\r\n" else "\n"
            val lines = content.replace("\r\n", "\n").split('\n').toMutableList()
            if (lines.isNotEmpty() && lines.last().isEmpty()) {
                lines.removeAt(lines.lastIndex)
            }

            var sectionStart = -1
            var sectionEnd = lines.size
            for (i in lines.indices) {
                val trimmed = lines[i].trim()
                if (trimmed.startsWith('[') && trimmed.endsWith(']')) {
                    val secName = trimmed.substring(1, trimmed.length - 1).trim()
                    if (sectionStart == -1 && secName == section) {
                        sectionStart = i
                    } else if (sectionStart != -1) {
                        sectionEnd = i
                        break
                    }
                }
            }

            if (sectionStart == -1) {
                if (lines.isNotEmpty() && lines.last().isNotBlank()) {
                    lines.add("")
                }
                lines.add("[$section]")
                lines.add("$key=$value")
                return lines.joinToString(newline) + newline
            }

            for (i in (sectionStart + 1) until sectionEnd) {
                val trimmed = lines[i].trim()
                if (trimmed.isEmpty() || trimmed.startsWith('#') || trimmed.startsWith(';')) continue
                val eq = trimmed.indexOf('=')
                if (eq > 0 && trimmed.substring(0, eq).trim() == key) {
                    lines[i] = "$key=$value"
                    return lines.joinToString(newline) + newline
                }
            }

            var insertAt = sectionEnd
            while (insertAt > sectionStart + 1 && lines[insertAt - 1].isBlank()) {
                insertAt--
            }
            lines.add(insertAt, "$key=$value")
            return lines.joinToString(newline) + newline
        }

        internal fun updateXfconfProperty(
            content: String,
            propName: String,
            propType: String,
            value: String
        ): String {
            val escapedName = Regex.escape(propName)
            val escapedType = Regex.escape(propType)
            val regex = Regex(
                """(<property\s+name="$escapedName"\s+type="$escapedType"\s+value=")[^"]*("/>)"""
            )
            val match = regex.find(content) ?: return content
            return content.replaceRange(
                match.range,
                "${match.groupValues[1]}$value${match.groupValues[2]}"
            )
        }
    }

    data class TransferProgress(
        val stage: String,
        val percent: Int,
        val bytesProcessed: Long = 0L,
        val totalBytes: Long = 0L,
        val bytesPerSecond: Long = 0L
    )

    val rootfsDir: File
        get() = File(context.filesDir, "rootfs")

    val ubuntuRootfsDir: File
        get() = File(context.filesDir, "rootfs_ubuntu")

    val loaderFile: File
        get() = File(context.applicationInfo.nativeLibraryDir, "liblxloader.so")

    val rootHelperFile: File
        get() = File(context.applicationInfo.nativeLibraryDir, "liblxroot.so")

    fun rootfsDirFor(distro: Distro): File = when (distro) {
        Distro.ALPINE -> rootfsDir
        Distro.UBUNTU_NOBLE -> ubuntuRootfsDir
        Distro.DEBIAN_BOOKWORM -> File(context.filesDir, "rootfs_debian")
        Distro.DEEPIN_CRIMSON -> File(context.filesDir, "rootfs_deepin")
        Distro.ARCH_LINUX -> File(context.filesDir, "rootfs_arch")
    }

    fun isInstalled(): Boolean {
        val ldMusl = File(rootfsDir, GuestArch.host().ldMuslPath)
        val busybox = File(rootfsDir, "bin/busybox")
        return ldMusl.exists() && busybox.exists()
    }

    fun isUbuntuInstalled(): Boolean {
        val ready = RootfsManifest.readFrom(ubuntuRootfsDir)
        return hasUbuntuDynamicLinker(ubuntuRootfsDir, GuestArch.host()) && ready != null &&
            ready.distro.equals(Distro.UBUNTU_NOBLE.id, ignoreCase = true)
    }

    fun getInstalledUbuntuDesktop(): DesktopEnvironment {
        val ready = RootfsManifest.readFrom(ubuntuRootfsDir)
        if (ready != null && ready.desktop.isNotBlank()) {
            return detectDesktopInDir(ubuntuRootfsDir, DesktopEnvironment.fromId(ready.desktop))
        }
        return detectDesktopInDir(ubuntuRootfsDir, DesktopEnvironment.XFCE)
    }

    fun detectDesktopInDir(
        dir: File,
        fallback: DesktopEnvironment = DesktopEnvironment.XFCE
    ): DesktopEnvironment {
        val hasPlasma = File(dir, "usr/bin/startplasma-x11").exists()
        val hasXfce = File(dir, "usr/bin/startxfce4").exists()
        val hasDde = File(dir, "usr/bin/dde-session").exists() ||
            File(dir, "usr/bin/startdde").exists() ||
            File(dir, "usr/bin/dde-shell").exists()
        // Deepin golden rootfs intentionally ships XFCE as a fallback, so DDE must
        // win over XFCE/KDE when its session binaries are present.
        return when {
            hasDde -> DesktopEnvironment.DDE
            hasPlasma && !hasXfce -> DesktopEnvironment.KDE
            hasXfce && !hasPlasma -> DesktopEnvironment.XFCE
            hasPlasma -> DesktopEnvironment.KDE
            else -> fallback
        }
    }

    fun computeDirectorySizeBytes(dir: File): Long {
        if (!dir.exists()) return 0L
        var total = 0L
        val stack = ArrayDeque<File>()
        stack.addLast(dir)
        while (stack.isNotEmpty()) {
            val current = stack.removeLast()
            val names = current.list() ?: continue
            val base = current.path
            for (name in names) {
                val childPath = if (base.endsWith("/")) "$base$name" else "$base/$name"
                try {
                    val st = Os.lstat(childPath)
                    val type = st.st_mode and 0xF000
                    when (type) {
                        0x4000 -> stack.addLast(File(childPath)) // directory
                        0x8000 -> total += st.st_size // regular file
                        else -> Unit // skip symlinks, sockets, fifos
                    }
                } catch (_: Throwable) {
                    try {
                        val p = File(childPath).toPath()
                        if (!Files.isSymbolicLink(p)) {
                            if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
                                stack.addLast(File(childPath))
                            } else if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
                                total += Files.size(p)
                            }
                        }
                    } catch (_: Throwable) {
                    }
                }
            }
        }
        return total
    }

    fun deleteDirectoryRecursive(file: File) {
        deleteRecursive(file)
    }

    private fun hasUbuntuDynamicLinker(dir: File, arch: GuestArch = GuestArch.host()): Boolean {
        if (File(dir, arch.ldLinuxPath).exists()) return true
        if (File(dir, "usr/${arch.ldLinuxPath}").exists()) return true
        if (arch == GuestArch.AMD64) {
            return File(dir, "lib/x86_64-linux-gnu/ld-linux-x86-64.so.2").exists() ||
                File(dir, "usr/lib/ld-linux-x86-64.so.2").exists()
        }
        return false
    }

    fun getAvailableStorageBytes(): Long {
        return try {
            StatFs(context.filesDir.path).availableBytes
        } catch (t: Throwable) {
            Log.w(TAG, "StatFs failed: ${t.message}")
            0L
        }
    }

    fun hasEnoughSpaceForUbuntu(requiredBytes: Long = UBUNTU_MIN_FREE_BYTES): Boolean {
        return getAvailableStorageBytes() >= requiredBytes
    }

    fun hasEnoughSpaceForUbuntuDownload(): Boolean {
        return hasEnoughSpaceForUbuntu(UBUNTU_DOWNLOAD_MIN_FREE_BYTES)
    }

    fun installAlpine(
        onProgress: (stage: String, percent: Int) -> Unit
    ) {
        installAlpineToDir(rootfsDir) { p -> onProgress(p.stage, p.percent) }
    }

    fun installAlpineToDir(
        targetDir: File,
        isCancelled: () -> Boolean = { false },
        onProgress: (TransferProgress) -> Unit
    ) {
        val hostArch = GuestArch.host()
        val tarFile = File(context.cacheDir, "alpine-minirootfs-$ALPINE_VERSION-${hostArch.alpineArch}.tar.gz")
        if (!tarFile.exists() || tarFile.length() < 1_000_000L) {
            onProgress(TransferProgress("正在下载 Alpine $ALPINE_VERSION (${hostArch.alpineArch})...", 0))
            downloadFile(alpineUrl(hostArch), tarFile) { pct ->
                if (isCancelled()) throw InterruptedIOException("已取消下载")
                onProgress(TransferProgress("正在下载 Alpine $ALPINE_VERSION... $pct%", pct))
            }
        } else {
            onProgress(TransferProgress("使用已缓存的 Alpine 镜像包...", 40))
        }

        if (isCancelled()) throw InterruptedIOException("已取消创建")
        val parent = targetDir.parentFile ?: context.filesDir
        parent.mkdirs()
        val stagingDir = File(parent, "${targetDir.name}.tmp")
        if (stagingDir.exists()) {
            deleteRecursive(stagingDir)
        }
        stagingDir.mkdirs()

        try {
            onProgress(TransferProgress("正在解压 Alpine Linux...", 55))
            BufferedInputStream(FileInputStream(tarFile), 65536).use { raw ->
                GZIPInputStream(raw, 65536).use { gz ->
                    extractTar(gz, stagingDir)
                }
            }
            onProgress(TransferProgress("正在配置独立容器环境...", 92))
            ensureContainerConfig(
                targetDir = stagingDir,
                distro = ContainerDistro.ALPINE,
                aptMirror = MirrorConfig.DEFAULT_APT_MIRROR
            )
            atomicSwapRootfs(stagingDir, targetDir)
            onProgress(TransferProgress("Alpine $ALPINE_VERSION 就绪", 100))
            Log.i(TAG, "Alpine $ALPINE_VERSION installed at ${targetDir.absolutePath}")
        } catch (t: Throwable) {
            deleteRecursive(stagingDir)
            throw t
        }
    }

    fun fetchUbuntuSha256(
        mirror: MirrorPreset,
        arch: GuestArch = GuestArch.host(),
        desktop: DesktopEnvironment = DesktopEnvironment.XFCE
    ): String? {
        val shaUrl = MirrorConfig.buildSha256Url(mirror, arch, desktop)
        if (shaUrl.isBlank()) return null
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(shaUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 20_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "PocketLX/0.2")
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                Log.w(TAG, "Failed to fetch SHA-256 manifest ($code) from $shaUrl")
                return null
            }
            val text = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            RootfsManifest.parseSha256Manifest(text, MirrorConfig.archiveFilename(arch, desktop))
        } catch (t: Throwable) {
            Log.w(TAG, "Error fetching SHA-256 from $shaUrl: ${t.message}")
            null
        } finally {
            conn?.disconnect()
        }
    }

    fun installUbuntuFromMirror(
        mirror: MirrorPreset,
        aptMirror: AptMirrorPreset = MirrorConfig.DEFAULT_APT_MIRROR,
        expectedSha256: String? = null,
        requireManifestSha256: Boolean = true,
        desktop: DesktopEnvironment = DesktopEnvironment.XFCE,
        isCancelled: () -> Boolean = { false },
        onProgress: (TransferProgress) -> Unit
    ) {
        installUbuntuToDir(
            targetDir = ubuntuRootfsDir,
            mirror = mirror,
            aptMirror = aptMirror,
            expectedSha256 = expectedSha256,
            requireManifestSha256 = requireManifestSha256,
            desktop = desktop,
            isCancelled = isCancelled,
            onProgress = onProgress
        )
    }

    fun installUbuntuToDir(
        targetDir: File,
        mirror: MirrorPreset,
        aptMirror: AptMirrorPreset = MirrorConfig.DEFAULT_APT_MIRROR,
        expectedSha256: String? = null,
        requireManifestSha256: Boolean = true,
        desktop: DesktopEnvironment = DesktopEnvironment.XFCE,
        isCancelled: () -> Boolean = { false },
        onProgress: (TransferProgress) -> Unit
    ): DesktopEnvironment {
        val hostArch = GuestArch.host()
        val archiveUrl = MirrorConfig.buildArchiveUrl(mirror, hostArch, desktop)
        if (archiveUrl.isBlank()) {
            throw IllegalArgumentException("Invalid mirror URL: ${mirror.baseUrl}")
        }

        val cacheDir = File(context.cacheDir, "ubuntu_downloads").apply { mkdirs() }
        val archiveFile = File(cacheDir, MirrorConfig.archiveFilename(hostArch, desktop))
        val hasCachedCandidate = archiveFile.exists() && archiveFile.length() > 1_000_000L
        val preflightRequiredBytes =
            if (hasCachedCandidate) desktop.minFreeBytes else desktop.downloadMinFreeBytes

        if (!hasEnoughSpaceForUbuntu(preflightRequiredBytes)) {
            cleanupCachedUbuntuDownload(archiveFile, removePartAndMeta = true)
            val availMb = getAvailableStorageBytes() / (1024L * 1024L)
            val reqMb = preflightRequiredBytes / (1024L * 1024L)
            throw IllegalStateException(
                "Insufficient storage for Ubuntu 24.04 ${desktop.shortName}: ${availMb} MB available, at least ${reqMb} MB required"
            )
        }

        onProgress(TransferProgress("Fetching SHA-256 manifest...", 0))
        val resolvedSha256 = expectedSha256?.trim()?.lowercase()?.takeIf { it.length == 64 }
            ?: fetchUbuntuSha256(mirror, hostArch, desktop)

        if (requireManifestSha256 && resolvedSha256.isNullOrBlank()) {
            throw IllegalStateException(
                "Unable to retrieve SHA-256 manifest from ${MirrorConfig.buildSha256Url(mirror, hostArch, desktop)}"
            )
        }

        val needDownload = if (archiveFile.exists() && archiveFile.length() > 1_000_000L) {
            if (!resolvedSha256.isNullOrBlank()) {
                onProgress(TransferProgress("Verifying cached archive SHA-256...", 5))
                !RootfsManifest.verifySha256(archiveFile, resolvedSha256)
            } else {
                false
            }
        } else {
            true
        }

        if (needDownload) {
            if (archiveFile.exists()) {
                archiveFile.delete()
            }
            if (!hasEnoughSpaceForUbuntu(UBUNTU_DOWNLOAD_MIN_FREE_BYTES)) {
                cleanupCachedUbuntuDownload(archiveFile, removePartAndMeta = true)
                val availMb = getAvailableStorageBytes() / (1024L * 1024L)
                val reqMb = UBUNTU_DOWNLOAD_MIN_FREE_BYTES / (1024L * 1024L)
                throw IllegalStateException(
                    "Insufficient storage for Ubuntu 24.04 download: ${availMb} MB available, at least ${reqMb} MB required"
                )
            }
            try {
                downloadFileResumable(
                    urlStr = archiveUrl,
                    dest = archiveFile,
                    isCancelled = isCancelled
                ) { downloaded, total, bps ->
                    val pct = if (total > 0L) ((downloaded * 100L) / total).toInt().coerceIn(0, 100) else 0
                    onProgress(
                        TransferProgress(
                            stage = "Downloading Ubuntu $UBUNTU_VERSION...",
                            percent = pct,
                            bytesProcessed = downloaded,
                            totalBytes = total,
                            bytesPerSecond = bps
                        )
                    )
                }
            } catch (t: Throwable) {
                if (t !is InterruptedIOException && !hasEnoughSpaceForUbuntu(UBUNTU_MIN_FREE_BYTES)) {
                    cleanupCachedUbuntuDownload(archiveFile, removePartAndMeta = true)
                }
                throw t
            }
        }

        if (!resolvedSha256.isNullOrBlank()) {
            onProgress(TransferProgress("Verifying SHA-256 checksum...", 100))
            val actual = RootfsManifest.computeSha256(archiveFile)
            if (!actual.equals(resolvedSha256, ignoreCase = true)) {
                cleanupCachedUbuntuDownload(archiveFile, removePartAndMeta = true)
                throw IllegalStateException(
                    "SHA-256 verification failed (expected=$resolvedSha256, actual=$actual)"
                )
            }
        }

        val detected = installUbuntuFromArchiveInternal(
            targetDir = targetDir,
            archiveFile = archiveFile,
            expectedSha256 = resolvedSha256,
            skipSha256Verify = !resolvedSha256.isNullOrBlank(),
            aptMirror = aptMirror,
            expectedDesktop = desktop,
            onProgress = onProgress
        )

        // Clean cached download after atomic install succeeds to reclaim flash space
        cleanupCachedUbuntuDownload(archiveFile, removePartAndMeta = true)
        return detected
    }

    private data class DebianFamilySpec(
        val label: String,
        val distro: ContainerDistro,
        val readyDistro: Distro,
        val version: String,
        val minFreeBytes: Long,
        val downloadMinFreeBytes: Long,
        val cacheSubdir: String,
        val archiveFilename: (GuestArch, DesktopEnvironment) -> String,
        val archiveUrl: (MirrorPreset, GuestArch, DesktopEnvironment) -> String,
        val sha256Url: (MirrorPreset, GuestArch, DesktopEnvironment) -> String
    )

    private val DEBIAN_SPEC = DebianFamilySpec(
        label = "Debian $DEBIAN_VERSION",
        distro = ContainerDistro.DEBIAN,
        readyDistro = Distro.DEBIAN_BOOKWORM,
        version = DEBIAN_VERSION,
        minFreeBytes = DEBIAN_MIN_FREE_BYTES,
        downloadMinFreeBytes = DEBIAN_DOWNLOAD_MIN_FREE_BYTES,
        cacheSubdir = "debian_downloads",
        archiveFilename = { arch, desktop -> MirrorConfig.debianArchiveFilename(arch, desktop) },
        archiveUrl = { mirror, arch, desktop -> MirrorConfig.buildDebianArchiveUrl(mirror, arch, desktop) },
        sha256Url = { mirror, arch, desktop -> MirrorConfig.buildDebianSha256Url(mirror, arch, desktop) }
    )

    private val DEEPIN_SPEC = DebianFamilySpec(
        label = "Deepin $DEEPIN_VERSION",
        distro = ContainerDistro.DEEPIN,
        readyDistro = Distro.DEEPIN_CRIMSON,
        version = DEEPIN_VERSION,
        minFreeBytes = DEEPIN_MIN_FREE_BYTES,
        downloadMinFreeBytes = DEEPIN_DOWNLOAD_MIN_FREE_BYTES,
        cacheSubdir = "deepin_downloads",
        archiveFilename = { arch, desktop -> MirrorConfig.deepinArchiveFilename(arch, desktop) },
        archiveUrl = { mirror, arch, desktop -> MirrorConfig.buildDeepinArchiveUrl(mirror, arch, desktop) },
        sha256Url = { mirror, arch, desktop -> MirrorConfig.buildDeepinSha256Url(mirror, arch, desktop) }
    )

    fun fetchDebianSha256(
        mirror: MirrorPreset,
        arch: GuestArch = GuestArch.host(),
        desktop: DesktopEnvironment = DesktopEnvironment.XFCE
    ): String? = fetchDebianFamilySha256(DEBIAN_SPEC, mirror, arch, desktop)

    fun fetchDeepinSha256(
        mirror: MirrorPreset,
        arch: GuestArch = GuestArch.host(),
        desktop: DesktopEnvironment = DesktopEnvironment.DDE
    ): String? = fetchDebianFamilySha256(DEEPIN_SPEC, mirror, arch, desktop)

    private fun fetchDebianFamilySha256(
        spec: DebianFamilySpec,
        mirror: MirrorPreset,
        arch: GuestArch,
        desktop: DesktopEnvironment
    ): String? {
        val shaUrl = spec.sha256Url(mirror, arch, desktop)
        if (shaUrl.isBlank()) return null
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(shaUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 20_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "PocketLX/0.2")
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                Log.w(TAG, "Failed to fetch ${spec.label} SHA-256 manifest ($code) from $shaUrl")
                return null
            }
            val text = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            RootfsManifest.parseSha256Manifest(text, spec.archiveFilename(arch, desktop))
        } catch (t: Throwable) {
            Log.w(TAG, "Error fetching ${spec.label} SHA-256 from $shaUrl: ${t.message}")
            null
        } finally {
            conn?.disconnect()
        }
    }

    fun installDebianToDir(
        targetDir: File,
        mirror: MirrorPreset,
        aptMirror: AptMirrorPreset = MirrorConfig.DEFAULT_APT_MIRROR,
        expectedSha256: String? = null,
        requireManifestSha256: Boolean = true,
        desktop: DesktopEnvironment = DesktopEnvironment.XFCE,
        isCancelled: () -> Boolean = { false },
        onProgress: (TransferProgress) -> Unit
    ): DesktopEnvironment = installDebianFamilyToDir(
        spec = DEBIAN_SPEC,
        targetDir = targetDir,
        mirror = mirror,
        aptMirror = aptMirror,
        expectedSha256 = expectedSha256,
        requireManifestSha256 = requireManifestSha256,
        desktop = desktop,
        isCancelled = isCancelled,
        onProgress = onProgress
    )

    fun installDeepinToDir(
        targetDir: File,
        mirror: MirrorPreset,
        aptMirror: AptMirrorPreset = MirrorConfig.DEFAULT_APT_MIRROR,
        expectedSha256: String? = null,
        requireManifestSha256: Boolean = true,
        desktop: DesktopEnvironment = DesktopEnvironment.DDE,
        isCancelled: () -> Boolean = { false },
        onProgress: (TransferProgress) -> Unit
    ): DesktopEnvironment = installDebianFamilyToDir(
        spec = DEEPIN_SPEC,
        targetDir = targetDir,
        mirror = mirror,
        aptMirror = aptMirror,
        expectedSha256 = expectedSha256,
        requireManifestSha256 = requireManifestSha256,
        desktop = desktop,
        isCancelled = isCancelled,
        onProgress = onProgress
    )

    private fun installDebianFamilyToDir(
        spec: DebianFamilySpec,
        targetDir: File,
        mirror: MirrorPreset,
        aptMirror: AptMirrorPreset,
        expectedSha256: String?,
        requireManifestSha256: Boolean,
        desktop: DesktopEnvironment,
        isCancelled: () -> Boolean,
        onProgress: (TransferProgress) -> Unit
    ): DesktopEnvironment {
        val hostArch = GuestArch.host()
        val archiveUrl = spec.archiveUrl(mirror, hostArch, desktop)
        if (archiveUrl.isBlank()) {
            throw IllegalArgumentException("Invalid mirror URL: ${mirror.baseUrl}")
        }

        val cacheDir = File(context.cacheDir, spec.cacheSubdir).apply { mkdirs() }
        val archiveFile = File(cacheDir, spec.archiveFilename(hostArch, desktop))
        val hasCachedCandidate = archiveFile.exists() && archiveFile.length() > 1_000_000L
        val preflightRequiredBytes =
            if (hasCachedCandidate) spec.minFreeBytes else spec.downloadMinFreeBytes

        if (!hasEnoughSpaceForUbuntu(preflightRequiredBytes)) {
            cleanupCachedUbuntuDownload(archiveFile, removePartAndMeta = true)
            val availMb = getAvailableStorageBytes() / (1024L * 1024L)
            val reqMb = preflightRequiredBytes / (1024L * 1024L)
            throw IllegalStateException(
                "Insufficient storage for ${spec.label} ${desktop.shortName}: ${availMb} MB available, at least ${reqMb} MB required"
            )
        }

        onProgress(TransferProgress("Fetching ${spec.label} SHA-256 manifest...", 0))
        val resolvedSha256 = expectedSha256?.trim()?.lowercase()?.takeIf { it.length == 64 }
            ?: fetchDebianFamilySha256(spec, mirror, hostArch, desktop)

        if (requireManifestSha256 && resolvedSha256.isNullOrBlank()) {
            throw IllegalStateException(
                "Unable to retrieve SHA-256 manifest from ${spec.sha256Url(mirror, hostArch, desktop)}"
            )
        }

        val needDownload = if (archiveFile.exists() && archiveFile.length() > 1_000_000L) {
            if (!resolvedSha256.isNullOrBlank()) {
                onProgress(TransferProgress("Verifying cached archive SHA-256...", 5))
                !RootfsManifest.verifySha256(archiveFile, resolvedSha256)
            } else {
                false
            }
        } else {
            true
        }

        if (needDownload) {
            if (archiveFile.exists()) {
                archiveFile.delete()
            }
            if (!hasEnoughSpaceForUbuntu(spec.downloadMinFreeBytes)) {
                cleanupCachedUbuntuDownload(archiveFile, removePartAndMeta = true)
                val availMb = getAvailableStorageBytes() / (1024L * 1024L)
                val reqMb = spec.downloadMinFreeBytes / (1024L * 1024L)
                throw IllegalStateException(
                    "Insufficient storage for ${spec.label} download: ${availMb} MB available, at least ${reqMb} MB required"
                )
            }
            try {
                downloadFileResumable(
                    urlStr = archiveUrl,
                    dest = archiveFile,
                    isCancelled = isCancelled
                ) { downloaded, total, bps ->
                    val pct = if (total > 0L) ((downloaded * 100L) / total).toInt().coerceIn(0, 100) else 0
                    onProgress(
                        TransferProgress(
                            stage = "Downloading ${spec.label}...",
                            percent = pct,
                            bytesProcessed = downloaded,
                            totalBytes = total,
                            bytesPerSecond = bps
                        )
                    )
                }
            } catch (t: Throwable) {
                if (t !is InterruptedIOException && !hasEnoughSpaceForUbuntu(spec.minFreeBytes)) {
                    cleanupCachedUbuntuDownload(archiveFile, removePartAndMeta = true)
                }
                throw t
            }
        }

        if (!resolvedSha256.isNullOrBlank()) {
            onProgress(TransferProgress("Verifying SHA-256 checksum...", 100))
            val actual = RootfsManifest.computeSha256(archiveFile)
            if (!actual.equals(resolvedSha256, ignoreCase = true)) {
                cleanupCachedUbuntuDownload(archiveFile, removePartAndMeta = true)
                throw IllegalStateException(
                    "SHA-256 verification failed (expected=$resolvedSha256, actual=$actual)"
                )
            }
        }

        val targetParent = targetDir.parentFile ?: context.filesDir
        targetParent.mkdirs()
        val stagingDir = File(targetParent, "${targetDir.name}.tmp")
        if (stagingDir.exists()) {
            onProgress(TransferProgress("Cleaning previous staging directory...", 0))
            deleteRecursive(stagingDir)
        }
        if (!stagingDir.mkdirs()) {
            throw IllegalStateException("Failed to create staging dir: ${stagingDir.absolutePath}")
        }

        try {
            onProgress(TransferProgress("Extracting ${spec.label} (.tar.zst)...", 0))
            val t0 = System.nanoTime()
            val rc = PocketLxZstdNative.nativeExtractTarZst(
                archivePath = archiveFile.absolutePath,
                destDir = stagingDir.absolutePath,
                progressCallback = PocketLxZstdNative.ProgressListener { bytesRead, totalBytes ->
                    val pct = if (totalBytes > 0L) {
                        ((bytesRead * 95L) / totalBytes).toInt().coerceIn(0, 95)
                    } else {
                        0
                    }
                    val elapsedNs = (System.nanoTime() - t0).coerceAtLeast(1L)
                    val bps = (bytesRead * 1_000_000_000L) / elapsedNs
                    onProgress(
                        TransferProgress(
                            stage = "Extracting ${spec.label}... $pct%",
                            percent = pct,
                            bytesProcessed = bytesRead,
                            totalBytes = totalBytes,
                            bytesPerSecond = bps
                        )
                    )
                }
            )
            if (rc != 0) {
                throw IllegalStateException("nativeExtractTarZst failed with code $rc")
            }

            if (!hasUbuntuDynamicLinker(stagingDir, hostArch)) {
                throw IllegalStateException("Extracted rootfs missing ${hostArch.ldLinuxPath}")
            }

            onProgress(TransferProgress("Configuring ${spec.label}...", 97))
            val detectedDesktop = detectDesktopInDir(stagingDir, desktop)
            ensureContainerConfig(
                targetDir = stagingDir,
                distro = spec.distro,
                aptMirror = aptMirror
            )

            val verifiedSha = resolvedSha256 ?: RootfsManifest.computeSha256(archiveFile)
            RootfsManifest.writeReadySentinel(
                stagingDir,
                RootfsReadySentinel(
                    distro = spec.readyDistro.id,
                    version = spec.version,
                    sha256 = verifiedSha,
                    extractedAt = System.currentTimeMillis(),
                    desktop = detectedDesktop.id
                )
            )

            onProgress(TransferProgress("Finalizing rootfs...", 99))
            atomicSwapRootfs(stagingDir, targetDir)
            cleanupCachedUbuntuDownload(archiveFile, removePartAndMeta = true)

            onProgress(TransferProgress("${spec.label} ready", 100))
            Log.i(TAG, "${spec.label} installed atomically at ${targetDir.absolutePath}")
            return detectedDesktop
        } catch (t: Throwable) {
            deleteRecursive(stagingDir)
            if (isArchiveInCacheDir(archiveFile)) {
                cleanupCachedUbuntuDownload(archiveFile, removePartAndMeta = true)
            }
            throw t
        }
    }

    fun installArchToDir(
        targetDir: File,
        aptMirror: AptMirrorPreset = MirrorConfig.DEFAULT_APT_MIRROR,
        isCancelled: () -> Boolean = { false },
        onProgress: (TransferProgress) -> Unit
    ) {
        val hostArch = GuestArch.host()
        val cacheDir = File(context.cacheDir, "arch_downloads").apply { mkdirs() }
        val archiveName = MirrorConfig.archBootstrapFilename(hostArch)
        val archiveFile = File(cacheDir, archiveName)
        val hasCached = archiveFile.exists() && archiveFile.length() > 10_000_000L
        val requiredBytes = if (hasCached) ARCH_MIN_FREE_BYTES else ARCH_DOWNLOAD_MIN_FREE_BYTES

        if (!hasEnoughSpaceForUbuntu(requiredBytes)) {
            cleanupCachedUbuntuDownload(archiveFile, removePartAndMeta = true)
            val availMb = getAvailableStorageBytes() / (1024L * 1024L)
            val reqMb = requiredBytes / (1024L * 1024L)
            throw IllegalStateException(
                "Insufficient storage for Arch Linux: ${availMb} MB available, at least ${reqMb} MB required"
            )
        }

        if (!hasCached) {
            val urls = MirrorConfig.archBootstrapUrls(hostArch, aptMirror)
            var lastError: Throwable? = null
            var downloadedOk = false
            for ((idx, url) in urls.withIndex()) {
                if (isCancelled()) throw InterruptedIOException("已取消下载")
                try {
                    onProgress(
                        TransferProgress(
                            stage = if (idx == 0) {
                                "正在下载 Arch Linux (${hostArch.alpineArch})..."
                            } else {
                                "正在切换备用镜像下载 Arch Linux..."
                            },
                            percent = 0
                        )
                    )
                    downloadFileResumable(
                        urlStr = url,
                        dest = archiveFile,
                        isCancelled = isCancelled
                    ) { downloaded, total, bps ->
                        val pct = if (total > 0L) ((downloaded * 100L) / total).toInt().coerceIn(0, 100) else 0
                        onProgress(
                            TransferProgress(
                                stage = "正在下载 Arch Linux... $pct%",
                                percent = pct,
                                bytesProcessed = downloaded,
                                totalBytes = total,
                                bytesPerSecond = bps
                            )
                        )
                    }
                    downloadedOk = true
                    break
                } catch (e: InterruptedIOException) {
                    throw e
                } catch (t: Throwable) {
                    Log.w(TAG, "Arch download failed from $url: ${t.message}")
                    lastError = t
                    cleanupCachedUbuntuDownload(archiveFile, removePartAndMeta = true)
                }
            }
            if (!downloadedOk) {
                throw lastError ?: IllegalStateException("无法下载 Arch Linux 镜像包")
            }
        } else {
            onProgress(TransferProgress("使用已缓存的 Arch Linux 镜像包...", 20))
        }

        if (isCancelled()) throw InterruptedIOException("已取消创建")
        val targetParent = targetDir.parentFile ?: context.filesDir
        targetParent.mkdirs()
        val stagingDir = File(targetParent, "${targetDir.name}.tmp")
        if (stagingDir.exists()) {
            deleteRecursive(stagingDir)
        }
        if (!stagingDir.mkdirs()) {
            throw IllegalStateException("Failed to create staging dir: ${stagingDir.absolutePath}")
        }

        var rootfsStaging = stagingDir
        try {
            if (archiveName.endsWith(".tar.zst", ignoreCase = true)) {
                onProgress(TransferProgress("正在解压 Arch Linux (.tar.zst)...", 20))
                val t0 = System.nanoTime()
                val rc = PocketLxZstdNative.nativeExtractTarZst(
                    archivePath = archiveFile.absolutePath,
                    destDir = stagingDir.absolutePath,
                    progressCallback = PocketLxZstdNative.ProgressListener { bytesRead, totalBytes ->
                        val pct = if (totalBytes > 0L) {
                            20 + ((bytesRead * 70L) / totalBytes).toInt().coerceIn(0, 70)
                        } else {
                            40
                        }
                        val elapsedNs = (System.nanoTime() - t0).coerceAtLeast(1L)
                        val bps = (bytesRead * 1_000_000_000L) / elapsedNs
                        onProgress(
                            TransferProgress(
                                stage = "正在解压 Arch Linux... $pct%",
                                percent = pct,
                                bytesProcessed = bytesRead,
                                totalBytes = totalBytes,
                                bytesPerSecond = bps
                            )
                        )
                    }
                )
                if (rc != 0) {
                    throw IllegalStateException("nativeExtractTarZst failed with code $rc")
                }
                val nestedRoot = File(stagingDir, "root.x86_64")
                if (nestedRoot.isDirectory && !File(stagingDir, "usr").exists()) {
                    rootfsStaging = nestedRoot
                }
            } else {
                val totalBytes = archiveFile.length().coerceAtLeast(1L)
                val t0 = System.nanoTime()
                var lastReportMs = 0L
                var bytesReadTotal = 0L
                onProgress(TransferProgress("正在解压 Arch Linux (.tar.gz)... 20%", 20, 0L, totalBytes))
                val countingStream = object : java.io.FilterInputStream(FileInputStream(archiveFile)) {
                    private fun onRead(count: Int) {
                        if (count <= 0) return
                        bytesReadTotal += count
                        val nowMs = System.nanoTime() / 1_000_000L
                        if (nowMs - lastReportMs >= 150L || bytesReadTotal >= totalBytes) {
                            lastReportMs = nowMs
                            val pct = (20 + ((bytesReadTotal * 70L) / totalBytes).toInt()).coerceIn(20, 90)
                            val elapsedNs = (System.nanoTime() - t0).coerceAtLeast(1L)
                            val bps = (bytesReadTotal * 1_000_000_000L) / elapsedNs
                            onProgress(
                                TransferProgress(
                                    stage = "正在解压 Arch Linux... $pct%",
                                    percent = pct,
                                    bytesProcessed = bytesReadTotal,
                                    totalBytes = totalBytes,
                                    bytesPerSecond = bps
                                )
                            )
                        }
                    }

                    override fun read(): Int {
                        val b = super.read()
                        if (b >= 0) onRead(1)
                        return b
                    }

                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        val n = super.read(b, off, len)
                        onRead(n)
                        return n
                    }
                }
                BufferedInputStream(countingStream, 65536).use { raw ->
                    GZIPInputStream(raw, 65536).use { gz ->
                        extractTar(gz, stagingDir, isCancelled)
                    }
                }
            }

            val hasShell = listOf("bin/bash", "usr/bin/bash", "bin/sh", "usr/bin/sh")
                .any { File(rootfsStaging, it).exists() }
            if (!hasShell || !hasAnyDynamicLinker(rootfsStaging)) {
                throw IllegalStateException("Arch Linux 镜像包内容无效：缺少 shell 或动态链接器")
            }

            onProgress(TransferProgress("正在配置 Arch Linux 滚动更新环境...", 94))
            ensureContainerConfig(
                targetDir = rootfsStaging,
                distro = ContainerDistro.ARCH,
                aptMirror = aptMirror
            )
            val sha256 = RootfsManifest.computeSha256(archiveFile)
            RootfsManifest.writeReadySentinel(
                rootfsStaging,
                RootfsReadySentinel(
                    distro = Distro.ARCH_LINUX.id,
                    version = ARCH_VERSION,
                    sha256 = sha256,
                    extractedAt = System.currentTimeMillis(),
                    desktop = DesktopEnvironment.NONE.id
                )
            )
            onProgress(TransferProgress("正在完成安装...", 98))
            atomicSwapRootfs(rootfsStaging, targetDir)
            if (rootfsStaging != stagingDir && stagingDir.exists()) {
                deleteRecursive(stagingDir)
            }
            cleanupCachedUbuntuDownload(archiveFile, removePartAndMeta = true)
            onProgress(TransferProgress("Arch Linux 已就绪", 100))
            Log.i(TAG, "Arch Linux installed at ${targetDir.absolutePath}")
        } catch (t: Throwable) {
            deleteRecursive(stagingDir)
            if (t !is InterruptedIOException) {
                cleanupCachedUbuntuDownload(archiveFile, removePartAndMeta = true)
            }
            throw t
        }
    }

    fun importUbuntuFromUri(
        uri: Uri,
        aptMirror: AptMirrorPreset = MirrorConfig.DEFAULT_APT_MIRROR,
        expectedSha256: String? = null,
        isCancelled: () -> Boolean = { false },
        onProgress: (TransferProgress) -> Unit
    ) {
        if (!hasEnoughSpaceForUbuntu(UBUNTU_DOWNLOAD_MIN_FREE_BYTES)) {
            val availMb = getAvailableStorageBytes() / (1024L * 1024L)
            val reqMb = UBUNTU_DOWNLOAD_MIN_FREE_BYTES / (1024L * 1024L)
            throw IllegalStateException(
                "Insufficient storage for Ubuntu 24.04 import: ${availMb} MB available, at least ${reqMb} MB required"
            )
        }

        val cacheDir = File(context.cacheDir, "ubuntu_downloads").apply { mkdirs() }
        val stagedArchive = File(cacheDir, "ubuntu-import.tar.zst")
        val partFile = File(cacheDir, "ubuntu-import.tar.zst.part")
        if (partFile.exists()) partFile.delete()
        if (stagedArchive.exists()) stagedArchive.delete()

        onProgress(TransferProgress("Copying local .tar.zst archive...", 0))
        val inputStream = context.contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("Cannot open selected URI: $uri")

        try {
            inputStream.use { input ->
                FileOutputStream(partFile).use { output ->
                    val buf = ByteArray(64 * 1024)
                    var copied = 0L
                    val t0 = System.nanoTime()
                    while (true) {
                        if (isCancelled()) throw InterruptedIOException("Import cancelled")
                        val n = input.read(buf)
                        if (n <= 0) break
                        output.write(buf, 0, n)
                        copied += n
                        val elapsedNs = (System.nanoTime() - t0).coerceAtLeast(1L)
                        val bps = (copied * 1_000_000_000L) / elapsedNs
                        onProgress(
                            TransferProgress(
                                stage = "Copying local .tar.zst archive...",
                                percent = 0,
                                bytesProcessed = copied,
                                totalBytes = 0L,
                                bytesPerSecond = bps
                            )
                        )
                    }
                }
            }
            if (!partFile.renameTo(stagedArchive)) {
                throw IllegalStateException("Failed to stage imported archive")
            }

            if (!expectedSha256.isNullOrBlank()) {
                onProgress(TransferProgress("Verifying SHA-256 checksum...", 100))
                val actual = RootfsManifest.computeSha256(stagedArchive)
                if (!actual.equals(expectedSha256.trim(), ignoreCase = true)) {
                    throw IllegalStateException(
                        "Imported archive SHA-256 mismatch (expected=${expectedSha256.trim()}, actual=$actual)"
                    )
                }
            }

            installUbuntuFromArchive(
                archiveFile = stagedArchive,
                expectedSha256 = expectedSha256,
                aptMirror = aptMirror,
                onProgress = onProgress
            )
        } finally {
            partFile.delete()
            stagedArchive.delete()
        }
    }

    fun installUbuntuFromArchive(
        archiveFile: File,
        expectedSha256: String? = null,
        aptMirror: AptMirrorPreset = MirrorConfig.DEFAULT_APT_MIRROR,
        onProgress: (TransferProgress) -> Unit
    ) {
        installUbuntuFromArchiveInternal(
            archiveFile = archiveFile,
            expectedSha256 = expectedSha256,
            skipSha256Verify = false,
            aptMirror = aptMirror,
            onProgress = onProgress
        )
    }

    private fun installUbuntuFromArchiveInternal(
        archiveFile: File,
        expectedSha256: String?,
        skipSha256Verify: Boolean,
        aptMirror: AptMirrorPreset,
        expectedDesktop: DesktopEnvironment = DesktopEnvironment.XFCE,
        targetDir: File = ubuntuRootfsDir,
        onProgress: (TransferProgress) -> Unit
    ): DesktopEnvironment {
        if (!archiveFile.exists() || !archiveFile.isFile) {
            throw IllegalArgumentException("Archive file does not exist: ${archiveFile.absolutePath}")
        }
        val cleanCachedOnFailure = isArchiveInCacheDir(archiveFile)
        if (!hasEnoughSpaceForUbuntu(UBUNTU_MIN_FREE_BYTES)) {
            if (cleanCachedOnFailure) {
                cleanupCachedUbuntuDownload(archiveFile, removePartAndMeta = true)
            }
            val availMb = getAvailableStorageBytes() / (1024L * 1024L)
            val reqMb = UBUNTU_MIN_FREE_BYTES / (1024L * 1024L)
            throw IllegalStateException(
                "Insufficient storage for Ubuntu 24.04 extraction: ${availMb} MB available, at least ${reqMb} MB required"
            )
        }

        val normalizedExpected = expectedSha256?.trim()?.lowercase()
        val verifiedSha256 = if (!normalizedExpected.isNullOrEmpty()) {
            if (normalizedExpected.length != 64) {
                if (cleanCachedOnFailure) {
                    cleanupCachedUbuntuDownload(archiveFile, removePartAndMeta = true)
                }
                throw IllegalArgumentException("Invalid expected SHA-256 length: ${normalizedExpected.length}")
            }
            if (!skipSha256Verify) {
                onProgress(TransferProgress("Verifying SHA-256 checksum...", 0))
                val actual = RootfsManifest.computeSha256(archiveFile)
                if (!actual.equals(normalizedExpected, ignoreCase = true)) {
                    if (cleanCachedOnFailure) {
                        cleanupCachedUbuntuDownload(archiveFile, removePartAndMeta = true)
                    }
                    throw IllegalStateException(
                        "SHA-256 verification failed (expected=$normalizedExpected, actual=$actual)"
                    )
                }
            }
            normalizedExpected
        } else {
            onProgress(TransferProgress("Computing archive SHA-256...", 0))
            RootfsManifest.computeSha256(archiveFile)
        }

        val targetParent = targetDir.parentFile ?: context.filesDir
        targetParent.mkdirs()
        val stagingDir = File(targetParent, "${targetDir.name}.tmp")
        if (stagingDir.exists()) {
            onProgress(TransferProgress("Cleaning previous staging directory...", 0))
            deleteRecursive(stagingDir)
        }
        if (!stagingDir.mkdirs()) {
            throw IllegalStateException("Failed to create staging dir: ${stagingDir.absolutePath}")
        }

        try {
            onProgress(TransferProgress("Extracting Ubuntu $UBUNTU_VERSION (.tar.zst)...", 0))
            val t0 = System.nanoTime()
            val rc = PocketLxZstdNative.nativeExtractTarZst(
                archivePath = archiveFile.absolutePath,
                destDir = stagingDir.absolutePath,
                progressCallback = PocketLxZstdNative.ProgressListener { bytesRead, totalBytes ->
                    val pct = if (totalBytes > 0L) {
                        ((bytesRead * 95L) / totalBytes).toInt().coerceIn(0, 95)
                    } else {
                        0
                    }
                    val elapsedNs = (System.nanoTime() - t0).coerceAtLeast(1L)
                    val bps = (bytesRead * 1_000_000_000L) / elapsedNs
                    onProgress(
                        TransferProgress(
                            stage = "Extracting Ubuntu $UBUNTU_VERSION... $pct%",
                            percent = pct,
                            bytesProcessed = bytesRead,
                            totalBytes = totalBytes,
                            bytesPerSecond = bps
                        )
                    )
                }
            )
            if (rc != 0) {
                throw IllegalStateException("nativeExtractTarZst failed with code $rc")
            }

            val hostArch = GuestArch.host()
            if (!hasUbuntuDynamicLinker(stagingDir, hostArch)) {
                throw IllegalStateException("Extracted rootfs missing ${hostArch.ldLinuxPath}")
            }

            onProgress(TransferProgress("Configuring Ubuntu $UBUNTU_VERSION...", 97))
            val detectedDesktop = detectDesktopInDir(stagingDir, expectedDesktop)
            ensureUbuntuConfigInternal(stagingDir, aptMirror)

            RootfsManifest.writeReadySentinel(
                stagingDir,
                RootfsReadySentinel(
                    distro = Distro.UBUNTU_NOBLE.id,
                    version = UBUNTU_VERSION,
                    sha256 = verifiedSha256,
                    extractedAt = System.currentTimeMillis(),
                    desktop = detectedDesktop.id
                )
            )

            onProgress(TransferProgress("Finalizing rootfs...", 99))
            atomicSwapRootfs(stagingDir, targetDir)

            onProgress(TransferProgress("Ubuntu $UBUNTU_VERSION ready", 100))
            Log.i(TAG, "Ubuntu $UBUNTU_VERSION installed atomically at ${targetDir.absolutePath}")
            return detectedDesktop
        } catch (t: Throwable) {
            deleteRecursive(stagingDir)
            if (cleanCachedOnFailure) {
                cleanupCachedUbuntuDownload(archiveFile, removePartAndMeta = true)
            }
            throw t
        }
    }

    private fun isArchiveInCacheDir(file: File): Boolean {
        return try {
            val cacheCanonical = context.cacheDir.canonicalPath.trimEnd(File.separatorChar) + File.separator
            file.canonicalPath.startsWith(cacheCanonical)
        } catch (_: Throwable) {
            false
        }
    }

    private fun cleanupCachedUbuntuDownload(archiveFile: File, removePartAndMeta: Boolean) {
        try {
            if (archiveFile.exists()) {
                archiveFile.delete()
            }
            if (removePartAndMeta) {
                val parent = archiveFile.parentFile
                if (parent != null) {
                    File(parent, "${archiveFile.name}.part").delete()
                    File(parent, "${archiveFile.name}.meta").delete()
                }
            }
        } catch (_: Throwable) {
        }
    }

    fun importArchiveToDir(
        uri: Uri,
        targetDir: File,
        distro: ContainerDistro,
        aptMirror: AptMirrorPreset = MirrorConfig.DEFAULT_APT_MIRROR,
        preferredDesktop: DesktopEnvironment? = null,
        isCancelled: () -> Boolean = { false },
        onProgress: (TransferProgress) -> Unit
    ): DesktopEnvironment {
        val cacheDir = File(context.cacheDir, "container_imports").apply { mkdirs() }
        val stagedArchive = File(cacheDir, "import-${UUID.randomUUID().toString().take(8)}.bin")
        val partFile = File(cacheDir, "${stagedArchive.name}.part")
        if (partFile.exists()) partFile.delete()

        onProgress(TransferProgress("正在读取本地镜像包...", 0))
        val inputStream = context.contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("无法打开所选文件: $uri")

        try {
            inputStream.use { input ->
                FileOutputStream(partFile).use { output ->
                    val buf = ByteArray(64 * 1024)
                    var copied = 0L
                    val t0 = System.nanoTime()
                    while (true) {
                        if (isCancelled()) throw InterruptedIOException("已取消导入")
                        val n = input.read(buf)
                        if (n <= 0) break
                        output.write(buf, 0, n)
                        copied += n
                        val elapsedNs = (System.nanoTime() - t0).coerceAtLeast(1L)
                        val bps = (copied * 1_000_000_000L) / elapsedNs
                        onProgress(
                            TransferProgress(
                                stage = "正在读取本地镜像包...",
                                percent = 15,
                                bytesProcessed = copied,
                                totalBytes = 0L,
                                bytesPerSecond = bps
                            )
                        )
                    }
                }
            }
            if (!partFile.renameTo(stagedArchive)) {
                throw IllegalStateException("无法暂存导入镜像包")
            }

            val targetParent = targetDir.parentFile ?: context.filesDir
            targetParent.mkdirs()
            val stagingDir = File(targetParent, "${targetDir.name}.tmp")
            if (stagingDir.exists()) deleteRecursive(stagingDir)
            stagingDir.mkdirs()

            try {
                val magic = ByteArray(4)
                val magicRead = FileInputStream(stagedArchive).use { it.read(magic) }
                val isZstd = magicRead >= 4 &&
                    (magic[0].toInt() and 0xFF) == 0x28 &&
                    (magic[1].toInt() and 0xFF) == 0xB5 &&
                    (magic[2].toInt() and 0xFF) == 0x2F &&
                    (magic[3].toInt() and 0xFF) == 0xFD
                val isGzip = magicRead >= 2 &&
                    (magic[0].toInt() and 0xFF) == 0x1F &&
                    (magic[1].toInt() and 0xFF) == 0x8B

                if (isZstd) {
                    onProgress(TransferProgress("正在解压 .tar.zst 镜像包...", 25))
                    val t0 = System.nanoTime()
                    val rc = PocketLxZstdNative.nativeExtractTarZst(
                        archivePath = stagedArchive.absolutePath,
                        destDir = stagingDir.absolutePath,
                        progressCallback = PocketLxZstdNative.ProgressListener { bytesRead, totalBytes ->
                            val pct = if (totalBytes > 0L) {
                                25 + ((bytesRead * 65L) / totalBytes).toInt().coerceIn(0, 65)
                            } else 50
                            val elapsedNs = (System.nanoTime() - t0).coerceAtLeast(1L)
                            val bps = (bytesRead * 1_000_000_000L) / elapsedNs
                            onProgress(
                                TransferProgress(
                                    stage = "正在解压 .tar.zst... $pct%",
                                    percent = pct,
                                    bytesProcessed = bytesRead,
                                    totalBytes = totalBytes,
                                    bytesPerSecond = bps
                                )
                            )
                        }
                    )
                    if (rc != 0) throw IllegalStateException("解压 .tar.zst 失败 (code=$rc)")
                } else if (isGzip) {
                    onProgress(TransferProgress("正在解压 .tar.gz 镜像包...", 35))
                    BufferedInputStream(FileInputStream(stagedArchive), 65536).use { raw ->
                        GZIPInputStream(raw, 65536).use { gz ->
                            extractTar(gz, stagingDir, isCancelled)
                        }
                    }
                } else {
                    onProgress(TransferProgress("正在解压 .tar 镜像包...", 35))
                    BufferedInputStream(FileInputStream(stagedArchive), 65536).use { raw ->
                        extractTar(raw, stagingDir, isCancelled)
                    }
                }

                val rootfsStaging = resolveExtractedRootfsDir(stagingDir)
                val hasShell = listOf("bin/sh", "usr/bin/sh", "bin/bash", "usr/bin/bash")
                    .any { File(rootfsStaging, it).exists() }
                val hasLinker = hasAnyDynamicLinker(rootfsStaging)
                if (!hasShell && !hasLinker) {
                    throw IllegalStateException("镜像包内容无效：未找到 /bin/sh 或动态链接器")
                }

                val sha256 = RootfsManifest.computeSha256(stagedArchive)
                val fallbackDesktop = preferredDesktop ?: DesktopEnvironment.NONE
                val detectedDesktop = detectDesktopInDir(rootfsStaging, fallbackDesktop)
                onProgress(TransferProgress("正在配置独立容器环境...", 94))
                ensureContainerConfig(
                    targetDir = rootfsStaging,
                    distro = distro,
                    aptMirror = aptMirror
                )
                RootfsManifest.writeReadySentinel(
                    rootfsStaging,
                    RootfsReadySentinel(
                        distro = distro.id,
                        version = distro.defaultVersion,
                        sha256 = sha256,
                        extractedAt = System.currentTimeMillis(),
                        desktop = detectedDesktop.id
                    )
                )
                atomicSwapRootfs(rootfsStaging, targetDir)
                if (rootfsStaging != stagingDir && stagingDir.exists()) {
                    deleteRecursive(stagingDir)
                }
                onProgress(TransferProgress("容器创建完成", 100))
                return detectedDesktop
            } catch (t: Throwable) {
                deleteRecursive(stagingDir)
                throw t
            }
        } finally {
            partFile.delete()
            stagedArchive.delete()
        }
    }

    fun cloneRootfs(
        sourceRootfsDir: File,
        targetRootfsDir: File,
        isCancelled: () -> Boolean = { false },
        onProgress: (TransferProgress) -> Unit
    ) {
        if (!sourceRootfsDir.exists() || !sourceRootfsDir.isDirectory) {
            throw IllegalArgumentException("源容器文件系统不存在: ${sourceRootfsDir.absolutePath}")
        }
        val parent = targetRootfsDir.parentFile ?: context.filesDir
        parent.mkdirs()
        val stagingDir = File(parent, "${targetRootfsDir.name}.tmp")
        if (stagingDir.exists()) deleteRecursive(stagingDir)
        stagingDir.mkdirs()

        val srcRootPath = sourceRootfsDir.canonicalPath.trimEnd(File.separatorChar)
        var copiedFiles = 0L
        var lastReportMs = 0L

        fun shouldSkipRel(rel: String): Boolean {
            if (rel == "tmp/wayland-0" || rel.startsWith("tmp/wayland-")) return true
            if (rel.startsWith("tmp/.pocketlx_")) return true
            if (rel.startsWith("tmp/.X11-unix/")) return true
            if (rel.startsWith("tmp/.X") && rel.endsWith("-lock")) return true
            return false
        }

        fun copyTree(src: File, dst: File) {
            if (isCancelled()) throw InterruptedIOException("已取消克隆")
            val srcCanonical = src.absolutePath
            val rel = if (srcCanonical.length > srcRootPath.length) {
                srcCanonical.substring(srcRootPath.length).trimStart(File.separatorChar).replace('\\', '/')
            } else ""
            if (rel.isNotEmpty() && shouldSkipRel(rel)) return

            val srcPath = src.toPath()
            if (Files.isSymbolicLink(srcPath)) {
                val linkTarget = Files.readSymbolicLink(srcPath).toString()
                dst.parentFile?.mkdirs()
                tryDelete(dst)
                runCatching { Os.symlink(linkTarget, dst.path) }
                return
            }
            if (Files.isDirectory(srcPath, LinkOption.NOFOLLOW_LINKS)) {
                dst.mkdirs()
                val children = src.listFiles() ?: emptyArray()
                for (child in children) {
                    copyTree(child, File(dst, child.name))
                }
                runCatching {
                    val mode = Os.lstat(src.path).st_mode and 0x1FF
                    Os.chmod(dst.path, mode or 0x1C0)
                }
            } else if (Files.isRegularFile(srcPath, LinkOption.NOFOLLOW_LINKS)) {
                dst.parentFile?.mkdirs()
                Files.copy(srcPath, dst.toPath(), StandardCopyOption.REPLACE_EXISTING)
                runCatching {
                    val mode = Os.lstat(src.path).st_mode and 0x1FF
                    Os.chmod(dst.path, mode or 0x180)
                }
                copiedFiles++
                val now = System.currentTimeMillis()
                if (now - lastReportMs >= 200L) {
                    lastReportMs = now
                    val pct = (10 + (copiedFiles / 250L).coerceAtMost(84L)).toInt()
                    onProgress(
                        TransferProgress(
                            stage = "正在完整克隆系统文件（已复制 $copiedFiles 项）...",
                            percent = pct
                        )
                    )
                }
            }
        }

        try {
            onProgress(TransferProgress("正在克隆独立容器文件系统...", 5))
            copyTree(sourceRootfsDir, stagingDir)
            // Regenerate machine-id so cloned container stays completely independent
            val machineIdFile = File(stagingDir, "etc/machine-id")
            if (machineIdFile.parentFile?.exists() == true) {
                writeTextReplacingSymlink(
                    machineIdFile,
                    UUID.randomUUID().toString().replace("-", "") + "\n"
                )
            }
            atomicSwapRootfs(stagingDir, targetRootfsDir)
            onProgress(TransferProgress("克隆完成", 100))
        } catch (t: Throwable) {
            deleteRecursive(stagingDir)
            throw t
        }
    }

    private fun hasAnyDynamicLinker(dir: File): Boolean {
        val candidates = listOf(
            "lib/ld-linux-aarch64.so.1",
            "usr/lib/ld-linux-aarch64.so.1",
            "lib/ld-musl-aarch64.so.1",
            "lib64/ld-linux-x86-64.so.2",
            "lib/x86_64-linux-gnu/ld-linux-x86-64.so.2",
            "usr/lib/ld-linux-x86-64.so.2",
            "lib/ld-musl-x86_64.so.1"
        )
        return candidates.any { File(dir, it).exists() }
    }

    fun hasSvgPixbufLoader(targetDir: File = ubuntuRootfsDir): Boolean {
        val candidates = listOf(
            "usr/lib/aarch64-linux-gnu/gdk-pixbuf-2.0/2.10.0/loaders/libpixbufloader-svg.so",
            "usr/lib/x86_64-linux-gnu/gdk-pixbuf-2.0/2.10.0/loaders/libpixbufloader-svg.so",
            "usr/lib/gdk-pixbuf-2.0/2.10.0/loaders/libpixbufloader-svg.so"
        )
        return candidates.any { File(targetDir, it).exists() }
    }

    fun ensureContainerConfig(
        targetDir: File,
        distro: ContainerDistro,
        aptMirror: AptMirrorPreset = MirrorConfig.DEFAULT_APT_MIRROR,
        uiScale: Float = 1.0f,
        xftDpi: Int = 96,
        hostname: String = LinuxContainer.DEFAULT_HOSTNAME,
        resolvConfContent: String? = null
    ) {
        if (!targetDir.exists()) return
        ensureUbuntuConfigInternal(
            targetDir = targetDir,
            aptMirror = aptMirror,
            uiScale = uiScale,
            xftDpi = xftDpi,
            distro = distro,
            hostname = hostname,
            resolvConfContent = resolvConfContent
        )
    }

    fun ensureUbuntuConfig(
        aptMirror: AptMirrorPreset = MirrorConfig.DEFAULT_APT_MIRROR,
        uiScale: Float = 1.0f,
        xftDpi: Int = 96
    ) {
        if (!ubuntuRootfsDir.exists()) return
        ensureUbuntuConfigInternal(ubuntuRootfsDir, aptMirror, uiScale, xftDpi, distro = ContainerDistro.UBUNTU)
    }

    private fun ensureUbuntuConfigInternal(
        targetDir: File,
        aptMirror: AptMirrorPreset,
        uiScale: Float = 1.0f,
        xftDpi: Int = 96,
        distro: ContainerDistro = ContainerDistro.UBUNTU,
        hostname: String = LinuxContainer.DEFAULT_HOSTNAME,
        resolvConfContent: String? = null
    ) {
        val dirs = listOf(
            "tmp",
            "root",
            "dev",
            "dev/shm",
            "proc",
            "sys",
            "etc",
            "var/tmp",
            "run",
            "run/user/0",
            "mnt",
            "mnt/sdcard"
        )
        for (d in dirs) {
            val f = File(targetDir, d)
            ensureDirReplacingDanglingSymlink(f, forceReplaceSymlink = (d == "dev/shm"))
        }
        tryChmod(File(targetDir, "tmp").path, 0b111_111_111)
        tryChmod(File(targetDir, "dev/shm").path, 0b111_111_111)
        tryChmod(File(targetDir, "var/tmp").path, 0b111_111_111)
        tryChmod(File(targetDir, "run/user/0").path, 0b111_000_000)

        val pulseCookie = File(targetDir, "tmp/.pocketlx_pulse_cookie")
        if (!pulseCookie.exists()) {
            runCatching {
                pulseCookie.writeBytes(ByteArray(256))
                tryChmod(pulseCookie.path, 0b110_110_110)
            }
        }
        val androidLink = File(targetDir, "root/Android")
        if (!androidLink.exists()) {
            runCatching { Os.symlink("/mnt/sdcard", androidLink.path) }
        }
        val alsaPulseCandidates = listOf(
            "usr/lib/aarch64-linux-gnu/alsa-lib/libasound_module_pcm_pulse.so",
            "usr/lib/x86_64-linux-gnu/alsa-lib/libasound_module_pcm_pulse.so",
            "usr/lib/alsa-lib/libasound_module_pcm_pulse.so"
        )
        if (alsaPulseCandidates.any { File(targetDir, it).exists() }) {
            val asoundConf = File(targetDir, "etc/asound.conf")
            if (!asoundConf.exists() || Files.isSymbolicLink(asoundConf.toPath())) {
                runCatching {
                    writeTextReplacingSymlink(
                        asoundConf,
                        "pcm.!default {\n    type pulse\n}\nctl.!default {\n    type pulse\n}\n"
                    )
                }
            }
        }

        writeTextReplacingSymlink(
            File(targetDir, "etc/resolv.conf"),
            resolvConfContent ?: "nameserver 223.5.5.5\nnameserver 8.8.8.8\nnameserver 1.1.1.1\n"
        )
        val cleanHost = LinuxContainer.sanitizeHostname(hostname)
        writeTextReplacingSymlink(File(targetDir, "etc/hostname"), "$cleanHost\n")
        val hostsFile = File(targetDir, "etc/hosts")
        val existingHosts = runCatching {
            if (hostsFile.exists() && !Files.isSymbolicLink(hostsFile.toPath())) {
                hostsFile.readText(Charsets.UTF_8)
            } else {
                null
            }
        }.getOrNull()
        writeTextReplacingSymlink(
            hostsFile,
            ContainerNetworkConfigHelper.buildHostsContent(existingHosts, cleanHost)
        )
        val machineIdFile = File(targetDir, "etc/machine-id")
        if (Files.isSymbolicLink(machineIdFile.toPath()) ||
            !machineIdFile.exists() ||
            machineIdFile.readText(Charsets.UTF_8).trim().isEmpty()
        ) {
            val id = UUID.randomUUID().toString().replace("-", "")
            writeTextReplacingSymlink(machineIdFile, "$id\n")
        }

        when (distro) {
            ContainerDistro.UBUNTU ->
                RootfsManifest.configureUbuntuAptMirror(targetDir, aptMirror, GuestArch.host())
            ContainerDistro.DEBIAN ->
                RootfsManifest.configureDebianAptMirror(targetDir, aptMirror)
            ContainerDistro.DEEPIN ->
                RootfsManifest.configureDeepinAptSource(targetDir, aptMirror)
            ContainerDistro.ARCH -> {
                RootfsManifest.configureArchPacman(targetDir, aptMirror, GuestArch.host())
                installArchHelperScripts(targetDir)
            }
            else -> Unit
        }
        val desktop = detectDesktopInDir(targetDir, DesktopEnvironment.NONE)
        if (desktop == DesktopEnvironment.KDE) {
            applyKdeDisplaySettings(targetDir, uiScale.coerceIn(1.0f, 3.0f), xftDpi.coerceIn(96, 240))
            applyBrowserConfig(targetDir, uiScale.coerceIn(1.0f, 3.0f))
            applyGtk3CsdFix(targetDir)
            syncPocketLxWallpaper(targetDir)
            syncGuestVulkanIcd(targetDir, distro)
            syncGuestImeBridge(targetDir, distro)
            ensureFallbackSessionStartScript(targetDir)
            patchSessionStartGpuMode(targetDir)
            patchInstalledDesktopApps(targetDir)
        } else if (desktop == DesktopEnvironment.XFCE) {
            applyXfceDisplaySettings(targetDir, uiScale.coerceIn(1.0f, 3.0f), xftDpi.coerceIn(96, 240))
            applyBrowserConfig(targetDir, uiScale.coerceIn(1.0f, 3.0f))
            applyGtk3CsdFix(targetDir)
            syncPocketLxWallpaper(targetDir)
            syncGuestVulkanIcd(targetDir, distro)
            syncGuestImeBridge(targetDir, distro)
            ensureFallbackSessionStartScript(targetDir)
            patchSessionStartGpuMode(targetDir)
            patchInstalledDesktopApps(targetDir)
        } else if (desktop == DesktopEnvironment.DDE) {
            applyBrowserConfig(targetDir, uiScale.coerceIn(1.0f, 3.0f))
            applyGtk3CsdFix(targetDir)
            syncPocketLxWallpaper(targetDir)
            syncGuestVulkanIcd(targetDir, distro)
            syncGuestImeBridge(targetDir, distro)
            ensureFallbackSessionStartScript(targetDir)
            patchSessionStartGpuMode(targetDir)
            patchInstalledDesktopApps(targetDir)
        }
    }

    private fun installArchHelperScripts(targetDir: File) {
        val localBin = File(targetDir, "usr/local/bin").apply { mkdirs() }
        val initScript = File(localBin, "pocketlx-arch-init")
        val initContent = """
            #!/bin/sh
            set -e
            MARKER="/etc/pacman.d/gnupg/.pocketlx_initialized"
            if [ -f "${'$'}MARKER" ]; then
                exit 0
            fi
            ARCH="${'$'}(uname -m)"
            KEYRING="archlinux"
            if [ "${'$'}ARCH" = "aarch64" ] || [ "${'$'}ARCH" = "arm64" ]; then
                KEYRING="archlinuxarm"
            fi
            echo "[PocketLX] Initializing pacman keyring (${'$'}KEYRING)..."
            pacman-key --init
            pacman-key --populate "${'$'}KEYRING"
            mkdir -p /etc/pacman.d/gnupg
            touch "${'$'}MARKER"
            echo "[PocketLX] Keyring ready. You can now run: pacman -Syu"
        """.trimIndent() + "\n"
        if (Files.isSymbolicLink(initScript.toPath()) ||
            !initScript.exists() ||
            runCatching { initScript.readText(Charsets.UTF_8) }.getOrNull() != initContent
        ) {
            runCatching {
                writeTextReplacingSymlink(initScript, initContent)
                tryChmod(initScript.path, 0b111_101_101)
            }
        }

        val profileDir = File(targetDir, "etc/profile.d").apply { mkdirs() }
        val profileScript = File(profileDir, "pocketlx-arch.sh")
        val profileContent = """
            if [ -t 1 ] && [ ! -f /etc/pacman.d/gnupg/.pocketlx_initialized ]; then
                echo "[PocketLX] First-time Arch setup: run 'pocketlx-arch-init && pacman -Syu' to initialize keys & rolling updates."
            fi
        """.trimIndent() + "\n"
        if (Files.isSymbolicLink(profileScript.toPath()) ||
            !profileScript.exists() ||
            runCatching { profileScript.readText(Charsets.UTF_8) }.getOrNull() != profileContent
        ) {
            runCatching {
                writeTextReplacingSymlink(profileScript, profileContent)
                tryChmod(profileScript.path, 0b110_100_100)
            }
        }
    }

    private fun ensureFallbackSessionStartScript(targetDir: File) {
        val scriptFile = File(targetDir, "usr/local/bin/pocketlx-session-start")
        if (scriptFile.exists() && scriptFile.isFile) return
        try {
            scriptFile.parentFile?.mkdirs()
            val script = """
                #!/bin/bash
                set -u
                export HOME="/root"
                export USER="root"
                export XDG_RUNTIME_DIR="${'$'}{XDG_RUNTIME_DIR:-/tmp/runtime-root}"
                mkdir -p "${'$'}XDG_RUNTIME_DIR" /tmp/.X11-unix
                chmod 700 "${'$'}XDG_RUNTIME_DIR" 2>/dev/null || true
                export DISPLAY="${'$'}{DISPLAY:-:0}"
                export WAYLAND_DISPLAY="${'$'}{WAYLAND_DISPLAY:-wayland-0}"
                export POCKETLX_GPU_MODE="${'$'}{POCKETLX_GPU_MODE:-zink}"
                export GDK_BACKEND="x11"
                export QT_QPA_PLATFORM="xcb"
                export XDG_SESSION_TYPE="x11"
                export LANG="${'$'}{LANG:-zh_CN.UTF-8}"
                export LC_ALL="${'$'}{LC_ALL:-zh_CN.UTF-8}"

                if command -v Xwayland >/dev/null 2>&1; then
                    Xwayland "${'$'}DISPLAY" -retro -nolisten tcp -noreset >/tmp/pocketlx_session.log 2>&1 &
                    for i in ${'$'}(seq 1 50); do
                        [ -S "/tmp/.X11-unix/X0" ] && break
                        sleep 0.1
                    done
                    echo "Xwayland ready"
                fi

                if [ "${'$'}{POCKETLX_DESKTOP:-xfce}" = "kde" ] && command -v startplasma-x11 >/dev/null 2>&1; then
                    echo "Launching startplasma-x11"
                    if command -v dbus-run-session >/dev/null 2>&1; then
                        exec dbus-run-session startplasma-x11 >>/tmp/pocketlx_session.log 2>&1
                    else
                        exec startplasma-x11 >>/tmp/pocketlx_session.log 2>&1
                    fi
                elif command -v startxfce4 >/dev/null 2>&1; then
                    echo "Launching startxfce4"
                    if command -v dbus-run-session >/dev/null 2>&1; then
                        exec dbus-run-session startxfce4 >>/tmp/pocketlx_session.log 2>&1
                    else
                        exec startxfce4 >>/tmp/pocketlx_session.log 2>&1
                    fi
                fi
                exec /bin/sh -l
            """.trimIndent() + "\n"
            scriptFile.writeText(script, Charsets.UTF_8)
            tryChmod(scriptFile.path, 0b111_101_101)
            Log.i(TAG, "Generated fallback pocketlx-session-start in ${targetDir.absolutePath}")
        } catch (t: Throwable) {
            Log.w(TAG, "ensureFallbackSessionStartScript failed: ${t.message}")
        }
    }

    private fun patchSessionStartGpuMode(targetDir: File) {
        val scriptFile = File(targetDir, "usr/local/bin/pocketlx-session-start")
        if (!scriptFile.exists() || !scriptFile.isFile) return
        try {
            val content = scriptFile.readText(Charsets.UTF_8)
            val updated = patchSessionStartScriptContent(content)
            if (updated != content) {
                scriptFile.writeText(updated, Charsets.UTF_8)
                tryChmod(scriptFile.path, 0b111_101_101)
                Log.i(TAG, "Patched pocketlx-session-start for POCKETLX_GPU_MODE and QT_XCB_GL_INTEGRATION")
            }
        } catch (t: Throwable) {
            Log.w(TAG, "patchSessionStartGpuMode failed: ${t.message}")
        }
    }

    private fun syncGuestVulkanIcd(targetDir: File, distro: ContainerDistro = ContainerDistro.UBUNTU) {
        val arch = GuestArch.host()
        val isArch = distro == ContainerDistro.ARCH || File(targetDir, "etc/arch-release").exists()
        val (assetPath, relDest) = when (arch) {
            GuestArch.ARM64 -> "guest-icd/aarch64/libvulkan_pocketlx.so" to
                if (isArch) "usr/lib/libvulkan_pocketlx.so" else "usr/lib/aarch64-linux-gnu/libvulkan_pocketlx.so"
            GuestArch.AMD64 -> "guest-icd/x86_64/libvulkan_pocketlx.so" to
                if (isArch) "usr/lib/libvulkan_pocketlx.so" else "usr/lib/x86_64-linux-gnu/libvulkan_pocketlx.so"
        }
        val assetBytes = runCatching {
            context.assets.open(assetPath).use { it.readBytes() }
        }.getOrNull() ?: return

        val dest = File(targetDir, relDest)
        val parent = dest.parentFile ?: return
        if (!parent.exists()) parent.mkdirs()

        val upToDate = runCatching {
            dest.exists() && dest.length() == assetBytes.size.toLong() && Arrays.equals(dest.readBytes(), assetBytes)
        }.getOrDefault(false)
        if (!upToDate) {
            val tmp = File(parent, "${dest.name}.tmp")
            try {
                tmp.writeBytes(assetBytes)
                tryChmod(tmp.path, 0b111_101_101)
                try {
                    Files.move(
                        tmp.toPath(),
                        dest.toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE
                    )
                } catch (_: Throwable) {
                    Files.move(
                        tmp.toPath(),
                        dest.toPath(),
                        StandardCopyOption.REPLACE_EXISTING
                    )
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Failed to sync guest Vulkan ICD to ${dest.path}: ${t.message}")
                runCatching { tmp.delete() }
            }
        }

        if (isArch) {
            val icdDir = File(targetDir, "usr/share/vulkan/icd.d").apply { mkdirs() }
            val icdFile = File(icdDir, arch.vkIcdFilename)
            val icdJson = """
                {
                    "file_format_version": "1.0.0",
                    "ICD": {
                        "library_path": "/usr/lib/libvulkan_pocketlx.so",
                        "api_version": "1.1.0"
                    }
                }
            """.trimIndent() + "\n"
            if (!icdFile.exists() || runCatching { icdFile.readText(Charsets.UTF_8) }.getOrNull() != icdJson) {
                runCatching { icdFile.writeText(icdJson, Charsets.UTF_8) }
            }
        }
    }

    private fun syncGuestImeBridge(targetDir: File, distro: ContainerDistro = ContainerDistro.UBUNTU) {
        if (distro == ContainerDistro.ALPINE || File(targetDir, "etc/alpine-release").exists()) {
            return
        }
        syncGuestBridgeBinary(targetDir, "pocketlx-ime-bridge")
        syncGuestBridgeBinary(targetDir, "pocketlx-xcomp")
    }

    private fun syncGuestBridgeBinary(targetDir: File, binaryName: String) {
        val assetPath = when (GuestArch.host()) {
            GuestArch.ARM64 -> "guest-bridges/aarch64/$binaryName"
            GuestArch.AMD64 -> "guest-bridges/x86_64/$binaryName"
        }
        val assetBytes = runCatching {
            context.assets.open(assetPath).use { it.readBytes() }
        }.getOrNull() ?: return

        val dest = File(targetDir, "usr/local/bin/$binaryName")
        val parent = dest.parentFile ?: return
        if (!parent.exists()) parent.mkdirs()

        val upToDate = runCatching {
            dest.exists() && dest.length() == assetBytes.size.toLong() && Arrays.equals(dest.readBytes(), assetBytes)
        }.getOrDefault(false)
        if (!upToDate) {
            val tmp = File(parent, "${dest.name}.tmp")
            try {
                tmp.writeBytes(assetBytes)
                tryChmod(tmp.path, 0b111_101_101)
                try {
                    Files.move(
                        tmp.toPath(),
                        dest.toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE
                    )
                } catch (_: Throwable) {
                    Files.move(
                        tmp.toPath(),
                        dest.toPath(),
                        StandardCopyOption.REPLACE_EXISTING
                    )
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Failed to sync guest bridge $binaryName to ${dest.path}: ${t.message}")
                runCatching { tmp.delete() }
            }
        }
    }

    fun readUserCursorTheme(targetDir: File, desktop: DesktopEnvironment): String? {
        return when (desktop) {
            DesktopEnvironment.KDE -> {
                val kcminput = File(targetDir, "root/.config/kcminputrc")
                if (!kcminput.exists() || !kcminput.isFile) return null
                runCatching {
                    readIniKey(kcminput.readText(Charsets.UTF_8), "Mouse", "cursorTheme")
                }.getOrNull()
            }
            DesktopEnvironment.XFCE -> {
                val xsettings = File(
                    targetDir,
                    "root/.config/xfce4/xfconf/xfce-perchannel-xml/xsettings.xml"
                )
                if (!xsettings.exists() || !xsettings.isFile) return null
                runCatching {
                    val xml = xsettings.readText(Charsets.UTF_8)
                    val match = Regex(
                        """<property\s+name="CursorThemeName"\s+type="string"\s+value="([^"]+)"/>"""
                    ).find(xml)
                    match?.groupValues?.getOrNull(1)?.trim()?.ifEmpty { null }
                }.getOrNull()
            }
            DesktopEnvironment.DDE -> null
            DesktopEnvironment.NONE -> null
        }
    }

    private fun applyGtk3CsdFix(targetDir: File) {
        val userGtk3Dir = File(targetDir, "root/.config/gtk-3.0")
        if (!userGtk3Dir.exists()) userGtk3Dir.mkdirs()
        val gtkCssFile = File(userGtk3Dir, "gtk.css")
        if (gtkCssFile.exists()) return
        // Remove invisible GTK3 CSD shadow margins so maximized windows never overflow screen edges or taskbar.
        val gtk3Css = """
            decoration,
            window.csd decoration,
            window.csd > decoration {
                box-shadow: none;
                margin: 0;
            }
        """.trimIndent() + "\n"
        gtkCssFile.writeText(gtk3Css, Charsets.UTF_8)
    }

    private fun cleanDanglingSymlinks(dir: File, maxDepth: Int = 3) {
        if (!dir.exists()) return
        dir.listFiles()?.forEach { entry ->
            try {
                val path = entry.toPath()
                val isSymLink = Files.isSymbolicLink(path)
                val pointsToDeletedTmp = if (isSymLink) {
                    runCatching { Files.readSymbolicLink(path).toString().contains("(deleted)") }
                        .getOrDefault(false)
                } else {
                    false
                }
                val isDanglingLink = isSymLink && (!Files.exists(path) || pointsToDeletedTmp)
                val isStaleTmp = entry.name.startsWith("#") && entry.name.endsWith("(deleted)")
                if (isDanglingLink || isStaleTmp) {
                    Files.deleteIfExists(path)
                } else if (!isSymLink && entry.isDirectory && maxDepth > 0) {
                    cleanDanglingSymlinks(entry, maxDepth - 1)
                }
            } catch (_: Throwable) {
            }
        }
    }

    private fun applyKdeDisplaySettings(targetDir: File, uiScale: Float, xftDpi: Int) {
        val configDir = File(targetDir, "root/.config")
        if (!configDir.exists()) configDir.mkdirs()

        // Self-heal dangling symlinks previously left by QSaveFile O_TMPFILE + linkat fallback.
        cleanDanglingSymlinks(configDir)
        cleanDanglingSymlinks(File(targetDir, "root/.cache"))

        val scaleStr = io.github.wkbin.pocketlx.display.DesktopResolutionScaler.formatUiScale(uiScale)
        val cursorSize = when {
            uiScale >= 1.95f -> 48
            uiScale >= 1.35f -> 36
            else -> 24
        }
        val wmFontPt = when {
            uiScale >= 1.95f -> 16
            uiScale >= 1.35f -> 13
            else -> 10
        }
        val breezeButtonSize = when {
            uiScale >= 1.95f -> "ButtonVeryLarge"
            uiScale >= 1.35f -> "ButtonLarge"
            else -> "ButtonDefault"
        }

        val startkderc = File(configDir, "startkderc")
        if (!startkderc.exists()) {
            startkderc.writeText("[General]\nsystemdBoot=false\n", Charsets.UTF_8)
        } else {
            val cur = runCatching { startkderc.readText(Charsets.UTF_8) }.getOrNull().orEmpty()
            val updated = upsertIniKey(cur, "General", "systemdBoot", "false")
            if (updated != cur) startkderc.writeText(updated, Charsets.UTF_8)
        }

        val kwinrc = File(configDir, "kwinrc")
        if (!kwinrc.exists()) {
            kwinrc.writeText(
                "[Compositing]\nEnabled=false\nOpenGLIsUnsafe=true\n\n[Windows]\nPlacement=Centered\n",
                Charsets.UTF_8
            )
        } else {
            val cur = runCatching { kwinrc.readText(Charsets.UTF_8) }.getOrNull().orEmpty()
            var updated = upsertIniKey(cur, "Compositing", "Enabled", "false")
            updated = upsertIniKey(updated, "Compositing", "OpenGLIsUnsafe", "true")
            if (updated != cur) kwinrc.writeText(updated, Charsets.UTF_8)
        }

        val kwinrulesrc = File(configDir, "kwinrulesrc")
        if (!kwinrulesrc.exists()) {
            kwinrulesrc.writeText(
                """
                [General]
                count=1
                rules=pocketlx-centered-workarea

                [pocketlx-centered-workarea]
                Description=PocketLX Center Windows In Work Area
                ignoregeometry=true
                ignoregeometryrule=3
                placement=5
                placementrule=2
                types=1
                wmclassmatch=0
                """.trimIndent() + "\n",
                Charsets.UTF_8
            )
        }

        val breezerc = File(configDir, "breezerc")
        if (!breezerc.exists()) {
            breezerc.writeText(
                "[Common]\nOutlineCloseButton=true\n\n[Windeco]\nButtonSize=$breezeButtonSize\n",
                Charsets.UTF_8
            )
        }

        val kcminputrc = File(configDir, "kcminputrc")
        if (!kcminputrc.exists()) {
            kcminputrc.writeText(
                "[Mouse]\ncursorSize=$cursorSize\ncursorTheme=breeze_cursors\n",
                Charsets.UTF_8
            )
        }

        val dpi = if (uiScale > 1.05f) 96 else xftDpi
        val kcmfonts = File(configDir, "kcmfonts")
        if (!kcmfonts.exists()) {
            kcmfonts.writeText(
                "[General]\nforceFontDPI=$dpi\n",
                Charsets.UTF_8
            )
        }

        val plasmarc = File(configDir, "plasmarc")
        if (!plasmarc.exists()) {
            plasmarc.writeText(
                "[Theme]\nname=breeze-dark\n",
                Charsets.UTF_8
            )
        }

        val kscreenlockerrc = File(configDir, "kscreenlockerrc")
        if (!kscreenlockerrc.exists()) {
            kscreenlockerrc.writeText(
                "[Daemon]\nAutolock=false\nLockOnResume=false\n",
                Charsets.UTF_8
            )
        }

        val kdeglobals = File(configDir, "kdeglobals")
        if (!kdeglobals.exists()) {
            kdeglobals.writeText(
                """
                [General]
                ColorScheme=BreezeDark
                font=Noto Sans CJK SC,10,-1,5,50,0,0,0,0,0
                fixed=Noto Sans Mono CJK SC,10,-1,5,50,0,0,0,0,0
                menuFont=Noto Sans CJK SC,10,-1,5,50,0,0,0,0,0
                smallestReadableFont=Noto Sans CJK SC,9,-1,5,50,0,0,0,0,0
                toolBarFont=Noto Sans CJK SC,10,-1,5,50,0,0,0,0,0
                BrowserApplication=firefox.desktop

                [Icons]
                Theme=breeze-dark

                [KDE]
                SingleClick=false
                widgetStyle=Breeze

                [KScreen]
                ScaleFactor=$scaleStr

                [WM]
                activeFont=Noto Sans CJK SC,$wmFontPt,-1,5,50,0,0,0,0,0
                """.trimIndent() + "\n",
                Charsets.UTF_8
            )
        } else {
            val cur = runCatching { kdeglobals.readText(Charsets.UTF_8) }.getOrNull().orEmpty()
            val updated = upsertIniKey(cur, "KScreen", "ScaleFactor", scaleStr)
            if (updated != cur) kdeglobals.writeText(updated, Charsets.UTF_8)
        }

        val rootDir = File(targetDir, "root")
        if (!rootDir.exists()) rootDir.mkdirs()
        val xresources = File(rootDir, ".Xresources")
        if (!xresources.exists()) {
            xresources.writeText(
                "Xcursor.theme: breeze_cursors\nXcursor.size: $cursorSize\n",
                Charsets.UTF_8
            )
        }

        patchKdeWallpaperHiDpi(targetDir, configDir)
    }

    private fun syncPocketLxWallpaper(targetDir: File) {
        val assetBytes = runCatching {
            context.assets.open("wallpapers/pocketlx_wallpaper.jpg").use { it.readBytes() }
        }.getOrNull() ?: return

        val kdeImg = File(targetDir, "usr/share/wallpapers/PocketLX/contents/images/2688x1512.jpg")
        val kdeDir = kdeImg.parentFile
        if (kdeDir != null && !kdeDir.exists()) kdeDir.mkdirs()
        if (!kdeImg.exists() || kdeImg.length() != assetBytes.size.toLong()) {
            runCatching { kdeImg.writeBytes(assetBytes) }
                .onFailure { Log.w(TAG, "Failed to write KDE wallpaper: ${it.message}") }
        }
        val metaFile = File(targetDir, "usr/share/wallpapers/PocketLX/metadata.json")
        if (!metaFile.exists()) {
            runCatching {
                metaFile.writeText(
                    """
                    {
                        "KPlugin": {
                            "Id": "PocketLX",
                            "Name": "PocketLX"
                        }
                    }
                    """.trimIndent() + "\n",
                    Charsets.UTF_8
                )
            }
        }

        val xfceImg = File(targetDir, "usr/share/backgrounds/pocketlx_wallpaper.jpg")
        val xfceDir = xfceImg.parentFile
        if (xfceDir != null && !xfceDir.exists()) xfceDir.mkdirs()
        if (!xfceImg.exists() || xfceImg.length() != assetBytes.size.toLong()) {
            runCatching { xfceImg.writeBytes(assetBytes) }
                .onFailure { Log.w(TAG, "Failed to write XFCE wallpaper: ${it.message}") }
        }
    }

    private fun patchKdeWallpaperHiDpi(targetDir: File, configDir: File) {
        val staticImageQml = File(
            targetDir,
            "usr/share/plasma/wallpapers/org.kde.image/contents/ui/mediacomponent/StaticImageComponent.qml"
        )
        if (staticImageQml.exists() && staticImageQml.isFile) {
            runCatching {
                var content = staticImageQml.readText(Charsets.UTF_8)
                var changed = false
                if (!content.contains("PocketLX HiDPI crop fix") &&
                    content.contains("sourceSize: staticImageComponent.sourceSize")
                ) {
                    val replacement = """
        smooth: true
        mipmap: true
        source: String(staticImageComponent.source).replace(/\/(440x247|360x720|720x1440)\.png$/, "/3840x2160.png")
        // PocketLX HiDPI crop fix: Qt5 sourceSize fits inside (KeepAspectRatio),
        // which downscales 16:9 wallpapers on 20:9 portrait/landscape screens before cropping.
        sourceSize: staticImageComponent.fillMode === Image.PreserveAspectCrop
            ? Qt.size(
                Math.min(3840, Math.round(Math.max(staticImageComponent.sourceSize.width, staticImageComponent.sourceSize.height) * 1.8)),
                Math.min(3840, Math.round(Math.max(staticImageComponent.sourceSize.width, staticImageComponent.sourceSize.height) * 1.8))
            )
            : staticImageComponent.sourceSize
                    """.trimEnd()
                    val patched = content.replaceFirst(
                        "        source: staticImageComponent.source\n        sourceSize: staticImageComponent.sourceSize",
                        replacement
                    )
                    if (patched != content) {
                        content = patched
                        changed = true
                    }
                }
                if (!content.contains("mipmap: true") && content.contains("fillMode: staticImageComponent.fillMode")) {
                    content = content.replaceFirst(
                        "fillMode: staticImageComponent.fillMode",
                        "fillMode: staticImageComponent.fillMode\n        smooth: true\n        mipmap: true"
                    )
                    changed = true
                }
                if (changed) {
                    staticImageQml.writeText(content, Charsets.UTF_8)
                    Log.i(TAG, "Patched StaticImageComponent.qml for HiDPI + mipmap wallpaper rendering")
                }
            }.onFailure {
                Log.w(TAG, "Failed to patch StaticImageComponent.qml: ${it.message}")
            }
        }

        val pocketLxWallpaper = File(targetDir, "usr/share/wallpapers/PocketLX/contents/images/2688x1512.jpg")
        val targetWallpaperUri = if (pocketLxWallpaper.exists()) {
            "file:///usr/share/wallpapers/PocketLX/contents/images/2688x1512.jpg"
        } else if (File(targetDir, "usr/share/wallpapers/Next/contents/images_dark/3840x2160.png").exists()) {
            "file:///usr/share/wallpapers/Next/contents/images_dark/3840x2160.png"
        } else {
            return
        }

        val appletsRc = File(configDir, "plasma-org.kde.plasma.desktop-appletsrc")
        val wallpaperSentinel = File(configDir, ".pocketlx_wallpaper_initialized")
        if (wallpaperSentinel.exists()) {
            if (repairMissingWallpaperPaths(targetDir, appletsRc, targetWallpaperUri)) {
                Log.i(TAG, "Repaired broken wallpaper URI in plasma-org.kde.plasma.desktop-appletsrc")
            }
            return
        }

        if (appletsRc.exists() && appletsRc.isFile) {
            runCatching {
                val rcText = appletsRc.readText(Charsets.UTF_8)
                val defaultNextRegex = Regex(
                    """(?m)^(Image=file:///usr/share/wallpapers/Next/\S+)\s*$"""
                )
                if (pocketLxWallpaper.exists() && defaultNextRegex.containsMatchIn(rcText)) {
                    val updated = defaultNextRegex.replace(rcText, "Image=$targetWallpaperUri")
                    if (updated != rcText) {
                        appletsRc.writeText(updated, Charsets.UTF_8)
                        Log.i(TAG, "Upgraded KDE default wallpaper from Next to PocketLX 2688x1512")
                    }
                    wallpaperSentinel.writeText("1\n", Charsets.UTF_8)
                    return@runCatching
                }
                val hasCustomWallpaper = Regex("""(?ms)\[Wallpaper\]\[org\.kde\.image\]\[General\].*?^Image=\S+""")
                    .containsMatchIn(rcText)
                val desktopContainmentMatch = Regex("""(?m)^\[Containments\]\[(\d+)\]\s*$""")
                    .findAll(rcText)
                    .firstOrNull { m ->
                        val start = m.range.last + 1
                        val nextHeader = rcText.indexOf("\n[", start).let { if (it < 0) rcText.length else it }
                        val section = rcText.substring(start, nextHeader)
                        section.contains("plugin=org.kde.plasma.folder") ||
                            section.contains("plugin=org.kde.desktopcontainment")
                    }
                if (!hasCustomWallpaper && desktopContainmentMatch != null) {
                    val cid = desktopContainmentMatch.groupValues[1]
                    val sep = if (rcText.endsWith("\n")) "\n" else "\n\n"
                    val addition = "${sep}[Containments][$cid][Wallpaper][org.kde.image][General]\n" +
                        "Image=$targetWallpaperUri\n"
                    appletsRc.writeText(rcText + addition, Charsets.UTF_8)
                    Log.i(TAG, "Pinned KDE default wallpaper containment [$cid] to $targetWallpaperUri")
                }
                wallpaperSentinel.writeText("1\n", Charsets.UTF_8)
            }.onFailure {
                Log.w(TAG, "Failed to pin wallpaper in plasma-org.kde.plasma.desktop-appletsrc: ${it.message}")
            }
        }
    }

    private fun applyBrowserConfig(targetDir: File, uiScale: Float) {
        val scaleStr = io.github.wkbin.pocketlx.display.DesktopResolutionScaler.formatUiScale(uiScale)
        val chromiumDir = File(targetDir, "etc/chromium.d")
        if (!chromiumDir.exists()) chromiumDir.mkdirs()
        val chromiumFlags = """
            # PocketLX rootless Android runtime flags for Chromium
            export CHROMIUM_FLAGS="${'$'}CHROMIUM_FLAGS --no-sandbox --no-zygote --disable-seccomp-filter-sandbox --disable-gpu-sandbox --disable-dev-shm-usage --no-first-run --test-type --force-device-scale-factor=$scaleStr"
        """.trimIndent() + "\n"
        writeTextReplacingSymlink(File(chromiumDir, "99-pocketlx"), chromiumFlags)

        val browserCmd = when {
            File(targetDir, "usr/bin/firefox").exists() ||
                File(targetDir, "usr/local/bin/firefox").exists() -> "firefox"
            File(targetDir, "usr/bin/firefox-esr").exists() -> "firefox-esr"
            else -> "firefox"
        }
        val terminalCmd = if (File(targetDir, "usr/bin/xfce4-terminal").exists()) {
            "xfce4-terminal"
        } else {
            "debian-x-terminal-emulator"
        }
        val helpersRc = """
            WebBrowser=$browserCmd
            TerminalEmulator=$terminalCmd
            FileManager=thunar
        """.trimIndent() + "\n"
        val userXfceDir = File(targetDir, "root/.config/xfce4")
        if (!userXfceDir.exists()) userXfceDir.mkdirs()
        val userHelpers = File(userXfceDir, "helpers.rc")
        if (!userHelpers.exists() || Files.isSymbolicLink(userHelpers.toPath())) {
            writeTextReplacingSymlink(userHelpers, helpersRc)
        }

        val etcXfceDir = File(targetDir, "etc/xdg/xfce4")
        if (etcXfceDir.exists()) {
            val etcHelpers = File(etcXfceDir, "helpers.rc")
            if (!etcHelpers.exists() || Files.isSymbolicLink(etcHelpers.toPath())) {
                writeTextReplacingSymlink(etcHelpers, helpersRc)
            }
        }
    }

    private fun applyXfceDisplaySettings(targetDir: File, uiScale: Float, xftDpi: Int) {
        val gdkIntScale = if (uiScale >= 1.95f) 2 else 1
        val cursorSize = when {
            uiScale >= 1.95f -> 48
            uiScale >= 1.35f -> 36
            else -> 24
        }
        val effectiveXftDpi = if (uiScale >= 1.95f) 96 else xftDpi
        val xsettingsXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <channel name="xsettings" version="1.0">
              <property name="Net" type="empty">
                <property name="ThemeName" type="string" value="Greybird-dark"/>
                <property name="IconThemeName" type="string" value="Papirus-Dark"/>
                <property name="DoubleClickTime" type="int" value="400"/>
                <property name="DoubleClickDistance" type="int" value="5"/>
                <property name="DndDragThreshold" type="int" value="8"/>
                <property name="CursorThemeName" type="string" value="Adwaita"/>
                <property name="CursorThemeSize" type="int" value="$cursorSize"/>
                <property name="EnableEventSounds" type="bool" value="false"/>
                <property name="EnableInputFeedbackSounds" type="bool" value="false"/>
              </property>
              <property name="Gdk" type="empty">
                <property name="WindowScalingFactor" type="int" value="$gdkIntScale"/>
              </property>
              <property name="Xft" type="empty">
                <property name="DPI" type="int" value="$effectiveXftDpi"/>
                <property name="Antialias" type="int" value="1"/>
                <property name="Hinting" type="int" value="1"/>
                <property name="HintStyle" type="string" value="hintslight"/>
                <property name="RGBA" type="string" value="rgb"/>
              </property>
              <property name="Gtk" type="empty">
                <property name="FontName" type="string" value="Noto Sans CJK SC 10"/>
                <property name="MonospaceFontName" type="string" value="Noto Sans Mono CJK SC 10"/>
                <property name="CursorThemeName" type="string" value="Adwaita"/>
                <property name="CursorThemeSize" type="int" value="$cursorSize"/>
                <property name="DecorationLayout" type="string" value="menu:minimize,maximize,close"/>
              </property>
            </channel>
        """.trimIndent() + "\n"
        val rootDir = File(targetDir, "root")
        if (!rootDir.exists()) rootDir.mkdirs()
        val xresources = File(rootDir, ".Xresources")
        if (!xresources.exists()) {
            xresources.writeText(
                "Xcursor.theme: Adwaita\nXcursor.size: $cursorSize\n",
                Charsets.UTF_8
            )
        }

        val hasPocketLxWp = File(targetDir, "usr/share/backgrounds/pocketlx_wallpaper.jpg").exists()
        val xfceImgStyle = if (hasPocketLxWp) 5 else 0
        val xfceLastImgProp = if (hasPocketLxWp) {
            "\n                      <property name=\"last-image\" type=\"string\" value=\"/usr/share/backgrounds/pocketlx_wallpaper.jpg\"/>"
        } else {
            ""
        }
        val desktopXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <channel name="xfce4-desktop" version="1.0">
              <property name="backdrop" type="empty">
                <property name="screen0" type="empty">
                  <property name="monitor0" type="empty">
                    <property name="workspace0" type="empty">
                      <property name="color-style" type="int" value="1"/>
                      <property name="image-style" type="int" value="$xfceImgStyle"/>$xfceLastImgProp
                      <property name="rgba1" type="array">
                        <value type="double" value="0.031373"/>
                        <value type="double" value="0.047059"/>
                        <value type="double" value="0.078431"/>
                        <value type="double" value="1.000000"/>
                      </property>
                      <property name="rgba2" type="array">
                        <value type="double" value="0.086275"/>
                        <value type="double" value="0.149020"/>
                        <value type="double" value="0.207843"/>
                        <value type="double" value="1.000000"/>
                      </property>
                    </property>
                  </property>
                  <property name="monitorXWAYLAND0" type="empty">
                    <property name="workspace0" type="empty">
                      <property name="color-style" type="int" value="1"/>
                      <property name="image-style" type="int" value="$xfceImgStyle"/>$xfceLastImgProp
                      <property name="rgba1" type="array">
                        <value type="double" value="0.031373"/>
                        <value type="double" value="0.047059"/>
                        <value type="double" value="0.078431"/>
                        <value type="double" value="1.000000"/>
                      </property>
                      <property name="rgba2" type="array">
                        <value type="double" value="0.086275"/>
                        <value type="double" value="0.149020"/>
                        <value type="double" value="0.207843"/>
                        <value type="double" value="1.000000"/>
                      </property>
                    </property>
                  </property>
                </property>
              </property>
              <property name="desktop-icons" type="empty">
                <property name="style" type="int" value="2"/>
                <property name="icon-size" type="uint" value="44"/>
              </property>
            </channel>
        """.trimIndent() + "\n"

        val panelXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <channel name="xfce4-panel" version="1.0">
              <property name="configver" type="int" value="2"/>
              <property name="panels" type="array">
                <value type="int" value="1"/>
                <property name="dark-mode" type="bool" value="true"/>
                <property name="panel-1" type="empty">
                  <property name="position" type="string" value="p=8;x=0;y=0"/>
                  <property name="length" type="uint" value="100"/>
                  <property name="position-locked" type="bool" value="true"/>
                  <property name="icon-size" type="uint" value="22"/>
                  <property name="size" type="uint" value="34"/>
                  <property name="background-style" type="uint" value="0"/>
                  <property name="plugin-ids" type="array">
                    <value type="int" value="1"/>
                    <value type="int" value="2"/>
                    <value type="int" value="3"/>
                    <value type="int" value="4"/>
                    <value type="int" value="5"/>
                    <value type="int" value="6"/>
                  </property>
                </property>
              </property>
              <property name="plugins" type="empty">
                <property name="plugin-1" type="string" value="whiskermenu"/>
                <property name="plugin-2" type="string" value="tasklist">
                  <property name="grouping" type="uint" value="1"/>
                  <property name="show-labels" type="bool" value="true"/>
                  <property name="flat-buttons" type="bool" value="true"/>
                </property>
                <property name="plugin-3" type="string" value="separator">
                  <property name="expand" type="bool" value="true"/>
                  <property name="style" type="uint" value="0"/>
                </property>
                <property name="plugin-4" type="string" value="systray">
                  <property name="square-icons" type="bool" value="true"/>
                </property>
                <property name="plugin-5" type="string" value="clock">
                  <property name="digital-layout" type="uint" value="3"/>
                  <property name="digital-time-format" type="string" value="%H:%M"/>
                </property>
                <property name="plugin-6" type="string" value="actions">
                  <property name="appearance" type="uint" value="0"/>
                </property>
              </property>
            </channel>
        """.trimIndent() + "\n"

        val xfwmTheme = if (uiScale >= 1.35f) {
            val themeName = io.github.wkbin.pocketlx.display.HiDpiXfwmThemeGenerator.THEME_NAME
            io.github.wkbin.pocketlx.display.HiDpiXfwmThemeGenerator.installTheme(
                File(targetDir, "root/.local/share/themes/$themeName/xfwm4")
            )
            val sysThemesDir = File(targetDir, "usr/share/themes")
            if (sysThemesDir.exists()) {
                io.github.wkbin.pocketlx.display.HiDpiXfwmThemeGenerator.installTheme(
                    File(sysThemesDir, "$themeName/xfwm4")
                )
            }
            themeName
        } else {
            "Greybird-dark"
        }
        val xfwmXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <channel name="xfwm4" version="1.0">
              <property name="general" type="empty">
                <property name="theme" type="string" value="$xfwmTheme"/>
                <property name="title_font" type="string" value="Noto Sans CJK SC Bold 10"/>
                <property name="button_layout" type="string" value="O|HMC"/>
                <property name="use_compositing" type="bool" value="true"/>
                <property name="vblank_mode" type="string" value="off"/>
                <property name="frame_opacity" type="int" value="100"/>
                <property name="inactive_opacity" type="int" value="100"/>
                <property name="show_frame_shadow" type="bool" value="true"/>
                <property name="show_popup_shadow" type="bool" value="false"/>
                <property name="workspace_count" type="int" value="2"/>
                <property name="snap_to_border" type="bool" value="true"/>
                <property name="snap_to_windows" type="bool" value="true"/>
                <property name="tile_on_move" type="bool" value="true"/>
                <property name="box_move" type="bool" value="false"/>
                <property name="box_resize" type="bool" value="false"/>
                <property name="titleless_maximize" type="bool" value="false"/>
                <property name="full_width_title" type="bool" value="true"/>
                <property name="placement_mode" type="string" value="center"/>
              </property>
            </channel>
        """.trimIndent() + "\n"

        val userXfconfDir = File(targetDir, "root/.config/xfce4/xfconf/xfce-perchannel-xml")
        if (!userXfconfDir.exists()) userXfconfDir.mkdirs()
        val userXsettings = File(userXfconfDir, "xsettings.xml")
        if (!userXsettings.exists()) {
            userXsettings.writeText(xsettingsXml, Charsets.UTF_8)
        } else {
            val cur = runCatching { userXsettings.readText(Charsets.UTF_8) }.getOrNull().orEmpty()
            var updated = updateXfconfProperty(cur, "WindowScalingFactor", "int", gdkIntScale.toString())
            updated = updateXfconfProperty(updated, "DPI", "int", effectiveXftDpi.toString())
            if (updated != cur) userXsettings.writeText(updated, Charsets.UTF_8)
        }
        val userDesktopXml = File(userXfconfDir, "xfce4-desktop.xml")
        if (!userDesktopXml.exists()) userDesktopXml.writeText(desktopXml, Charsets.UTF_8)
        val userPanelXml = File(userXfconfDir, "xfce4-panel.xml")
        if (!userPanelXml.exists()) userPanelXml.writeText(panelXml, Charsets.UTF_8)
        val userXfwmXml = File(userXfconfDir, "xfwm4.xml")
        if (!userXfwmXml.exists()) userXfwmXml.writeText(xfwmXml, Charsets.UTF_8)

        val etcXfconfDir = File(targetDir, "etc/xdg/xfce4/xfconf/xfce-perchannel-xml")
        if (etcXfconfDir.exists()) {
            val etcXsettings = File(etcXfconfDir, "xsettings.xml")
            if (!etcXsettings.exists()) etcXsettings.writeText(xsettingsXml, Charsets.UTF_8)
            val etcDesktopXml = File(etcXfconfDir, "xfce4-desktop.xml")
            if (!etcDesktopXml.exists()) etcDesktopXml.writeText(desktopXml, Charsets.UTF_8)
            val etcPanelXml = File(etcXfconfDir, "xfce4-panel.xml")
            if (!etcPanelXml.exists()) etcPanelXml.writeText(panelXml, Charsets.UTF_8)
            val etcXfwmXml = File(etcXfconfDir, "xfwm4.xml")
            if (!etcXfwmXml.exists()) etcXfwmXml.writeText(xfwmXml, Charsets.UTF_8)
        }
    }

    private fun atomicSwapRootfs(stagingDir: File, targetDir: File) {
        val parent = targetDir.parentFile ?: context.filesDir
        val backupDir = File(parent, "${targetDir.name}.old")
        if (backupDir.exists()) {
            deleteRecursive(backupDir)
        }
        if (targetDir.exists()) {
            if (!targetDir.renameTo(backupDir)) {
                throw IllegalStateException("Failed to move existing rootfs to backup: ${targetDir.absolutePath}")
            }
            if (!stagingDir.renameTo(targetDir)) {
                backupDir.renameTo(targetDir)
                throw IllegalStateException("Failed to rename staging dir to ${targetDir.absolutePath}")
            }
            deleteRecursive(backupDir)
        } else {
            if (!stagingDir.renameTo(targetDir)) {
                throw IllegalStateException("Failed to rename staging dir to ${targetDir.absolutePath}")
            }
        }
    }

    private fun downloadFileResumable(
        urlStr: String,
        dest: File,
        isCancelled: () -> Boolean,
        onBytes: (downloaded: Long, total: Long, bytesPerSecond: Long) -> Unit
    ) {
        val partFile = File(dest.parentFile, "${dest.name}.part")
        val metaFile = File(dest.parentFile, "${dest.name}.meta")
        var attempt = 0
        while (attempt < 2) {
            attempt++
            var existingLen = if (partFile.exists()) partFile.length() else 0L
            val savedMeta = readDownloadMeta(metaFile)

            var conn: HttpURLConnection? = null
            try {
                conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 20_000
                    readTimeout = 60_000
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", "PocketLX/0.2")
                    if (existingLen > 0L) {
                        setRequestProperty("Range", "bytes=$existingLen-")
                    }
                }
                val code = conn.responseCode
                val serverEtag = conn.getHeaderField("ETag")?.trim().orEmpty()
                val savedEtag = savedMeta["etag"].orEmpty()

                if (code == 416) {
                    val contentRange = conn.getHeaderField("Content-Range").orEmpty()
                    val totalFromRange = parseTotalFromContentRange(contentRange)
                    if (totalFromRange != null && existingLen == totalFromRange && existingLen > 0L) {
                        if (dest.exists()) dest.delete()
                        if (!partFile.renameTo(dest)) {
                            throw IllegalStateException("Failed to finalize ${dest.name}")
                        }
                        metaFile.delete()
                        return
                    }
                    // Stale/oversized .part: wipe and retry once from byte 0
                    partFile.delete()
                    metaFile.delete()
                    continue
                }

                if (code !in 200..299) {
                    throw IllegalStateException("HTTP $code downloading $urlStr")
                }

                val isPartial = (code == HttpURLConnection.HTTP_PARTIAL)
                val etagChanged = isPartial && savedEtag.isNotEmpty() && serverEtag.isNotEmpty() && savedEtag != serverEtag
                if (etagChanged) {
                    partFile.delete()
                    metaFile.delete()
                    continue
                }

                val appendMode = isPartial && existingLen > 0L
                if (!appendMode) {
                    existingLen = 0L
                }

                val totalBytes = if (isPartial) {
                    parseTotalFromContentRange(conn.getHeaderField("Content-Range").orEmpty())
                        ?: (existingLen + conn.contentLengthLong.coerceAtLeast(0L))
                } else {
                    conn.contentLengthLong.coerceAtLeast(0L)
                }

                writeDownloadMeta(metaFile, serverEtag, totalBytes)

                var downloaded = existingLen
                val t0 = System.nanoTime()
                var sessionBytes = 0L
                var lastReportNs = t0

                conn.inputStream.use { input ->
                    FileOutputStream(partFile, appendMode).use { output ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            if (isCancelled()) {
                                throw InterruptedIOException("Download paused/cancelled")
                            }
                            val n = input.read(buf)
                            if (n <= 0) break
                            output.write(buf, 0, n)
                            downloaded += n
                            sessionBytes += n

                            val now = System.nanoTime()
                            if (now - lastReportNs >= 150_000_000L || (totalBytes > 0L && downloaded >= totalBytes)) {
                                lastReportNs = now
                                val elapsedNs = (now - t0).coerceAtLeast(1L)
                                val bps = (sessionBytes * 1_000_000_000L) / elapsedNs
                                onBytes(downloaded, totalBytes, bps)
                            }
                        }
                    }
                }

                if (totalBytes > 0L && downloaded < totalBytes) {
                    throw IllegalStateException("Incomplete download: $downloaded / $totalBytes bytes")
                }

                if (dest.exists()) dest.delete()
                if (!partFile.renameTo(dest)) {
                    throw IllegalStateException("Failed to rename ${partFile.path} to ${dest.path}")
                }
                metaFile.delete()
                return
            } finally {
                conn?.disconnect()
            }
        }
        throw IllegalStateException("Failed to download $urlStr after retry")
    }

    private fun parseTotalFromContentRange(header: String): Long? {
        val slash = header.lastIndexOf('/')
        if (slash < 0 || slash + 1 >= header.length) return null
        return header.substring(slash + 1).trim().toLongOrNull()
    }

    private fun readDownloadMeta(metaFile: File): Map<String, String> {
        if (!metaFile.exists()) return emptyMap()
        return try {
            metaFile.readLines(Charsets.UTF_8)
                .mapNotNull { line ->
                    val eq = line.indexOf('=')
                    if (eq > 0) line.substring(0, eq) to line.substring(eq + 1) else null
                }.toMap()
        } catch (_: Throwable) {
            emptyMap()
        }
    }

    private fun writeDownloadMeta(metaFile: File, etag: String, totalBytes: Long) {
        try {
            metaFile.writeText("etag=$etag\ntotal=$totalBytes\n", Charsets.UTF_8)
        } catch (_: Throwable) {
        }
    }

    private fun downloadFile(urlStr: String, dest: File, onPercent: (Int) -> Unit) {
        val tmp = File(dest.parentFile, "${dest.name}.part")
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 20_000
                readTimeout = 60_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "PocketLX/0.1")
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("HTTP $code downloading $urlStr")
            }
            val total = conn.contentLengthLong
            var readTotal = 0L
            var lastPct = -1
            conn.inputStream.use { input ->
                FileOutputStream(tmp).use { output ->
                    val buf = ByteArray(32 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        output.write(buf, 0, n)
                        readTotal += n
                        if (total > 0) {
                            val pct = ((readTotal * 100L) / total).toInt().coerceIn(0, 100)
                            if (pct != lastPct) {
                                lastPct = pct
                                onPercent(pct)
                            }
                        }
                    }
                }
            }
            if (dest.exists()) dest.delete()
            if (!tmp.renameTo(dest)) {
                throw IllegalStateException("Failed to rename ${tmp.path} to ${dest.path}")
            }
        } finally {
            conn?.disconnect()
            if (tmp.exists()) tmp.delete()
        }
    }

    private data class HardLink(val target: String, val linkPath: String)

    private fun ensureParentDirSafe(file: File, destRoot: File) {
        val parent = file.parentFile ?: return
        val rootPath = destRoot.canonicalPath.trimEnd(File.separatorChar)
        val rootPrefix = "$rootPath${File.separatorChar}"
        val parts = mutableListOf<File>()
        var cur: File? = parent
        while (cur != null && cur.path != destRoot.path && cur.path.startsWith(destRoot.path)) {
            parts.add(cur)
            cur = cur.parentFile
        }
        for (dir in parts.asReversed()) {
            val p = dir.toPath()
            if (Files.isSymbolicLink(p)) {
                val linkTarget = runCatching { Files.readSymbolicLink(p).toString() }.getOrNull() ?: continue
                val resolved = if (linkTarget.startsWith("/")) {
                    File(destRoot, linkTarget.trimStart('/'))
                } else {
                    File(dir.parentFile ?: destRoot, linkTarget)
                }
                val resolvedCanonical = runCatching { resolved.canonicalPath }.getOrNull() ?: continue
                if (resolvedCanonical == rootPath || resolvedCanonical.startsWith(rootPrefix)) {
                    resolved.mkdirs()
                }
            } else if (!dir.exists()) {
                dir.mkdirs()
            }
        }
    }

    private fun extractTar(
        input: InputStream,
        destRoot: File,
        isCancelled: () -> Boolean = { false }
    ) {
        val header = ByteArray(512)
        val buf = ByteArray(32 * 1024)
        var pendingLongName: String? = null
        var pendingLongLink: String? = null
        var pendingPaxPath: String? = null
        var pendingPaxLink: String? = null
        val deferredHardLinks = mutableListOf<HardLink>()

        while (true) {
            if (isCancelled()) throw InterruptedIOException("已取消解压")
            if (!readFully(input, header, 512)) break
            if (isAllZero(header)) break

            val rawName = readTarString(header, 0, 100)
            val mode = readTarOctal(header, 100, 8).toInt()
            val size = readTarOctal(header, 124, 12)
            val typeFlag = header[156].toInt().toChar()
            val rawLink = readTarString(header, 157, 100)
            val magic = readTarString(header, 257, 6)
            val prefix = if (magic.startsWith("ustar")) readTarString(header, 345, 155) else ""

            val defaultName = if (prefix.isNotEmpty()) "$prefix/$rawName" else rawName
            val paddedSkip = (512L - (size % 512L)) % 512L

            when (typeFlag) {
                'L' -> {
                    val data = readExactBytes(input, size.toInt())
                    skipFully(input, paddedSkip)
                    pendingLongName = String(data, Charsets.UTF_8).trimEnd('\u0000', '\n')
                    continue
                }
                'K' -> {
                    val data = readExactBytes(input, size.toInt())
                    skipFully(input, paddedSkip)
                    pendingLongLink = String(data, Charsets.UTF_8).trimEnd('\u0000', '\n')
                    continue
                }
                'x', 'g' -> {
                    val data = readExactBytes(input, size.toInt())
                    skipFully(input, paddedSkip)
                    val pax = parsePax(String(data, Charsets.UTF_8))
                    if (typeFlag == 'x') {
                        pax["path"]?.let { pendingPaxPath = it }
                        pax["linkpath"]?.let { pendingPaxLink = it }
                    }
                    continue
                }
            }

            val entryName = sanitizeRelPath(pendingPaxPath ?: pendingLongName ?: defaultName)
            val linkTarget = pendingPaxLink ?: pendingLongLink ?: rawLink
            pendingLongName = null
            pendingLongLink = null
            pendingPaxPath = null
            pendingPaxLink = null

            if (entryName.isEmpty()) {
                skipFully(input, size + paddedSkip)
                continue
            }

            val outFile = File(destRoot, entryName)
            val rootPrefix = destRoot.path.trimEnd('/') + "/"
            if (!outFile.path.startsWith(rootPrefix)) {
                skipFully(input, size + paddedSkip)
                continue
            }

            when (typeFlag) {
                '5' -> {
                    ensureParentDirSafe(outFile, destRoot)
                    outFile.mkdirs()
                    skipFully(input, size + paddedSkip)
                    tryChmod(outFile.path, (mode and 0x1FF) or 0x1C0) // ensure owner rwx
                }
                '2' -> {
                    ensureParentDirSafe(outFile, destRoot)
                    skipFully(input, size + paddedSkip)
                    tryDelete(outFile)
                    try {
                        Os.symlink(linkTarget, outFile.path)
                    } catch (e: Throwable) {
                        Log.w(TAG, "symlink failed $entryName -> $linkTarget: ${e.message}")
                    }
                }
                '1' -> {
                    ensureParentDirSafe(outFile, destRoot)
                    skipFully(input, size + paddedSkip)
                    val cleanTarget = sanitizeRelPath(linkTarget)
                    if (cleanTarget.isNotEmpty()) {
                        deferredHardLinks.add(HardLink(File(destRoot, cleanTarget).path, outFile.path))
                    }
                }
                '0', '\u0000' -> {
                    ensureParentDirSafe(outFile, destRoot)
                    tryDelete(outFile)
                    FileOutputStream(outFile).use { fos ->
                        var remaining = size
                        while (remaining > 0) {
                            val toRead = minOf(remaining, buf.size.toLong()).toInt()
                            val n = input.read(buf, 0, toRead)
                            if (n <= 0) throw IllegalStateException("Unexpected EOF in tar entry $entryName")
                            fos.write(buf, 0, n)
                            remaining -= n
                        }
                    }
                    skipFully(input, paddedSkip)
                    tryChmod(outFile.path, (mode and 0x1FF) or 0x180) // preserve exec, ensure owner rw
                }
                else -> {
                    // Device nodes, FIFOs, etc. cannot be created without root; skip safely.
                    skipFully(input, size + paddedSkip)
                }
            }
        }

        for (hl in deferredHardLinks) {
            try {
                tryDelete(File(hl.linkPath))
                Os.link(hl.target, hl.linkPath)
            } catch (e: Throwable) {
                try {
                    val src = File(hl.target)
                    val dst = File(hl.linkPath)
                    if (src.exists() && src.isFile) {
                        dst.parentFile?.mkdirs()
                        Files.copy(src.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING)
                        val mode = runCatching { Os.lstat(src.path).st_mode and 0x1FF }.getOrDefault(0b110_100_100)
                        tryChmod(dst.path, mode or 0x180)
                    } else {
                        Log.w(TAG, "hardlink failed ${hl.linkPath} -> ${hl.target}: ${e.message}")
                    }
                } catch (copyErr: Throwable) {
                    Log.w(TAG, "hardlink+copy fallback failed ${hl.linkPath} -> ${hl.target}: ${copyErr.message}")
                }
            }
        }
    }

    private fun ensureStandardDirsAndConfig() {
        val dirs = listOf("tmp", "root", "dev", "dev/shm", "proc", "sys", "etc", "var/tmp")
        for (d in dirs) {
            val f = File(rootfsDir, d)
            if (!f.exists()) f.mkdirs()
        }
        tryChmod(File(rootfsDir, "tmp").path, 0b111_111_111)
        tryChmod(File(rootfsDir, "dev/shm").path, 0b111_111_111)

        writeTextReplacingSymlink(
            File(rootfsDir, "etc/resolv.conf"),
            "nameserver 8.8.8.8\nnameserver 1.1.1.1\n"
        )
        writeTextReplacingSymlink(File(rootfsDir, "etc/hostname"), "pocketlx\n")
    }

    private fun resolveExtractedRootfsDir(stagingDir: File): File {
        fun looksLikeRootfs(dir: File): Boolean {
            val hasShell = listOf("bin/sh", "usr/bin/sh", "bin/bash", "usr/bin/bash")
                .any { File(dir, it).exists() }
            return hasShell || hasAnyDynamicLinker(dir)
        }
        if (looksLikeRootfs(stagingDir)) return stagingDir
        val childDirs = stagingDir.listFiles()?.filter {
            it.isDirectory && !Files.isSymbolicLink(it.toPath())
        }.orEmpty()
        if (childDirs.size == 1 && looksLikeRootfs(childDirs[0])) {
            return childDirs[0]
        }
        return stagingDir
    }

    private fun ensureDirReplacingDanglingSymlink(dir: File, forceReplaceSymlink: Boolean = false) {
        val path = dir.toPath()
        val isSymlink = Files.isSymbolicLink(path) || runCatching {
            (Os.lstat(dir.path).st_mode and 0xF000) == 0xA000
        }.getOrDefault(false)
        if (isSymlink && (forceReplaceSymlink || !dir.exists())) {
            runCatching { Files.deleteIfExists(path) }.onFailure { tryDelete(dir) }
            if (Files.isSymbolicLink(path)) {
                tryDelete(dir)
            }
        }
        if (!dir.exists()) {
            dir.mkdirs()
        }
    }

    private fun writeTextReplacingSymlink(file: File, text: String) {
        file.parentFile?.mkdirs()
        val path = file.toPath()
        val isSymlink = Files.isSymbolicLink(path) || runCatching {
            (Os.lstat(file.path).st_mode and 0xF000) == 0xA000
        }.getOrDefault(false)
        if (isSymlink) {
            runCatching { Files.deleteIfExists(path) }.onFailure { tryDelete(file) }
            if (Files.isSymbolicLink(path)) {
                tryDelete(file)
            }
        }
        file.writeText(text, Charsets.UTF_8)
    }

    private fun sanitizeRelPath(raw: String): String {
        var s = raw.replace('\\', '/')
        while (s.startsWith("./")) s = s.substring(2)
        s = s.trimStart('/')
        val parts = s.split('/').filter { it.isNotEmpty() && it != "." }
        if (parts.any { it == ".." }) return ""
        return parts.joinToString("/")
    }

    private fun parsePax(text: String): Map<String, String> {
        val map = mutableMapOf<String, String>()
        var idx = 0
        while (idx < text.length) {
            val space = text.indexOf(' ', idx)
            if (space <= idx) break
            val recLen = text.substring(idx, space).toIntOrNull() ?: break
            val end = (idx + recLen).coerceAtMost(text.length)
            val kv = text.substring(space + 1, end).trimEnd('\n')
            val eq = kv.indexOf('=')
            if (eq > 0) {
                map[kv.substring(0, eq)] = kv.substring(eq + 1)
            }
            idx = end
        }
        return map
    }

    private fun tryChmod(path: String, mode: Int) {
        try {
            Os.chmod(path, mode)
        } catch (_: Throwable) {
        }
    }

    private fun tryDelete(f: File) {
        try {
            Os.remove(f.path)
        } catch (_: Throwable) {
        }
    }

    private fun deleteRecursive(file: File) {
        try {
            val st = Os.lstat(file.path)
            val isDir = (st.st_mode and 0xF000) == 0x4000
            if (isDir) {
                file.listFiles()?.forEach { deleteRecursive(it) }
            }
            Os.remove(file.path)
        } catch (_: Throwable) {
        }
    }

    private fun readFully(input: InputStream, buf: ByteArray, len: Int): Boolean {
        var off = 0
        while (off < len) {
            val n = input.read(buf, off, len - off)
            if (n < 0) return off > 0
            if (n == 0) continue
            off += n
        }
        return true
    }

    private fun readExactBytes(input: InputStream, len: Int): ByteArray {
        val buf = ByteArray(len)
        readFully(input, buf, len)
        return buf
    }

    private fun skipFully(input: InputStream, count: Long) {
        var remaining = count
        val sink = ByteArray(4096)
        while (remaining > 0) {
            val skipped = input.skip(remaining)
            if (skipped > 0) {
                remaining -= skipped
            } else {
                val n = input.read(sink, 0, minOf(remaining, sink.size.toLong()).toInt())
                if (n <= 0) break
                remaining -= n
            }
        }
    }

    private fun isAllZero(buf: ByteArray): Boolean {
        for (b in buf) if (b.toInt() != 0) return false
        return true
    }

    private fun readTarString(buf: ByteArray, off: Int, len: Int): String {
        var end = off
        val max = off + len
        while (end < max && buf[end].toInt() != 0) end++
        return String(buf, off, end - off, Charsets.UTF_8)
    }

    private fun readTarOctal(buf: ByteArray, off: Int, len: Int): Long {
        var result = 0L
        val max = off + len
        var i = off
        while (i < max && (buf[i].toInt() == 0 || buf[i] == ' '.code.toByte())) i++
        while (i < max) {
            val b = buf[i].toInt()
            if (b == 0 || b == ' '.code) break
            if (b in '0'.code..'7'.code) {
                result = (result shl 3) or (b - '0'.code).toLong()
            }
            i++
        }
        return result
    }
}
