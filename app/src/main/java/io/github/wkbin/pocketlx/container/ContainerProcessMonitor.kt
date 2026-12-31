package io.github.wkbin.pocketlx.container

import android.os.Process
import android.system.Os
import android.system.OsConstants
import io.github.wkbin.pocketlx.root.RootEngineManager
import java.io.File

data class ContainerProcessInfo(
    val pid: Int,
    val ppid: Int,
    val name: String,
    val command: String,
    val rssKb: Long,
    val cpuTicks: Long,
    val cpuPercent: Double,
    val threads: Int,
    val state: String
)

data class ContainerMonitorSnapshot(
    val processes: List<ContainerProcessInfo>,
    val totalRssKb: Long,
    val totalCpuPercent: Double,
    val hostMemTotalKb: Long,
    val hostMemAvailKb: Long,
    val gpuSummary: String,
    val timestampMs: Long
)

object ContainerProcessMonitor {

    data class ParsedStatus(
        val name: String = "",
        val state: String = "",
        val ppid: Int = 0,
        val vmRssKb: Long = 0L,
        val threads: Int = 1
    )

    fun parseProcStatus(statusText: String): ParsedStatus {
        var name = ""
        var state = ""
        var ppid = 0
        var vmRssKb = 0L
        var threads = 1
        for (rawLine in statusText.lineSequence()) {
            val colon = rawLine.indexOf(':')
            if (colon <= 0) continue
            val key = rawLine.substring(0, colon).trim()
            val value = rawLine.substring(colon + 1).trim()
            when (key) {
                "Name" -> name = value
                "State" -> state = value.substringBefore(' ').trim()
                "PPid" -> ppid = value.toIntOrNull() ?: 0
                "VmRSS" -> vmRssKb = value.substringBefore(' ').toLongOrNull() ?: 0L
                "Threads" -> threads = (value.toIntOrNull() ?: 1).coerceAtLeast(1)
            }
        }
        return ParsedStatus(name, state, ppid, vmRssKb, threads)
    }

    /**
     * Parses `utime + stime` CPU jiffies from `/proc/<pid>/stat`, safely handling
     * process names containing spaces or nested parentheses.
     */
    fun parseProcStatCpuTicks(statText: String): Long {
        val rparen = statText.lastIndexOf(')')
        if (rparen < 0 || rparen + 2 >= statText.length) return 0L
        val fields = statText.substring(rparen + 2).trim().split(Regex("""\s+"""))
        // Field indices after ')': 0=state, 11=utime (14th overall), 12=stime (15th overall)
        val utime = fields.getOrNull(11)?.toLongOrNull() ?: 0L
        val stime = fields.getOrNull(12)?.toLongOrNull() ?: 0L
        return (utime + stime).coerceAtLeast(0L)
    }

    fun parseProcEnviron(envBytes: ByteArray): Map<String, String> {
        if (envBytes.isEmpty()) return emptyMap()
        val map = LinkedHashMap<String, String>()
        var start = 0
        for (i in 0..envBytes.size) {
            if (i == envBytes.size || envBytes[i] == 0.toByte()) {
                if (i > start) {
                    val entry = String(envBytes, start, i - start, Charsets.UTF_8)
                    val eq = entry.indexOf('=')
                    if (eq > 0) {
                        map[entry.substring(0, eq)] = entry.substring(eq + 1)
                    }
                }
                start = i + 1
            }
        }
        return map
    }

    /**
     * Returns `(MemTotalKb, MemAvailableKb)` parsed from `/proc/meminfo`.
     */
    fun parseMemInfo(memInfoText: String): Pair<Long, Long> {
        var total = 0L
        var avail = 0L
        for (line in memInfoText.lineSequence()) {
            when {
                line.startsWith("MemTotal:") ->
                    total = line.removePrefix("MemTotal:").trim().substringBefore(' ').toLongOrNull() ?: 0L
                line.startsWith("MemAvailable:") ->
                    avail = line.removePrefix("MemAvailable:").trim().substringBefore(' ').toLongOrNull() ?: 0L
            }
        }
        return total to avail
    }

