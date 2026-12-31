package io.github.wkbin.pocketlx.onboarding

import android.app.Activity
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.MediaStore
import android.system.Os
import android.system.OsConstants
import android.util.Log
import io.github.wkbin.pocketlx.container.ContainerStore
import io.github.wkbin.pocketlx.display.GpuDiagnostics
import io.github.wkbin.pocketlx.settings.PocketLxSettings
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

data class RecentExitSummary(
    val hasCrash: Boolean,
    val badgeText: String,
    val detailText: String
)

object DiagnosticsExporter {

    private const val TAG = "PocketLX"
    const val GITHUB_NEW_ISSUE_URL = "https://github.com/wkbin/PocketLX/issues/new"
    private const val MAX_SESSION_LOG_BYTES = 24 * 1024
    private const val MAX_BRIDGE_LOG_BYTES = 4 * 1024
    private const val MAX_EXIT_TRACE_BYTES = 8 * 1024
    private const val MAX_SHARE_TEXT_CHARS = 80_000

    private val mediaStoreUris = ConcurrentHashMap<String, android.net.Uri>()
    private val exportedLocationLabels = ConcurrentHashMap<String, String>()

    fun exportBundle(
        context: Context,
        rootfsDir: File,
        gpuJson: String
    ): Result<File> = runCatching {
        val diagDir = File(context.filesDir, "diagnostics").apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val fileName = "pocketlx-diagnostics-$stamp.txt"
        val outFile = File(diagDir, fileName)

        val reportText = buildDiagnosticsReport(context, rootfsDir, gpuJson)
        outFile.writeText(reportText, Charsets.UTF_8)

        val mediaUri = copyToDownloadsMediaStore(context, fileName, reportText)
        if (mediaUri != null) {
            mediaStoreUris[outFile.absolutePath] = mediaUri
            exportedLocationLabels[outFile.absolutePath] = "Download/PocketLX/$fileName"
        } else {
            val extDir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
            if (extDir != null) {
                runCatching {
                    val sub = File(extDir, "PocketLX").apply { mkdirs() }
                    val extCopy = File(sub, fileName)
                    extCopy.writeText(reportText, Charsets.UTF_8)
                    exportedLocationLabels[outFile.absolutePath] = extCopy.absolutePath
                }.onFailure {
                    exportedLocationLabels[outFile.absolutePath] = outFile.absolutePath
                }
            } else {
                exportedLocationLabels[outFile.absolutePath] = outFile.absolutePath
            }
        }

        Log.i(TAG, "Diagnostics exported to ${outFile.absolutePath}")
        outFile
    }

