package io.github.wkbin.pocketlx

import io.github.wkbin.pocketlx.rootfs.GuestArch
import java.util.concurrent.atomic.AtomicBoolean

data class DesktopLaunchConfig(
    val waylandDisplay: String = "wayland-0",
    val display: String = ":0",
    val xdgRuntimeDir: String = "/tmp",
    val locale: String = "zh_CN.UTF-8",
    val sessionStartCommand: String = "/usr/local/bin/pocketlx-session-start",
    val extraEnv: Map<String, String> = emptyMap()
)

class PocketLxSession(
    private val loaderPath: String,
    private val rootfsPath: String
) {
    companion object {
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
        return startCommand(
            guestCmd = "/bin/sh",
            args = arrayOf("-lc", config.sessionStartCommand),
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
            "MOZ_ENABLE_WAYLAND" to "1",
            "XMODIFIERS" to "@im=pocketlx",
            "GTK_IM_MODULE" to "xim",
            "QT_IM_MODULE" to "xim",
            "XDG_CURRENT_DESKTOP" to "XFCE",
            "XDG_SESSION_TYPE" to "x11"
        )

        for ((rawKey, rawVal) in config.extraEnv) {
            val key = rawKey.trim()
            if (key.isEmpty() || FORBIDDEN_SOFTWARE_ENV_KEYS.contains(key)) continue
            if ((key == "GALLIUM_DRIVER" || key == "MESA_LOADER_DRIVER_OVERRIDE") &&
                (rawVal.equals("llvmpipe", ignoreCase = true) ||
                    rawVal.equals("softpipe", ignoreCase = true) ||
                    rawVal.equals("swrast", ignoreCase = true))
            ) {
                continue
            }
            envMap[key] = rawVal
        }

        return envMap.entries.map { "${it.key}=${it.value}" }.toTypedArray()
    }

    fun runCommandBlocking(
        command: String,
        debugLog: Boolean = false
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
        while (true) {
            val n = PocketLxNative.nativeRead(fd, buf)
            if (n <= 0) break
            sb.append(String(buf, 0, n, Charsets.UTF_8))
        }
        val exitCode = PocketLxNative.nativeWaitPid(pid, false)
        PocketLxNative.nativeClose(fd)
        return Pair(exitCode, sb.toString().replace("\r\n", "\n"))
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