    fun formatGuestCommand(
        environ: Map<String, String>,
        cmdlineBytes: ByteArray,
        fallbackName: String
    ): Pair<String, String> {
        val rawArgs = if (cmdlineBytes.isNotEmpty()) {
            String(cmdlineBytes, Charsets.UTF_8)
                .split('\u0000')
                .filter { it.isNotEmpty() }
        } else {
            emptyList()
        }

        val cleanedArgs = if (rawArgs.isNotEmpty() && rawArgs[0].contains("liblxloader.so")) {
            var idx = 1
            while (idx < rawArgs.size) {
                when (rawArgs[idx]) {
                    "--rootfs" -> idx += 2
                    "--debug" -> idx += 1
                    else -> break
                }
            }
            if (idx < rawArgs.size) rawArgs.subList(idx, rawArgs.size) else rawArgs
        } else {
            rawArgs
        }

        val guestElf = environ["__POCKETLX_ELF"]?.takeIf { it.isNotBlank() }
        val argv0 = environ["__POCKETLX_ARGV0"]?.takeIf { it.isNotBlank() }
        val displayName = (cleanedArgs.firstOrNull() ?: argv0 ?: guestElf ?: fallbackName)
            .substringAfterLast('/')
            .ifBlank { fallbackName }
        val fullCmd = if (cleanedArgs.isNotEmpty()) {
            cleanedArgs.joinToString(" ")
        } else {
            guestElf ?: fallbackName
        }
        return displayName to fullCmd
    }

    internal fun matchesContainerRoot(
        env: Map<String, String>,
        cmdBytes: ByteArray,
        canonicalRoot: String,
        absoluteRoot: String
    ): Boolean {
        val envRoot = env["__POCKETLX_ROOTFS"]?.trimEnd('/')
        if (envRoot != null) {
            return envRoot == canonicalRoot || envRoot == absoluteRoot
        }
        if (cmdBytes.isEmpty()) return false
        val tokens = String(cmdBytes, Charsets.UTF_8).split('\u0000')
        return tokens.any { tok ->
            if (tok.isEmpty()) return@any false
            val norm = tok.trimEnd('/')
            norm == canonicalRoot ||
                norm == absoluteRoot ||
                norm.startsWith("$canonicalRoot/") ||
                norm.startsWith("$absoluteRoot/")
        }
    }

