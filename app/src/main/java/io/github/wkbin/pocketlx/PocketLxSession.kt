package io.github.wkbin.pocketlx

import io.github.wkbin.pocketlx.rootfs.DesktopEnvironment
import io.github.wkbin.pocketlx.rootfs.GuestArch
import io.github.wkbin.pocketlx.settings.GpuRenderMode
import java.util.concurrent.atomic.AtomicBoolean

data class DesktopLaunchConfig(
    val waylandDisplay: String = "wayland-0",
    val display: String = ":0",
    val xdgRuntimeDir: String = "/tmp",
    val locale: String = "zh_CN.UTF-8",
    val sessionStartCommand: String = "/usr/local/bin/pocketlx-session-start",
    val uiScale: Float = 1.0f,
    val desktop: DesktopEnvironment = DesktopEnvironment.XFCE,
    val gpuMode: GpuRenderMode = GpuRenderMode.ZINK_HARDWARE,
    val audioEnabled: Boolean = true,
    val sharedHostDir: String? = null,
    val cursorThemeOverride: String? = null,
    val extraEnv: Map<String, String> = emptyMap()
)

class PocketLxSession(
    private val loaderPath: String,
    private val rootfsPath: String
) {
    companion object {
        const val MAX_RUN_COMMAND_CHARS = 2 * 1024 * 1024
        private const val WAIT_PID_TIMEOUT_MS = 10_000L
        private const val WAIT_PID_POLL_MS = 20L
        private const val TRUNCATION_MARKER = "\n...[PocketLX output truncated at 2 MB]"
        private val FORBIDDEN_SOFTWARE_ENV_KEYS = setOf("LIBGL_ALWAYS_SOFTWARE")
    }

    private var masterFd: Int = -1
    private var childPid: Int = -1
    private val running = AtomicBoolean(false)
    private var readerThread: Thread? = null

    fun isRunning(): Boolean = running.get()

    fun startShell(
        onOutput: (String) -> Unit,
        onExit: (Int) -> Unit,
        debugLog: Boolean = false
    ): Boolean {
        return startCommand(
            guestCmd = "/bin/sh",
            args = arrayOf("-l"),
            onOutput = onOutput,
            onExit = onExit,
            debugLog = debugLog
        )
    }

    fun startCommand(
        guestCmd: String,
        args: Array<String>,
        onOutput: (String) -> Unit,
        onExit: (Int) -> Unit,
        debugLog: Boolean = false
    ): Boolean {
        return startCommand(
            guestCmd = guestCmd,
            args = args,
            env = emptyArray(),
            onOutput = onOutput,
            onExit = onExit,
            debugLog = debugLog,
            targetRootfsPath = rootfsPath
        )
    }

    fun startCommand(
        guestCmd: String,
        args: Array<String>,
        env: Array<String>,
        onOutput: (String) -> Unit,
        onExit: (Int) -> Unit,
        debugLog: Boolean = false,
        targetRootfsPath: String = rootfsPath
    ): Boolean {
        stop()
        val pair = PocketLxNative.nativeSpawn(
            loaderPath = loaderPath,
            rootfsPath = targetRootfsPath,
            guestCmd = guestCmd,
            args = args,
            env = env,
            rows = 36,
            cols = 100,
            debugLog = debugLog
        ) ?: return false

        masterFd = pair[0]
        childPid = pair[1]
        running.set(true)

        readerThread = Thread({
            val buf = ByteArray(8192)
            while (running.get()) {
                val n = PocketLxNative.nativeRead(masterFd, buf)
                if (n <= 0) break
                onOutput(String(buf, 0, n, Charsets.UTF_8))
            }
            val code = if (childPid > 0) PocketLxNative.nativeWaitPid(childPid, false) else -1
            running.set(false)
            onExit(code)
        }, "PocketLX-PTY").apply {
            isDaemon = true
            start()
        }
        return true
    }

    fun startUbuntuDesktopSession(
        ubuntuRootfsPath: String = rootfsPath,
        config: DesktopLaunchConfig = DesktopLaunchConfig(),
        onOutput: (String) -> Unit,
        onExit: (Int) -> Unit,
        debugLog: Boolean = false
    ): Boolean {
        val env = buildUbuntuDesktopEnv(config)
        val launchCmd = if (config.desktop == DesktopEnvironment.KDE) {
            "if command -v kbuildsycoca5 >/dev/null 2>&1 && ! find /root/.cache -maxdepth 1 -name 'ksycoca5_*' -type f 2>/dev/null | grep -q .; then kbuildsycoca5 --noincremental >/dev/null 2>&1 || true; fi; exec ${config.sessionStartCommand}"
        } else {
            config.sessionStartCommand
        }
        return startCommand(
            guestCmd = "/bin/sh",
            args = arrayOf("-lc", launchCmd),
            env = env,
            onOutput = onOutput,
            onExit = onExit,
            debugLog = debugLog,
            targetRootfsPath = ubuntuRootfsPath
        )
    }

    fun buildUbuntuDesktopEnv(
        config: DesktopLaunchConfig = DesktopLaunchConfig(),
        arch: GuestArch = GuestArch.host()
    ): Array<String> {
        val envMap = linkedMapOf(
            "HOME" to "/root",
            "USER" to "root",
            "LOGNAME" to "root",
            "TERM" to "xterm-256color",
            "PATH" to "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
            "LANG" to config.locale,
            "LC_ALL" to config.locale,
            "XDG_RUNTIME_DIR" to config.xdgRuntimeDir,
            "WAYLAND_DISPLAY" to config.waylandDisplay,
            "DISPLAY" to config.display,
            "VK_ICD_FILENAMES" to "/usr/share/vulkan/icd.d/${arch.vkIcdFilename}",
            "MESA_LOADER_DRIVER_OVERRIDE" to "zink",
            "GALLIUM_DRIVER" to "zink",
            "LIBGL_KOPPER_DRI2" to "1",
            "GDK_BACKEND" to "x11",
            "QT_QPA_PLATFORM" to "xcb",
            "QT_XCB_GL_INTEGRATION" to "xcb_egl",
            "MOZ_ENABLE_WAYLAND" to "0",
            "MOZ_DISABLE_CONTENT_SANDBOX" to "1",
            "MOZ_DISABLE_RDD_SANDBOX" to "1",
            "MOZ_DISABLE_GMP_SANDBOX" to "1",
            "MOZ_DISABLE_UTILITY_SANDBOX" to "1",
            "MOZ_DISABLE_GPU_SANDBOX" to "1",
            "MOZ_DISABLE_SOCKET_PROCESS_SANDBOX" to "1",
            "MOZ_FAKE_NO_SANDBOX" to "1",
            "MOZ_GTK_TITLEBAR_DECORATION" to "system",
            "XMODIFIERS" to "@im=pocketlx",
            "GTK_IM_MODULE" to "xim",
            "QT_IM_MODULE" to "xim",
            "POCKETLX_DESKTOP" to config.desktop.id,
            "XDG_CURRENT_DESKTOP" to if (config.desktop == DesktopEnvironment.KDE) "KDE" else "XFCE",
            "XDG_SESSION_TYPE" to "x11",
            "POCKETLX_GPU_MODE" to config.gpuMode.id
        )

        when (config.gpuMode) {
            GpuRenderMode.SOFTWARE_LLVMPIPE -> {
                envMap.remove("VK_ICD_FILENAMES")
                envMap.remove("LIBGL_KOPPER_DRI2")
                envMap["LIBGL_ALWAYS_SOFTWARE"] = "1"
                envMap["MESA_LOADER_DRIVER_OVERRIDE"] = "llvmpipe"
                envMap["GALLIUM_DRIVER"] = "llvmpipe"
            }
            GpuRenderMode.ZINK_SAFE -> {
                envMap["ZINK_DEBUG"] = "sync"
                envMap["MESA_SHADER_CACHE_DISABLE"] = "1"
                envMap["QSG_RENDER_LOOP"] = "basic"
            }
            GpuRenderMode.ZINK_HARDWARE -> Unit
        }

        if (config.desktop == DesktopEnvironment.KDE) {
            envMap["DESKTOP_SESSION"] = "plasma"
            envMap["KDE_SESSION_VERSION"] = "5"
            envMap["KDE_FULL_SESSION"] = "true"
            envMap["PLASMA_USE_QT_SCALING"] = "1"
            envMap["QT_AUTO_SCREEN_SCALE_FACTOR"] = "0"
            envMap["KWIN_COMPOSE"] = "N"
            envMap["QV4_FORCE_INTERPRETER"] = "1"
            envMap["XLIB_SKIP_ARGB_VISUALS"] = "1"
            envMap.putIfAbsent("QSG_RENDER_LOOP", "basic")
        }

        val cursorSize = when {
            config.uiScale >= 1.95f -> 48
            config.uiScale >= 1.35f -> 36
            else -> 24
        }
        val defaultCursorTheme = if (config.desktop == DesktopEnvironment.KDE) "breeze_cursors" else "Adwaita"
        val cursorTheme = config.cursorThemeOverride?.takeIf { it.isNotBlank() } ?: defaultCursorTheme
        envMap["XCURSOR_SIZE"] = cursorSize.toString()
        envMap["XCURSOR_THEME"] = cursorTheme

        if (config.uiScale > 1.05f) {
            val scaleStr = io.github.wkbin.pocketlx.display.DesktopResolutionScaler.formatUiScale(config.uiScale)
            envMap["QT_SCALE_FACTOR"] = scaleStr
            envMap["ELM_SCALE"] = scaleStr
            if (config.uiScale >= 1.95f) {
                envMap["GDK_SCALE"] = "2"
                envMap["GDK_DPI_SCALE"] = "1"
            } else {
                // GTK3 X11 requires integer GDK_SCALE; apply fractional scaling via GDK_DPI_SCALE.
                envMap["GDK_SCALE"] = "1"
                envMap["GDK_DPI_SCALE"] = scaleStr
            }
        }

        if (config.audioEnabled) {
            envMap["PULSE_SERVER"] = "unix:/tmp/.pocketlx_pulse"
            envMap["PULSE_COOKIE"] = "/tmp/.pocketlx_pulse_cookie"
        }
        val sharedDir = config.sharedHostDir?.trim()
        if (!sharedDir.isNullOrEmpty()) {
            envMap["__POCKETLX_SHARED_HOST"] = sharedDir
        }

        val allowSoftwareOverride = config.gpuMode == GpuRenderMode.SOFTWARE_LLVMPIPE
        for ((rawKey, rawVal) in config.extraEnv) {
            val key = rawKey.trim()
            if (key.isEmpty()) continue
            if (!allowSoftwareOverride) {
                if (FORBIDDEN_SOFTWARE_ENV_KEYS.contains(key)) continue
                if ((key == "GALLIUM_DRIVER" || key == "MESA_LOADER_DRIVER_OVERRIDE") &&
                    (rawVal.equals("llvmpipe", ignoreCase = true) ||
                        rawVal.equals("softpipe", ignoreCase = true) ||
                        rawVal.equals("swrast", ignoreCase = true))
                ) {
                    continue
                }
            }
            envMap[key] = rawVal
        }

        return envMap.entries.map { "${it.key}=${it.value}" }.toTypedArray()
    }

    fun runCommandBlocking(
        command: String,
        debugLog: Boolean = false,
        timeoutMs: Long = WAIT_PID_TIMEOUT_MS
    ): Pair<Int, String> {
        val pair = PocketLxNative.nativeSpawn(
            loaderPath = loaderPath,
            rootfsPath = rootfsPath,
            guestCmd = "/bin/sh",
            args = arrayOf("-c", command),
            env = emptyArray(),
            rows = 40,
            cols = 120,
            debugLog = debugLog
        ) ?: return Pair(-1, "[PocketLX] nativeSpawn failed")

        val fd = pair[0]
        val pid = pair[1]
        val sb = StringBuilder()
        val buf = ByteArray(8192)
        var truncated = false
        val exitCode = try {
            while (true) {
                val n = PocketLxNative.nativeRead(fd, buf)
                if (n <= 0) break
                if (!truncated) {
                    val remaining = MAX_RUN_COMMAND_CHARS - sb.length
                    if (remaining > 0) {
                        val chunk = String(buf, 0, n, Charsets.UTF_8)
                        if (chunk.length <= remaining) {
                            sb.append(chunk)
                        } else {
                            sb.append(chunk, 0, remaining)
                            truncated = true
                        }
                    } else {
                        truncated = true
                    }
                }
            }
            waitForPidWithTimeout(pid, timeoutMs)
        } finally {
            PocketLxNative.nativeClose(fd)
        }
        val normalized = sb.toString().replace("\r\n", "\n")
        val output = if (truncated) normalized + TRUNCATION_MARKER else normalized
        return Pair(exitCode, output)
    }

    private fun waitForPidWithTimeout(
        pid: Int,
        timeoutMs: Long = WAIT_PID_TIMEOUT_MS
    ): Int {
        if (pid <= 0) return -1
        val deadlineMs = System.currentTimeMillis() + timeoutMs
        while (true) {
            val code = PocketLxNative.nativeWaitPid(pid, true)
            if (code != -2) {
                return code
            }
            if (System.currentTimeMillis() >= deadlineMs) {
                PocketLxNative.nativeKill(pid, 15) // SIGTERM
                val killDeadlineMs = System.currentTimeMillis() + 500L
                while (System.currentTimeMillis() < killDeadlineMs) {
                    val afterTerm = PocketLxNative.nativeWaitPid(pid, true)
                    if (afterTerm != -2) return afterTerm
                    try {
                        Thread.sleep(WAIT_PID_POLL_MS)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        break
                    }
                }
                PocketLxNative.nativeKill(pid, 9) // SIGKILL
                return PocketLxNative.nativeWaitPid(pid, false)
            }
            try {
                Thread.sleep(WAIT_PID_POLL_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                PocketLxNative.nativeKill(pid, 15)
                return PocketLxNative.nativeWaitPid(pid, false)
            }
        }
    }

    fun sendLine(line: String) {
        if (!running.get() || masterFd < 0) return
        val bytes = (line + "\n").toByteArray(Charsets.UTF_8)
        Thread({
            PocketLxNative.nativeWrite(masterFd, bytes)
        }, "PocketLX-Write").start()
    }

    fun stop() {
        running.set(false)
        val pid = childPid
        val fd = masterFd
        childPid = -1
        masterFd = -1
        if (pid > 0) {
            PocketLxNative.nativeKill(pid, 15) // SIGTERM
        }
        if (fd >= 0) {
            PocketLxNative.nativeClose(fd)
        }
    }
}