    fun getRecentExitSummary(context: Context): RecentExitSummary {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return try {
                val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                val exits = am?.getHistoricalProcessExitReasons(context.packageName, 0, 5).orEmpty()
                val crash = exits.firstOrNull { isCrashExitReason(it.reason) }
                if (crash != null) {
                    val ts = SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date(crash.timestamp))
                    val reasonLabel = exitReasonLabelZh(crash.reason)
                    val desc = crash.description?.trim().orEmpty().ifEmpty { "status=${crash.status}" }
                    RecentExitSummary(
                        hasCrash = true,
                        badgeText = "检测到近期异常退出：$reasonLabel ($ts)",
                        detailText = "$reasonLabel · $desc"
                    )
                } else {
                    RecentExitSummary(
                        hasCrash = false,
                        badgeText = "运行状态正常 · 暂无近期崩溃",
                        detailText = if (exits.isEmpty()) "无历史退出记录" else "最近 ${exits.size} 次退出均为正常退出"
                    )
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Failed to query exit reasons: ${t.message}")
                RecentExitSummary(
                    hasCrash = false,
                    badgeText = "暂无异常退出记录",
                    detailText = ""
                )
            }
        }
        val sessionLog = File(context.filesDir, "rootfs_ubuntu/tmp/pocketlx_session.log")
        val hasErr = runCatching {
            if (!sessionLog.exists()) return@runCatching false
            val tail = readTail(sessionLog, MAX_BRIDGE_LOG_BYTES)
            tail.contains("ERROR", ignoreCase = true) ||
                tail.contains("SIGSEGV") ||
                tail.contains("SIGABRT") ||
                tail.contains("FATAL", ignoreCase = true)
        }.getOrDefault(false)
        return if (hasErr) {
            RecentExitSummary(
                hasCrash = true,
                badgeText = "会话日志中存在错误记录",
                detailText = "点击「查看与复制」或「分享诊断日志」排查"
            )
        } else {
            RecentExitSummary(
                hasCrash = false,
                badgeText = "暂无异常退出记录",
                detailText = ""
            )
        }
    }

    fun clearDiagnosticsAndTempLogs(context: Context, rootfsDir: File): Int {
        var cleared = 0
        val diagDir = File(context.filesDir, "diagnostics")
        if (diagDir.exists() && diagDir.isDirectory) {
            diagDir.listFiles()?.forEach { f ->
                if (f.isFile && f.delete()) {
                    mediaStoreUris.remove(f.absolutePath)
                    exportedLocationLabels.remove(f.absolutePath)
                    cleared++
                }
            }
        }
        val candidates = listOf(
            File(rootfsDir, "tmp/pocketlx_session.log"),
            File(context.filesDir, "rootfs_ubuntu/tmp/pocketlx_session.log")
        ).distinctBy { it.absolutePath }
        for (logFile in candidates) {
            if (logFile.exists() && logFile.isFile && logFile.length() > 0L) {
                runCatching {
                    logFile.writeText("", Charsets.UTF_8)
                    cleared++
                }
            }
        }
        return cleared
    }

    fun shareBundle(activity: Activity, file: File) {
        val providerUri = runCatching {
            FileProvider.getUriForFile(
                activity,
                "${activity.packageName}.fileprovider",
                file
            )
        }.getOrNull()
        val contentUri = providerUri ?: mediaStoreUris[file.absolutePath]
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "PocketLX Diagnostics (${file.name})")
            if (contentUri != null) {
                putExtra(Intent.EXTRA_STREAM, contentUri)
                clipData = ClipData.newRawUri(file.name, contentUri)
                putExtra(
                    Intent.EXTRA_TEXT,
                    "PocketLX 诊断日志 (${file.name})\n保存位置: ${getDisplayLocation(file)}"
                )
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } else {
                val text = runCatching {
                    file.readText(Charsets.UTF_8).take(MAX_SHARE_TEXT_CHARS)
                }.getOrDefault("PocketLX diagnostics file: ${file.absolutePath}")
                putExtra(Intent.EXTRA_TEXT, text)
            }
        }
        val chooser = Intent.createChooser(intent, "分享 PocketLX 诊断日志")
        activity.startActivity(chooser)
    }

    fun copyReportToClipboard(context: Context, file: File): Boolean {
        return try {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                ?: return false
            val text = file.readText(Charsets.UTF_8).take(MAX_SHARE_TEXT_CHARS)
            cm.setPrimaryClip(ClipData.newPlainText("PocketLX Diagnostics", text))
            true
        } catch (t: Throwable) {
            Log.w(TAG, "Clipboard copy failed: ${t.message}")
            false
        }
    }

    fun openGitHubIssue(context: Context) {
        val intent = Intent(Intent.ACTION_VIEW, GITHUB_NEW_ISSUE_URL.toUri()).apply {
            if (context !is Activity) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
        context.startActivity(intent)
    }

    fun getDisplayLocation(file: File): String =
        exportedLocationLabels[file.absolutePath] ?: file.absolutePath

    internal fun buildDiagnosticsReport(
        context: Context,
        rootfsDir: File,
        gpuJson: String
    ): String {
        val sb = StringBuilder()
        val nowIso = SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US).format(Date())
        val pkgInfo = runCatching {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, 0)
        }.getOrNull()

        val socModel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Build.SOC_MODEL.takeIf { it.isNotBlank() && it != Build.UNKNOWN } ?: Build.HARDWARE
        } else {
            Build.HARDWARE
        }
        val pageSize = runCatching { Os.sysconf(OsConstants._SC_PAGESIZE) }.getOrDefault(-1L)
        val totalRam = runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val mi = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(mi)
            mi.totalMem
        }.getOrDefault(-1L)
        val availStorage = runCatching {
            StatFs(context.filesDir.path).availableBytes
        }.getOrDefault(-1L)

        sb.appendLine("=== PocketLX Diagnostics Report ===")
        sb.appendLine("Timestamp: $nowIso")
        sb.appendLine("App: ${context.packageName} v${pkgInfo?.versionName ?: "unknown"}")
        sb.appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE})")
        sb.appendLine("SoC / Hardware: $socModel / ${Build.HARDWARE} / ${Build.BOARD}")
        sb.appendLine("Android: ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
        sb.appendLine("ABIs: ${Build.SUPPORTED_ABIS.joinToString(", ")}")
        sb.appendLine("Page Size: $pageSize bytes")
        sb.appendLine("Total RAM: ${if (totalRam > 0) ReadinessChecker.formatBytes(totalRam) else "unknown"}")
        sb.appendLine("Free Internal Storage (filesDir): ${if (availStorage >= 0) ReadinessChecker.formatBytes(availStorage) else "unknown"}")
        sb.appendLine()

        val parsedGpu = GpuDiagnostics.parse(gpuJson)
        sb.appendLine("=== GPU Diagnostics ===")
        sb.appendLine("Summary: ${parsedGpu.toSummary()}")
        sb.appendLine("Raw JSON: ${gpuJson.ifBlank { "<empty>" }}")
        sb.appendLine()

        sb.appendLine("=== PocketLX Settings ===")
        sb.appendLine("gpuMode: ${PocketLxSettings.getGpuRenderMode(context).id}")
        sb.appendLine("uiScaleMode: ${PocketLxSettings.getUiScaleMode(context).id}")
        sb.appendLine("verboseSessionLog: ${PocketLxSettings.isVerboseSessionLogEnabled(context)}")
        sb.appendLine("rootAccessGranted: ${PocketLxSettings.isRootAccessGranted(context)}")
        sb.appendLine("defaultEngine: ${PocketLxSettings.getDefaultContainerEngine(context).id}")
        sb.appendLine("selectedDesktop: ${OnboardingPrefs.getSelectedDesktop(context).id}")
        sb.appendLine("imageMirror: ${OnboardingPrefs.getSelectedImageMirrorId(context)}")
        sb.appendLine("aptMirror: ${OnboardingPrefs.getSelectedAptMirrorId(context)}")
        sb.appendLine()

        sb.appendLine("=== Recent Process Exit Reasons ===")
        appendRecentExitReasons(sb, context)
        sb.appendLine()

        sb.appendLine("=== Rootfs & Runtime Sockets ===")
        appendRootfsSummary(sb, "Target Rootfs", rootfsDir)
        val containerStore = ContainerStore(context)
        val containers = runCatching { containerStore.listContainers() }.getOrDefault(emptyList())
        if (containers.isNotEmpty()) {
            sb.appendLine("Isolated Containers (${containers.size}):")
            for (c in containers) {
                val cRootfs = containerStore.rootfsDir(c.id)
                appendRootfsSummary(
                    sb,
                    "Container ${c.id} (${c.name} / ${c.distro.id} / ${c.desktop.id} / engine=${c.engine.id} / gpu=${c.gpuMode.id} / scale=${c.uiScaleMode.id})",
                    cRootfs
                )
            }
        }
        val alpineDir = File(context.filesDir, "rootfs")
        val ubuntuDir = File(context.filesDir, "rootfs_ubuntu")
        if (alpineDir.exists() && alpineDir.absolutePath != rootfsDir.absolutePath) {
            appendRootfsSummary(sb, "Legacy Alpine Rootfs", alpineDir)
        }
        if (ubuntuDir.exists() && ubuntuDir.absolutePath != rootfsDir.absolutePath) {
            appendRootfsSummary(sb, "Legacy Ubuntu Rootfs", ubuntuDir)
        }
        sb.appendLine()

        val sessionLog = File(rootfsDir, "tmp/pocketlx_session.log")
        val ubuntuSessionLog = File(ubuntuDir, "tmp/pocketlx_session.log")
        val activeSessionLog = when {
            sessionLog.exists() && sessionLog.isFile -> sessionLog
            ubuntuSessionLog.exists() && ubuntuSessionLog.isFile -> ubuntuSessionLog
            else -> null
        }
        sb.appendLine("=== Session Log (/tmp/pocketlx_session.log) ===")
        if (activeSessionLog != null) {
            sb.appendLine("Path: ${activeSessionLog.absolutePath} (${activeSessionLog.length()} bytes)")
            sb.appendLine(readTail(activeSessionLog, MAX_SESSION_LOG_BYTES))
        } else {
            sb.appendLine("<not present>")
        }
        sb.appendLine()

        val logRootDir = if (rootfsDir.exists()) rootfsDir else ubuntuDir
        appendOptionalBridgeLog(sb, "IME Bridge Log (/tmp/pocketlx-ime-bridge.log)", File(logRootDir, "tmp/pocketlx-ime-bridge.log"))
        appendOptionalBridgeLog(sb, "Clipboard Bridge Log (/tmp/pocketlx-clip-bridge.log)", File(logRootDir, "tmp/pocketlx-clip-bridge.log"))
        appendOptionalBridgeLog(sb, "XRender Compositor Log (/tmp/pocketlx-xcomp.log)", File(logRootDir, "tmp/pocketlx-xcomp.log"))
        appendOptionalBridgeLog(sb, "VS Code Launch Log (/tmp/pocketlx_vscode.log)", File(logRootDir, "tmp/pocketlx_vscode.log"))
        appendOptionalBridgeLog(sb, "Linux QQ Launch Log (/tmp/pocketlx_qq.log)", File(logRootDir, "tmp/pocketlx_qq.log"))
        appendOptionalBridgeLog(sb, "WeChat Launch Log (/tmp/pocketlx_wechat.log)", File(logRootDir, "tmp/pocketlx_wechat.log"))

        sb.appendLine("=== Logcat (PocketLX*) ===")
        sb.appendLine(captureLogcat())
        return sb.toString()
    }

    private fun appendOptionalBridgeLog(sb: StringBuilder, title: String, logFile: File) {
        if (!logFile.exists() || !logFile.isFile || logFile.length() == 0L) return
        sb.appendLine("=== $title ===")
        sb.appendLine("Path: ${logFile.absolutePath} (${logFile.length()} bytes)")
        sb.appendLine(readTail(logFile, MAX_BRIDGE_LOG_BYTES))
        sb.appendLine()
    }

    private fun appendRecentExitReasons(sb: StringBuilder, context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            sb.appendLine("<requires Android 11+ (API 30); current SDK ${Build.VERSION.SDK_INT}>")
            return
        }
        try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val exits = am?.getHistoricalProcessExitReasons(context.packageName, 0, 5).orEmpty()
            if (exits.isEmpty()) {
                sb.appendLine("<none>")
                return
            }
            var dumpedTrace = false
            for (info in exits) {
                val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US).format(Date(info.timestamp))
                sb.appendLine(
                    "- [$ts] reason=${exitReasonNameEn(info.reason)} (${info.reason}) " +
                        "status=${info.status} pid=${info.pid} proc=${info.processName} " +
                        "pss=${info.pss}KB rss=${info.rss}KB desc=${info.description ?: ""}"
                )
                if (!dumpedTrace && isCrashExitReason(info.reason)) {
                    val trace = runCatching {
                        info.traceInputStream?.use { ins ->
                            val buf = ByteArray(MAX_EXIT_TRACE_BYTES)
                            val n = ins.read(buf)
                            if (n > 0) String(buf, 0, n, Charsets.UTF_8) else ""
                        }.orEmpty()
                    }.getOrDefault("")
                    if (trace.isNotBlank()) {
                        dumpedTrace = true
                        sb.appendLine("  --- Exit Trace (up to ${MAX_EXIT_TRACE_BYTES}B) ---")
                        sb.appendLine(trace)
                        sb.appendLine("  --- End Exit Trace ---")
                    }
                }
            }
        } catch (t: Throwable) {
            sb.appendLine("<unavailable: ${t.message}>")
        }
    }

    private fun isCrashExitReason(reason: Int): Boolean {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && (
            reason == ApplicationExitInfo.REASON_CRASH ||
                reason == ApplicationExitInfo.REASON_CRASH_NATIVE ||
                reason == ApplicationExitInfo.REASON_ANR ||
                reason == ApplicationExitInfo.REASON_LOW_MEMORY ||
                reason == ApplicationExitInfo.REASON_SIGNALED
            )
    }

    private fun exitReasonLabelZh(reason: Int): String = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && reason == ApplicationExitInfo.REASON_CRASH_NATIVE -> "原生崩溃"
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && reason == ApplicationExitInfo.REASON_CRASH -> "应用崩溃"
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && reason == ApplicationExitInfo.REASON_ANR -> "无响应 (ANR)"
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && reason == ApplicationExitInfo.REASON_LOW_MEMORY -> "内存不足"
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && reason == ApplicationExitInfo.REASON_SIGNALED -> "信号终止"
        else -> "异常退出"
    }

    private fun exitReasonNameEn(reason: Int): String = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && reason == ApplicationExitInfo.REASON_EXIT_SELF -> "EXIT_SELF"
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && reason == ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED"
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && reason == ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && reason == ApplicationExitInfo.REASON_CRASH -> "CRASH"
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && reason == ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && reason == ApplicationExitInfo.REASON_ANR -> "ANR"
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && reason == ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED"
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && reason == ApplicationExitInfo.REASON_USER_STOPPED -> "USER_STOPPED"
        else -> "OTHER($reason)"
    }

    private fun appendRootfsSummary(sb: StringBuilder, label: String, dir: File) {
        sb.appendLine("$label: ${dir.absolutePath} (exists=${dir.exists()})")
        if (!dir.exists()) return
        val waylandSocket = File(dir, "tmp/wayland-0")
        val gpuSocket = File(dir, "tmp/.pocketlx_gpu")
        val imeSocket = File(dir, "tmp/.pocketlx_ime")
        val readyFile = File(dir, ".pocketlx_ready")
        sb.appendLine("  - /tmp/wayland-0 exists=${waylandSocket.exists()}")
        sb.appendLine("  - /tmp/.pocketlx_gpu exists=${gpuSocket.exists()}")
        sb.appendLine("  - /tmp/.pocketlx_ime exists=${imeSocket.exists()}")
        if (readyFile.exists() && readyFile.isFile) {
            val readyContent = runCatching { readyFile.readText(Charsets.UTF_8).trim() }.getOrDefault("")
            sb.appendLine("  - .pocketlx_ready: $readyContent")
        } else {
            sb.appendLine("  - .pocketlx_ready: <missing>")
        }
    }

    private fun readTail(file: File, maxBytes: Int): String {
        return runCatching {
            val len = file.length()
            if (len <= maxBytes) {
                file.readText(Charsets.UTF_8)
            } else {
                val bytes = ByteArray(maxBytes)
                file.inputStream().use { fis ->
                    fis.skip(len - maxBytes)
                    val read = fis.read(bytes)
                    if (read > 0) String(bytes, 0, read, Charsets.UTF_8) else ""
                }
            }
        }.getOrElse { "Error reading log: ${it.message}" }
    }

    private fun captureLogcat(): String {
        return try {
            val proc = ProcessBuilder(
                "logcat",
                "-d",
                "-t",
                "500",
                "-s",
                "PocketLX",
                "PocketLX_JNI",
                "PocketLX_Display",
                "PocketLX_GPU"
            )
                .redirectErrorStream(true)
                .start()

            val finished = proc.waitFor(4, TimeUnit.SECONDS)
            val output = proc.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            if (!finished) {
                proc.destroyForcibly()
                output + "\n[logcat timed out after 4s]"
            } else {
                output.ifBlank { "<no matching logcat lines>" }
            }
        } catch (t: Throwable) {
            "<logcat unavailable: ${t.message}>"
        }
    }

    private fun copyToDownloadsMediaStore(
        context: Context,
        fileName: String,
        content: String
    ): android.net.Uri? {
        return try {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/PocketLX")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
            resolver.openOutputStream(uri)?.use { out ->
                out.write(content.toByteArray(Charsets.UTF_8))
                out.flush()
            } ?: run {
                resolver.delete(uri, null, null)
                return null
            }
            val publish = ContentValues().apply {
                put(MediaStore.Downloads.IS_PENDING, 0)
            }
            resolver.update(uri, publish, null, null)
            uri
        } catch (t: Throwable) {
            Log.w(TAG, "MediaStore download export failed: ${t.message}")
            null
        }
    }
}
