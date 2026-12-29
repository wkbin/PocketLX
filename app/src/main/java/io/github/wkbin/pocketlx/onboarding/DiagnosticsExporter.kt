package io.github.wkbin.pocketlx.onboarding

import android.app.Activity
import android.app.ActivityManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import androidx.core.net.toUri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.MediaStore
import android.system.Os
import android.system.OsConstants
import android.util.Log
import io.github.wkbin.pocketlx.display.GpuDiagnostics
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

object DiagnosticsExporter {

    private const val TAG = "PocketLX"
    const val GITHUB_NEW_ISSUE_URL = "https://github.com/wkbin/PocketLX/issues/new"
    private const val MAX_SESSION_LOG_BYTES = 24 * 1024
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

    fun shareBundle(activity: Activity, file: File) {
        val contentUri = mediaStoreUris[file.absolutePath]
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "PocketLX Diagnostics (${file.name})")
            if (contentUri != null) {
                putExtra(Intent.EXTRA_STREAM, contentUri)
                putExtra(
                    Intent.EXTRA_TEXT,
                    "PocketLX diagnostics report attached (${file.name}).\n" +
                        "Saved to: ${getDisplayLocation(file)}"
                )
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } else {
                val text = runCatching {
                    file.readText(Charsets.UTF_8).take(MAX_SHARE_TEXT_CHARS)
                }.getOrDefault("PocketLX diagnostics file: ${file.absolutePath}")
                putExtra(Intent.EXTRA_TEXT, text)
            }
        }
        val chooser = Intent.createChooser(intent, "Share PocketLX Diagnostics")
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

        sb.appendLine("=== Rootfs & Runtime Sockets ===")
        appendRootfsSummary(sb, "Target Rootfs", rootfsDir)
        val alpineDir = File(context.filesDir, "rootfs")
        val ubuntuDir = File(context.filesDir, "rootfs_ubuntu")
        if (alpineDir.absolutePath != rootfsDir.absolutePath) {
            appendRootfsSummary(sb, "Alpine Rootfs", alpineDir)
        }
        if (ubuntuDir.absolutePath != rootfsDir.absolutePath) {
            appendRootfsSummary(sb, "Ubuntu Rootfs", ubuntuDir)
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

        sb.appendLine("=== Logcat (PocketLX*) ===")
        sb.appendLine(captureLogcat())
        return sb.toString()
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
