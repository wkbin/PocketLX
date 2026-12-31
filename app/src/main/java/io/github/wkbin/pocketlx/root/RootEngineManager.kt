package io.github.wkbin.pocketlx.root

import android.content.Context
import android.os.Process
import android.system.Os
import android.system.OsConstants
import io.github.wkbin.pocketlx.settings.ContainerEngine
import io.github.wkbin.pocketlx.settings.PocketLxSettings
import java.io.File
import java.util.concurrent.TimeUnit

data class RootProbeResult(
    val suFound: Boolean,
    val granted: Boolean,
    val suPath: String?,
    val versionInfo: String,
    val error: String = ""
)

data class RootProcRaw(
    val pid: Int,
    val ppid: Int,
    val threads: Int,
    val rssKb: Long,
    val state: String,
    val cpuTicks: Long,
    val name: String,
    val command: String
)

data class RootKernelCapabilities(
    val mntNs: Boolean = false,
    val pidNs: Boolean = false,
    val utsNs: Boolean = false,
    val ipcNs: Boolean = false,
    val netNs: Boolean = false,
    val userNs: Boolean = false,
    val cgroupV2: Boolean = false,
    val devptsNewInstance: Boolean = false,
    val sysvIpc: Boolean = false,
    val pageSize: Long = 4096L,
    val kernelRelease: String = "unknown",
    val pid1Ready: Boolean = false,
    val systemdReady: Boolean = false,
    val error: String = ""
)

data class Pid1BootResult(
    val ok: Boolean,
    val hostPid: Int = -1,
    val mode: String = "",
    val error: String = ""
)

object RootEngineManager {

    private val SU_CANDIDATE_PATHS = listOf(
        "/system/bin/su",
        "/system/xbin/su",
        "/sbin/su",
        "/debug_ramdisk/su",
        "/su/bin/su",
        "/data/adb/ksu/bin/su",
        "/data/adb/ap/bin/su"
    )

    private val SESSION_ID_REGEX = Regex("""^[a-zA-Z0-9_-]{4,64}$""")

    fun findSuBinary(): String? {
        for (path in SU_CANDIDATE_PATHS) {
            val f = File(path)
            if (f.exists() && f.canExecute()) return path
        }
        val pathEnv = System.getenv("PATH").orEmpty()
        for (dir in pathEnv.split(':')) {
            val trimmed = dir.trim()
            if (trimmed.isEmpty()) continue
            val candidate = File(trimmed, "su")
            if (candidate.exists() && candidate.canExecute()) {
                return candidate.absolutePath
            }
        }
        return null
    }

