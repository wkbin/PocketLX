package io.github.wkbin.pocketlx.container

import android.content.Context
import io.github.wkbin.pocketlx.PocketLxSession
import io.github.wkbin.pocketlx.devserver.DevServerHelper
import io.github.wkbin.pocketlx.network.ContainerNetworkConfigHelper
import io.github.wkbin.pocketlx.root.RootEngineManager
import io.github.wkbin.pocketlx.storage.SharedStorageHelper
import java.io.File
import java.util.concurrent.ConcurrentHashMap

data class ServiceCommandPreset(
    val id: String,
    val titleZh: String,
    val titleEn: String,
    val command: String,
    val hintZh: String,
    val hintEn: String
) {
    fun localizedTitle(isZh: Boolean): String = if (isZh) titleZh else titleEn
    fun localizedHint(isZh: Boolean): String = if (isZh) hintZh else hintEn
}

object HeadlessServiceManager {

    const val SERVICE_LOG_GUEST_PATH = "/tmp/pocketlx_services.log"
    private const val MAX_LOG_CHARS = 64 * 1024
    private const val MAX_FILE_TAIL_BYTES = 32 * 1024

    val PRESETS: List<ServiceCommandPreset> = listOf(
        ServiceCommandPreset(
            id = "openssh",
            titleZh = "SSH 服务 (Dropbear :2222)",
            titleEn = "SSH Server (Dropbear :2222)",
            command = DevServerHelper.buildSshStartCommand(DevServerHelper.DEFAULT_SSH_PORT),
            hintZh = "免 Root 兼容，可在「随身开发机」一键安装",
            hintEn = "Rootless-compatible; 1-tap install in Dev Server"
        ),
        ServiceCommandPreset(
            id = "code_server",
            titleZh = "code-server (VS Code Web :8080)",
            titleEn = "code-server (VS Code Web :8080)",
            command = DevServerHelper.buildCodeServerStartCommand(DevServerHelper.DEFAULT_CODE_SERVER_PORT, null),
            hintZh = "浏览器访问 http://127.0.0.1:8080",
            hintEn = "Open http://127.0.0.1:8080 in browser"
        ),
        ServiceCommandPreset(
            id = "python_http",
            titleZh = "Python 文件 HTTP 服务 (:8000)",
            titleEn = "Python HTTP File Server (:8000)",
            command = "python3 -m http.server 8000 --directory /root",
            hintZh = "快速共享容器 /root 目录",
            hintEn = "Quickly share /root over HTTP"
        ),
        ServiceCommandPreset(
            id = "custom_script",
            titleZh = "自定义脚本 (/root/startup.sh)",
            titleEn = "Custom Script (/root/startup.sh)",
            command = "sh /root/startup.sh",
            hintZh = "可在容器内自行维护启动脚本",
            hintEn = "Maintain your own script inside container"
        )
    )

    private class ActiveSession(
        val containerId: String,
        val containerName: String,
        val session: PocketLxSession,
        val startedAtMs: Long,
        val logLock: Any = Any(),
        val logBuf: StringBuilder = StringBuilder()
    ) {
        fun appendLog(text: String) {
            if (text.isEmpty()) return
            synchronized(logLock) {
                logBuf.append(text.replace("\r\n", "\n"))
                if (logBuf.length > MAX_LOG_CHARS) {
                    logBuf.delete(0, logBuf.length - MAX_LOG_CHARS)
                }
            }
        }

        fun snapshotLog(): String = synchronized(logLock) { logBuf.toString() }

        fun clear() = synchronized(logLock) { logBuf.setLength(0) }
    }

    private val sessions = ConcurrentHashMap<String, ActiveSession>()

    fun shellSingleQuote(value: String): String =
        "'" + value.replace("'", "'\\''") + "'"