    fun scanContainer(
        rootfsDir: File,
        prevCpuTicks: Map<Int, Long>,
        elapsedSec: Double,
        gpuSummary: String,
        useRoot: Boolean = false
    ): ContainerMonitorSnapshot {
        val nowMs = System.currentTimeMillis()
        val canonicalRoot = runCatching { rootfsDir.canonicalPath }.getOrDefault(rootfsDir.absolutePath)
            .trimEnd('/')
        val myPid = Process.myPid()
        val (memTotal, memAvail) = runCatching {
            parseMemInfo(File("/proc/meminfo").readText(Charsets.UTF_8))
        }.getOrDefault(0L to 0L)

        val clkTck = runCatching {
            Os.sysconf(OsConstants._SC_CLK_TCK).toDouble().coerceAtLeast(1.0)
        }.getOrDefault(100.0)

        if (useRoot) {
            val rootRows = RootEngineManager.scanRootContainerProcesses(
                canonicalRoot = canonicalRoot,
                absoluteRoot = rootfsDir.absolutePath.trimEnd('/')
            )
            if (rootRows.isNotEmpty()) {
                val rootProcs = rootRows.map { r ->
                    val prevTicks = prevCpuTicks[r.pid]
                    val cpuPct = if (prevTicks != null && elapsedSec > 0.05 && r.cpuTicks >= prevTicks) {
                        (((r.cpuTicks - prevTicks) / clkTck) / elapsedSec * 100.0).coerceIn(0.0, 1600.0)
                    } else {
                        0.0
                    }
                    ContainerProcessInfo(
                        pid = r.pid,
                        ppid = r.ppid,
                        name = r.name,
                        command = r.command,
                        rssKb = r.rssKb,
                        cpuTicks = r.cpuTicks,
                        cpuPercent = cpuPct,
                        threads = r.threads,
                        state = r.state
                    )
                }.sortedByDescending { it.rssKb }
                return ContainerMonitorSnapshot(
                    processes = rootProcs,
                    totalRssKb = rootProcs.sumOf { it.rssKb },
                    totalCpuPercent = rootProcs.sumOf { it.cpuPercent },
                    hostMemTotalKb = memTotal,
                    hostMemAvailKb = memAvail,
                    gpuSummary = gpuSummary,
                    timestampMs = nowMs
                )
            }
        }

        val procDir = File("/proc")
        val pidDirs = procDir.listFiles() ?: emptyArray()
        val procs = mutableListOf<ContainerProcessInfo>()

        for (entry in pidDirs) {
            val pid = entry.name.toIntOrNull() ?: continue
            if (pid == myPid || pid <= 0) continue

            val envBytes = runCatching { File(entry, "environ").readBytes() }.getOrNull() ?: ByteArray(0)
            val env = parseProcEnviron(envBytes)
            val cmdBytes = runCatching { File(entry, "cmdline").readBytes() }.getOrNull() ?: ByteArray(0)

            val matched = matchesContainerRoot(
                env = env,
                cmdBytes = cmdBytes,
                canonicalRoot = canonicalRoot,
                absoluteRoot = rootfsDir.absolutePath.trimEnd('/')
            )
            if (!matched) continue

            val statusText = runCatching { File(entry, "status").readText(Charsets.UTF_8) }.getOrNull() ?: continue
            val status = parseProcStatus(statusText)
            val statText = runCatching { File(entry, "stat").readText(Charsets.UTF_8) }.getOrNull().orEmpty()
            val ticks = parseProcStatCpuTicks(statText)
            val prevTicks = prevCpuTicks[pid]
            val cpuPct = if (prevTicks != null && elapsedSec > 0.05 && ticks >= prevTicks) {
                (((ticks - prevTicks) / clkTck) / elapsedSec * 100.0).coerceIn(0.0, 1600.0)
            } else {
                0.0
            }
            val (name, cmd) = formatGuestCommand(env, cmdBytes, status.name.ifBlank { "pid-$pid" })
            procs.add(
                ContainerProcessInfo(
                    pid = pid,
                    ppid = status.ppid,
                    name = name,
                    command = cmd,
                    rssKb = status.vmRssKb,
                    cpuTicks = ticks,
                    cpuPercent = cpuPct,
                    threads = status.threads,
                    state = status.state
                )
            )
        }

        procs.sortByDescending { it.rssKb }
        val totalRss = procs.sumOf { it.rssKb }
        val totalCpu = procs.sumOf { it.cpuPercent }
        return ContainerMonitorSnapshot(
            processes = procs,
            totalRssKb = totalRss,
            totalCpuPercent = totalCpu,
            hostMemTotalKb = memTotal,
            hostMemAvailKb = memAvail,
            gpuSummary = gpuSummary,
            timestampMs = nowMs
        )
    }

    fun terminateProcess(pid: Int, force: Boolean = false, useRoot: Boolean = false): Boolean {
        if (pid <= 0 || pid == Process.myPid()) return false
        if (useRoot) {
            return RootEngineManager.terminatePidAsRoot(pid, force)
        }
        return runCatching {
            Os.kill(pid, if (force) OsConstants.SIGKILL else OsConstants.SIGTERM)
            true
        }.getOrDefault(false)
    }
}