    fun parseUidZero(output: String): Boolean {
        val firstLine = output.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() }
            ?: return false
        return firstLine == "0" || output.contains("uid=0(")
    }

    fun shellSingleQuote(value: String): String {
        return "'" + value.replace("'", "'\\''") + "'"
    }

    fun isSafeRootSessionId(sessionId: String): Boolean =
        SESSION_ID_REGEX.matches(sessionId)

    fun isHost16KbPageSize(): Boolean =
        runCatching { Os.sysconf(OsConstants._SC_PAGESIZE) > 4096L }.getOrDefault(false)

    fun resolveEffectiveEngine(context: Context, requested: ContainerEngine): ContainerEngine {
        return if (requested.isRootBased() &&
            PocketLxSettings.isRootAccessGranted(context)
        ) {
            requested
        } else {
            ContainerEngine.LXKERNEL
        }
    }

    fun parseKernelProbeOutput(output: String, fallbackError: String = ""): RootKernelCapabilities {
        val map = LinkedHashMap<String, String>()
        for (line in output.lineSequence()) {
            val trimmed = line.trim()
            val eq = trimmed.indexOf('=')
            if (eq <= 0) continue
            map[trimmed.substring(0, eq)] = trimmed.substring(eq + 1)
        }
        if (map.isEmpty()) {
            return RootKernelCapabilities(error = fallbackError.ifBlank { output.trim() })
        }
        fun flag(key: String): Boolean = map[key] == "1"
        val mnt = flag("mnt_ns")
        val pid = flag("pid_ns")
        val uts = flag("uts_ns")
        val ipc = flag("ipc_ns")
        val net = flag("net_ns")
        val user = flag("user_ns")
        val cg2 = flag("cgroup_v2")
        val pts = flag("devpts_newinstance")
        val sysv = flag("sysvipc")
        val pageSize = map["page_size"]?.toLongOrNull() ?: 4096L
        val kernel = map["kernel"]?.ifBlank { "unknown" } ?: "unknown"
        val pid1Ready = if (map.containsKey("pid1_ready")) flag("pid1_ready") else (mnt && pid)
        val systemdReady = if (map.containsKey("systemd_ready")) flag("systemd_ready") else (mnt && pid && uts && ipc && cg2)
        return RootKernelCapabilities(
            mntNs = mnt,
            pidNs = pid,
            utsNs = uts,
            ipcNs = ipc,
            netNs = net,
            userNs = user,
            cgroupV2 = cg2,
            devptsNewInstance = pts,
            sysvIpc = sysv,
            pageSize = pageSize,
            kernelRelease = kernel,
            pid1Ready = pid1Ready,
            systemdReady = systemdReady
        )
    }

    fun probeKernelCapabilities(
        rootHelperPath: String,
        timeoutMs: Long = 8_000L
    ): RootKernelCapabilities {
        val suBin = findSuBinary() ?: "su"
        val res = runSuCommand(
            suBin = suBin,
            shellCmd = "${shellSingleQuote(rootHelperPath)} --probe-kernel",
            timeoutMs = timeoutMs
        )
        return parseKernelProbeOutput(res.output, res.error)
    }

    fun pidFileForRootfs(rootfsDir: File): File {
        val parent = rootfsDir.parentFile ?: rootfsDir
        return File(parent, ".lxroot_pid1.pid")
    }

    fun parsePid1BootOutput(output: String, exitCode: Int, error: String = ""): Pid1BootResult {
        val match = Regex("""PID1_READY\s+pid=(\d+)\s+mode=([a-zA-Z0-9_-]+)""").find(output)
        if (match != null) {
            val pid = match.groupValues[1].toIntOrNull() ?: -1
            val mode = match.groupValues[2]
            if (pid > 1) {
                return Pid1BootResult(ok = true, hostPid = pid, mode = mode)
            }
        }
        return Pid1BootResult(
            ok = false,
            error = error.ifBlank { output.trim().ifBlank { "exit=$exitCode" } }
        )
    }

    fun getRunningPid1HostPid(rootfsDir: File): Int {
        val pidFile = pidFileForRootfs(rootfsDir)
        if (!pidFile.exists()) return -1
        val pid = runCatching { pidFile.readText(Charsets.UTF_8).trim().toIntOrNull() }.getOrNull() ?: -1
        if (pid <= 1) return -1
        val procDir = File("/proc/$pid")
        if (procDir.exists()) return pid
        val suBin = findSuBinary() ?: return -1
        val res = runSuCommand(suBin, "kill -0 $pid 2>/dev/null && echo ALIVE", 2_000L)
        return if (res.exitCode == 0 && res.output.contains("ALIVE")) pid else -1
    }

    fun isPid1Running(rootfsDir: File): Boolean = getRunningPid1HostPid(rootfsDir) > 1

    private fun appendU32Le(out: java.io.ByteArrayOutputStream, value: Int) {
        out.write(value and 0xFF)
        out.write((value ushr 8) and 0xFF)
        out.write((value ushr 16) and 0xFF)
        out.write((value ushr 24) and 0xFF)
    }

    private fun appendSpecString(out: java.io.ByteArrayOutputStream, value: String) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        appendU32Le(out, bytes.size)
        out.write(bytes)
    }

    private fun serializeBootSpec(
        rootfsPath: String,
        envp: List<String>,
        useSystemd: Boolean
    ): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        out.write(byteArrayOf('P'.code.toByte(), 'L'.code.toByte(), 'X'.code.toByte(), 'R'.code.toByte(), '1'.code.toByte(), 0))
        val flagPid1Boot = 1 shl 1
        val flagUseSystemd = if (useSystemd) (1 shl 3) else 0
        val flagSafeDev = 1 shl 4
        appendU32Le(out, flagPid1Boot or flagUseSystemd or flagSafeDev)
        appendSpecString(out, rootfsPath)
        appendSpecString(out, "")
        appendU32Le(out, 0)
        appendU32Le(out, envp.size)
        for (entry in envp) {
            appendSpecString(out, entry)
        }
        return out.toByteArray()
    }

    fun bootPid1Container(
        rootfsDir: File,
        rootHelperPath: String,
        sharedHostDir: String?,
        customMountsEnv: String?,
        hostname: String,
        useSystemd: Boolean,
        timeoutMs: Long = 10_000L
    ): Pid1BootResult {
        val existingPid = getRunningPid1HostPid(rootfsDir)
        if (existingPid > 1) {
            return Pid1BootResult(ok = true, hostPid = existingPid, mode = "existing")
        }
        val pidFile = pidFileForRootfs(rootfsDir)
        val tmpDir = File(rootfsDir, "tmp").apply { mkdirs() }
        val specFile = File(tmpDir, ".pocketlx_pid1_spec_${System.nanoTime()}.bin")
        val envp = buildList {
            add("__POCKETLX_ROOTFS=${rootfsDir.absolutePath}")
            add("__POCKETLX_PIDFILE=${pidFile.absolutePath}")
            add("__POCKETLX_USE_SYSTEMD=${if (useSystemd) "1" else "0"}")
            if (!sharedHostDir.isNullOrBlank()) add("__POCKETLX_SHARED_HOST=$sharedHostDir")
            if (!customMountsEnv.isNullOrBlank()) add("__POCKETLX_MOUNTS=$customMountsEnv")
            if (hostname.isNotBlank()) add("__POCKETLX_HOSTNAME=$hostname")
        }
        runCatching {
            specFile.writeBytes(serializeBootSpec(rootfsDir.absolutePath, envp, useSystemd))
        }.onFailure { err ->
            return Pid1BootResult(ok = false, error = err.message ?: "spec write failed")
        }
        val suBin = findSuBinary() ?: "su"
        val res = runSuCommand(
            suBin = suBin,
            shellCmd = "env __POCKETLX_ROOTFS=${shellSingleQuote(rootfsDir.absolutePath)} __POCKETLX_ENGINE=root_pid1 ${shellSingleQuote(rootHelperPath)} --boot-pid1 --spec ${shellSingleQuote(specFile.absolutePath)}",
            timeoutMs = timeoutMs
        )
        runCatching { if (specFile.exists()) specFile.delete() }
        return parsePid1BootOutput(res.output, res.exitCode, res.error)
    }

    fun stopPid1Container(
        rootfsDir: File,
        rootHelperPath: String,
        timeoutMs: Long = 6_000L
    ): Boolean {
        val pidFile = pidFileForRootfs(rootfsDir)
        val suBin = findSuBinary() ?: "su"
        val cmd = "${shellSingleQuote(rootHelperPath)} --stop-pid1 --pidfile ${shellSingleQuote(pidFile.absolutePath)} --rootfs ${shellSingleQuote(rootfsDir.absolutePath)}"
        return runSuCommand(suBin, cmd, timeoutMs).exitCode == 0
    }

    fun writeFileAsRoot(
        filesDir: File,
        targetFile: File,
        content: String,
        modeOctal: String = "0644",
        timeoutMs: Long = 5_000L
    ): Boolean {
        return runCatching {
            val containersRoot = File(filesDir, "containers").canonicalPath.trimEnd('/')
            val parent = targetFile.parentFile ?: return false
            val fileName = targetFile.name
            if (fileName.isEmpty() || fileName == "." || fileName == ".." || fileName.contains('/') || fileName.contains('\u0000')) {
                return false
            }
            val canonicalParent = parent.canonicalPath.trimEnd('/')
            if (canonicalParent != containersRoot && !canonicalParent.startsWith("$containersRoot/")) {
                return false
            }
            val safeTargetPath = "$canonicalParent/$fileName"
            val suBin = findSuBinary() ?: "su"
            val qTarget = shellSingleQuote(safeTargetPath)
            val qParent = shellSingleQuote(canonicalParent)
            val b64 = android.util.Base64.encodeToString(content.toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP)
            val safeMode = if (Regex("""^[0-7]{3,4}$""").matches(modeOctal)) modeOctal else "0644"
            val cmd = "mkdir -p $qParent && rm -f $qTarget && printf '%s' ${shellSingleQuote(b64)} | base64 -d > $qTarget && chmod $safeMode $qTarget"
            runSuCommand(suBin, cmd, timeoutMs).exitCode == 0
        }.getOrDefault(false)
    }

    fun requestRootAccess(
        context: Context,
        timeoutMs: Long = 15_000L
    ): RootProbeResult {
        val detectedSu = findSuBinary()
        val suBin = detectedSu ?: "su"
        val res = runSuCommand(
            suBin = suBin,
            shellCmd = "id -u; su -v 2>/dev/null || true",
            timeoutMs = timeoutMs
        )
        val granted = res.exitCode == 0 && parseUidZero(res.output)
        PocketLxSettings.setRootAccessGranted(context, granted)
        val lines = res.output.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        val versionLine = lines.drop(1).firstOrNull().orEmpty()
        return if (granted) {
            RootProbeResult(
                suFound = true,
                granted = true,
                suPath = detectedSu ?: suBin,
                versionInfo = versionLine
            )
        } else {
            RootProbeResult(
                suFound = detectedSu != null || !res.launchFailed,
                granted = false,
                suPath = detectedSu,
                versionInfo = versionLine,
                error = res.error.ifBlank { res.output.trim() }
            )
        }
    }

    fun revokeRootInApp(context: Context) {
        PocketLxSettings.setRootAccessGranted(context, false)
        PocketLxSettings.setDefaultContainerEngine(context, ContainerEngine.LXKERNEL)
    }

    fun reclaimContainerOwnership(
        containerDir: File,
        appUid: Int = Process.myUid(),
        timeoutMs: Long = 30_000L
    ): Boolean {
        val path = containerDir.absolutePath
        if (path.isBlank() || path == "/" || appUid < 1000) return false
        val qContainer = shellSingleQuote(path)
        val qTmp = shellSingleQuote(File(containerDir, "rootfs/tmp").absolutePath)
        val suBin = findSuBinary() ?: "su"
        val cmd = "chown -R $appUid:$appUid $qContainer && (chmod 1777 $qTmp 2>/dev/null || true)"
        return runSuCommand(suBin, cmd, timeoutMs).exitCode == 0
    }

    fun deleteDirectoryAsRoot(
        filesDir: File,
        targetDir: File,
        timeoutMs: Long = 30_000L
    ): Boolean {
        return runCatching {
            val containersRoot = File(filesDir, "containers").canonicalPath.trimEnd('/')
            val canonicalTarget = targetDir.canonicalPath.trimEnd('/')
            if (!canonicalTarget.startsWith("$containersRoot/")) {
                return false
            }
            val suBin = findSuBinary() ?: "su"
            val cmd = "rm -rf ${shellSingleQuote(canonicalTarget)}"
            runSuCommand(suBin, cmd, timeoutMs).exitCode == 0 && !targetDir.exists()
        }.getOrDefault(false)
    }

    fun killRootSession(
        sessionId: String,
        timeoutMs: Long = 5_000L
    ): Boolean {
        if (!isSafeRootSessionId(sessionId)) return false
        val suBin = findSuBinary() ?: "su"
        val marker = "__POCKETLX_SESSION_ID=$sessionId"
        val cmd = """
            pids=""
            for d in /proc/[0-9]*; do
              p=${'$'}{d#/proc/}
              [ -r "${'$'}d/environ" ] || continue
              if tr '\000' '\n' < "${'$'}d/environ" 2>/dev/null | grep -Fxq ${shellSingleQuote(marker)}; then
                pids="${'$'}pids ${'$'}p"
              fi
            done
            if [ -n "${'$'}pids" ]; then
              kill -15 ${'$'}pids 2>/dev/null || true
              sleep 0.2
              for p in ${'$'}pids; do
                kill -9 "${'$'}p" 2>/dev/null || true
              done
            fi
        """.trimIndent()
        return runSuCommand(suBin, cmd, timeoutMs).exitCode == 0
    }

    fun terminatePidAsRoot(
        pid: Int,
        force: Boolean,
        timeoutMs: Long = 4_000L
    ): Boolean {
        if (pid <= 1) return false
        val sig = if (force) 9 else 15
        val suBin = findSuBinary() ?: "su"
        return runSuCommand(suBin, "kill -$sig $pid", timeoutMs).exitCode == 0
    }

    fun scanRootContainerProcesses(
        canonicalRoot: String,
        absoluteRoot: String,
        timeoutMs: Long = 4_000L
    ): List<RootProcRaw> {
        val suBin = findSuBinary() ?: "su"
        val m1 = "__POCKETLX_ROOTFS=${canonicalRoot.trimEnd('/')}"
        val m2 = "__POCKETLX_ROOTFS=${absoluteRoot.trimEnd('/')}"
        val qM1 = shellSingleQuote(m1)
        val qM2 = shellSingleQuote(m2)
        val cmd = """
            for d in /proc/[0-9]*; do
              p=${'$'}{d#/proc/}
              [ -r "${'$'}d/environ" ] || continue
              envmatch=0
              tr '\000' '\n' < "${'$'}d/environ" 2>/dev/null | grep -Fxq $qM1 && envmatch=1
              if [ "${'$'}envmatch" -eq 0 ] && [ $qM1 != $qM2 ]; then
                tr '\000' '\n' < "${'$'}d/environ" 2>/dev/null | grep -Fxq $qM2 && envmatch=1
              fi
              [ "${'$'}envmatch" -eq 1 ] || continue
              name=""; state=""; ppid="0"; rss="0"; threads="1"
              if [ -r "${'$'}d/status" ]; then
                while IFS=':' read -r k v; do
                  v=${'$'}{v#${'$'}{v%%[![:space:]]*}}
                  case "${'$'}k" in
                    Name) name=${'$'}v ;;
                    State) state=${'$'}{v%% *} ;;
                    PPid) ppid=${'$'}{v%% *} ;;
                    VmRSS) rss=${'$'}{v%% *} ;;
                    Threads) threads=${'$'}{v%% *} ;;
                  esac
                done < "${'$'}d/status"
              fi
              ticks="0"
              if [ -r "${'$'}d/stat" ]; then
                statline=$(cat "${'$'}d/stat" 2>/dev/null)
                rest=${'$'}{statline##*) }
                set -- ${'$'}rest
                u=${'$'}{12:-0}
                s=${'$'}{13:-0}
                case "${'$'}u" in ''|*[!0-9]*) u=0 ;; esac
                case "${'$'}s" in ''|*[!0-9]*) s=0 ;; esac
                ticks=$((u + s))
              fi
              cmdline=""
              if [ -r "${'$'}d/cmdline" ]; then
                cmdline=$(tr '\000\t\r\n' '   ' < "${'$'}d/cmdline" 2>/dev/null)
              fi
              printf '%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\n' "${'$'}p" "${'$'}ppid" "${'$'}threads" "${'$'}rss" "${'$'}state" "${'$'}ticks" "${'$'}name" "${'$'}cmdline"
            done
        """.trimIndent()
        val res = runSuCommand(suBin, cmd, timeoutMs)
        if (res.exitCode != 0 || res.output.isBlank()) return emptyList()
        val out = mutableListOf<RootProcRaw>()
        for (line in res.output.lineSequence()) {
            if (line.isBlank()) continue
            val parts = line.split('\t', limit = 8)
            if (parts.size < 7) continue
            val pid = parts[0].trim().toIntOrNull() ?: continue
            if (pid <= 0) continue
            val ppid = parts[1].trim().toIntOrNull() ?: 0
            val threads = (parts[2].trim().toIntOrNull() ?: 1).coerceAtLeast(1)
            val rssKb = (parts[3].trim().toLongOrNull() ?: 0L).coerceAtLeast(0L)
            val state = parts[4].trim()
            val ticks = (parts[5].trim().toLongOrNull() ?: 0L).coerceAtLeast(0L)
            val name = parts[6].trim().ifBlank { "pid-$pid" }
            val cmdline = parts.getOrNull(7)?.trim().orEmpty().ifBlank { name }
            out.add(
                RootProcRaw(
                    pid = pid,
                    ppid = ppid,
                    threads = threads,
                    rssKb = rssKb,
                    state = state,
                    cpuTicks = ticks,
                    name = name,
                    command = cmdline
                )
            )
        }
        return out
    }

    private data class SuExecResult(
        val exitCode: Int,
        val output: String,
        val error: String = "",
        val launchFailed: Boolean = false
    )

    private fun runSuCommand(
        suBin: String,
        shellCmd: String,
        timeoutMs: Long
    ): SuExecResult {
        var process: java.lang.Process? = null
        return try {
            val pb = ProcessBuilder(suBin, "-c", shellCmd)
            pb.redirectErrorStream(true)
            process = pb.start()
            val sb = StringBuilder()
            val reader = Thread({
                runCatching {
                    process.inputStream.bufferedReader(Charsets.UTF_8).use { r ->
                        val buf = CharArray(2048)
                        while (true) {
                            val n = r.read(buf)
                            if (n <= 0) break
                            if (sb.length < 256_000) {
                                sb.append(buf, 0, n)
                            }
                        }
                    }
                }
            }, "PocketLX-SuRead").apply {
                isDaemon = true
                start()
            }
            val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                process.destroyForcibly()
                reader.join(500L)
                return SuExecResult(exitCode = -1, output = sb.toString(), error = "timeout")
            }
            reader.join(1000L)
            SuExecResult(exitCode = process.exitValue(), output = sb.toString())
        } catch (t: Throwable) {
            process?.destroyForcibly()
            SuExecResult(
                exitCode = -1,
                output = "",
                error = t.message ?: t.javaClass.simpleName,
                launchFailed = true
            )
        }
    }
}