    fun buildHeadlessRunnerScript(commands: List<String>): String {
        val clean = LinuxContainer.sanitizeStartupCommands(commands)
        val sb = StringBuilder()
        sb.append("LOG=").append(shellSingleQuote(SERVICE_LOG_GUEST_PATH)).append('\n')
        sb.append("mkdir -p /tmp /run 2>/dev/null || true\n")
        sb.append(": > \"\$LOG\" 2>/dev/null || true\n")
        sb.append("chmod 0666 \"\$LOG\" 2>/dev/null || true\n")
        sb.append("log_svc() {\n")
        sb.append("  ts=\$(date +%H:%M:%S 2>/dev/null || echo 00:00:00)\n")
        sb.append("  printf '[%s] [PocketLX-Service] %s\\n' \"\$ts\" \"\$*\" | tee -a \"\$LOG\"\n")
        sb.append("}\n")
        sb.append("PIDS=\"\"\n")
        sb.append("cleanup() {\n")
        sb.append("  for p in \$PIDS; do\n")
        sb.append("    kill \"\$p\" 2>/dev/null || true\n")
        sb.append("  done\n")
        sb.append("  wait 2>/dev/null || true\n")
        sb.append("  exit 0\n")
        sb.append("}\n")
        sb.append("trap cleanup INT TERM EXIT\n")
        if (clean.isEmpty()) {
            sb.append("log_svc \"Headless standby started (no startup commands configured).\"\n")
        } else {
            sb.append("log_svc \"Starting ").append(clean.size).append(" service command(s)...\"\n")
            clean.forEachIndexed { idx, cmd ->
                val q = shellSingleQuote(cmd)
                sb.append("log_svc \"[").append(idx + 1).append("] launching: ").append(cmd.replace("\"", "'").replace("$", "").replace("`", "'")).append("\"\n")
                sb.append("( sh -c ").append(q).append(" ) >> \"\$LOG\" 2>&1 &\n")
                sb.append("PIDS=\"\$PIDS \$!\"\n")
            }
        }
        sb.append("while true; do sleep 60 & WAIT_PID=\$!; wait \"\$WAIT_PID\" 2>/dev/null || true; done\n")
        return sb.toString()
    }

    fun buildDesktopStartupScript(commands: List<String>): String {
        val clean = LinuxContainer.sanitizeStartupCommands(commands)
        if (clean.isEmpty()) return ""
        val sb = StringBuilder()
        sb.append("LOG=").append(shellSingleQuote(SERVICE_LOG_GUEST_PATH)).append('\n')
        sb.append("mkdir -p /tmp /run 2>/dev/null || true\n")
        sb.append("touch \"\$LOG\" 2>/dev/null || true\n")
        sb.append("chmod 0666 \"\$LOG\" 2>/dev/null || true\n")
        sb.append("printf '\\n[%s] [PocketLX-Service] Desktop auto-start (%d cmd)\\n' \"\$(date +%H:%M:%S 2>/dev/null || echo 00:00:00)\" ").append(clean.size).append(" >> \"\$LOG\"\n")
        for (cmd in clean) {
            val q = shellSingleQuote(cmd)
            sb.append("nohup sh -c ").append(q).append(" >> \"\$LOG\" 2>&1 </dev/null &\n")
        }
        return sb.toString()
    }

    fun isRunning(containerId: String): Boolean = sessions.containsKey(containerId)

