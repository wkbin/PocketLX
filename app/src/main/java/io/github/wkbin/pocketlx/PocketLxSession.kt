package io.github.wkbin.pocketlx

import java.util.concurrent.atomic.AtomicBoolean

class PocketLxSession(
    private val loaderPath: String,
    private val rootfsPath: String
) {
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
        stop()
        val pair = PocketLxNative.nativeSpawn(
            loaderPath = loaderPath,
            rootfsPath = rootfsPath,
            guestCmd = guestCmd,
            args = args,
            env = emptyArray(),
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