    fun startHeadless(
        context: Context,
        container: LinuxContainer,
        rootfsDir: File,
        loaderPath: String,
        rootHelperPath: String
    ): Boolean {
        if (sessions.containsKey(container.id)) {
            return true
        }
        val appCtx = context.applicationContext
        SharedStorageHelper.ensureCustomMountPoints(rootfsDir, container.customMounts)
        runCatching {
            ContainerNetworkConfigHelper.syncNetworkConfig(appCtx, rootfsDir, container)
        }
        val sharedHost = SharedStorageHelper.resolveHostSharedDir(appCtx, container.sharedStorageEnabled)
        val effectiveEngine = RootEngineManager.resolveEffectiveEngine(appCtx, container.engine)
        val session = PocketLxSession(
            loaderPath = loaderPath,
            rootfsPath = rootfsDir.absolutePath,
            engine = effectiveEngine,
            rootHelperPath = rootHelperPath,
            suPath = RootEngineManager.findSuBinary(),
            pid1UseSystemd = container.pid1UseSystemd
        )
        val env = PocketLxSession.buildShellEnv(
            hostname = container.effectiveHostname(),
            sharedHostDir = sharedHost?.absolutePath,
            customMountsEnv = container.buildCustomMountsEnvValue().ifBlank { null },
            extraEnv = container.customEnv
        )
        val active = ActiveSession(
            containerId = container.id,
            containerName = container.name,
            session = session,
            startedAtMs = System.currentTimeMillis()
        )
        val existing = sessions.putIfAbsent(container.id, active)
        if (existing != null) {
            session.release()
            return true
        }
        val script = buildHeadlessRunnerScript(container.startupCommands)
        val ok = session.startCommand(
            guestCmd = "/bin/sh",
            args = arrayOf("-c", script),
            env = env,
            onOutput = { chunk ->
                active.appendLog(chunk)
            },
            onExit = { code ->
                active.appendLog("\n[PocketLX-Service] exited (code=$code)\n")
                val removed = sessions.remove(container.id, active)
                if (removed) {
                    ContainerRuntimeManager.setHeadlessActive(container.id, false)
                    ContainerKeepAliveService.refreshOrStop(appCtx)
                }
            },
            targetRootfsPath = rootfsDir.absolutePath
        )
        if (!ok) {
            sessions.remove(container.id, active)
            session.release()
            return false
        }
        ContainerRuntimeManager.setHeadlessActive(
            containerId = container.id,
            active = true,
            containerName = container.name
        ) {
            stopHeadless(appCtx, container.id)
        }
        if (ContainerRuntimeManager.activeDesktopContainerId == null) {
            ContainerKeepAliveService.start(
                context = appCtx,
                containerId = container.id,
                containerName = container.name,
                isHeadless = true
            )
        }
        return true
    }

    fun stopHeadless(context: Context, containerId: String) {
        val active = sessions.remove(containerId)
        active?.session?.release()
        ContainerRuntimeManager.setHeadlessActive(containerId, false)
        ContainerKeepAliveService.refreshOrStop(context.applicationContext)
    }

    fun restartHeadless(
        context: Context,
        container: LinuxContainer,
        rootfsDir: File,
        loaderPath: String,
        rootHelperPath: String
    ): Boolean {
        if (isRunning(container.id)) {
            stopHeadless(context, container.id)
            runCatching { Thread.sleep(220) }
        }
        if (container.startupCommands.isEmpty()) {
            return true
        }
        return startHeadless(context, container, rootfsDir, loaderPath, rootHelperPath)
    }

    fun getLiveLog(containerId: String, rootfsDir: File? = null): String {
        val mem = sessions[containerId]?.snapshotLog().orEmpty()
        if (mem.isNotBlank()) return mem
        val dir = rootfsDir ?: return ""
        val logFile = File(dir, "tmp/pocketlx_services.log")
        if (!logFile.exists() || !logFile.isFile) return ""
        return runCatching {
            val len = logFile.length()
            if (len <= MAX_FILE_TAIL_BYTES) {
                logFile.readText(Charsets.UTF_8)
            } else {
                logFile.inputStream().use { ins ->
                    ins.skip(len - MAX_FILE_TAIL_BYTES)
                    String(ins.readBytes(), Charsets.UTF_8)
                }
            }
        }.getOrDefault("")
    }

    fun clearLog(containerId: String, rootfsDir: File? = null) {
        sessions[containerId]?.clear()
        if (rootfsDir != null) {
            runCatching {
                val logFile = File(rootfsDir, "tmp/pocketlx_services.log")
                if (logFile.exists()) logFile.writeText("", Charsets.UTF_8)
            }
        }
    }
}
