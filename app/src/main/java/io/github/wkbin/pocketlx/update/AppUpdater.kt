package io.github.wkbin.pocketlx.update

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import io.github.wkbin.pocketlx.rootfs.RootfsManifest
import java.io.File
import java.io.FileOutputStream
import java.io.InterruptedIOException
import java.net.HttpURLConnection
import java.net.URL

object AppUpdater {

    fun downloadReleaseApk(
        context: Context,
        release: ReleaseInfo,
        preferredMirrorId: String,
        isCancelled: () -> Boolean,
        onProgress: (downloaded: Long, total: Long, bytesPerSecond: Long) -> Unit
    ): File {
        val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
        // Clean stale APKs from older updates
        updatesDir.listFiles()?.forEach { f ->
            if (f.isFile && f.name != release.apkName && f.name != "${release.apkName}.part") {
                runCatching { f.delete() }
            }
        }
        val dest = File(updatesDir, release.apkName)
        val part = File(updatesDir, "${release.apkName}.part")

        val expectedSha256 = release.sha256Url?.let { fetchExpectedSha256(it, release.apkName, preferredMirrorId) }
        if (dest.exists() && dest.length() > 100_000L) {
            if (!expectedSha256.isNullOrBlank() && RootfsManifest.verifySha256(dest, expectedSha256)) {
                onProgress(dest.length(), dest.length(), 0L)
                return dest
            }
            if (expectedSha256.isNullOrBlank() && release.apkSizeBytes > 0L && dest.length() == release.apkSizeBytes) {
                onProgress(dest.length(), dest.length(), 0L)
                return dest
            }
        }

        val candidates = AppUpdateChecker.buildDownloadCandidates(release.apkUrl, preferredMirrorId)
        var lastError: Throwable? = null

        for (urlStr in candidates) {
            if (isCancelled()) throw InterruptedIOException("已取消下载")
            var conn: HttpURLConnection? = null
            try {
                if (part.exists()) part.delete()
                conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 15_000
                    readTimeout = 30_000
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", "PocketLX-Updater/1.0")
                }
                val code = conn.responseCode
                if (code !in 200..299) {
                    throw IllegalStateException("HTTP $code")
                }
                val total = conn.contentLengthLong.takeIf { it > 0L } ?: release.apkSizeBytes
                var downloaded = 0L
                val t0 = System.nanoTime()
                var lastReportNs = t0

                conn.inputStream.use { input ->
                    FileOutputStream(part).use { output ->
                        val buf = ByteArray(32 * 1024)
                        while (true) {
                            if (isCancelled()) throw InterruptedIOException("已取消下载")
                            val n = input.read(buf)
                            if (n <= 0) break
                            output.write(buf, 0, n)
                            downloaded += n
                            val now = System.nanoTime()
                            if (now - lastReportNs >= 150_000_000L || (total > 0L && downloaded >= total)) {
                                lastReportNs = now
                                val elapsedNs = (now - t0).coerceAtLeast(1L)
                                val bps = (downloaded * 1_000_000_000L) / elapsedNs
                                onProgress(downloaded, total, bps)
                            }
                        }
                    }
                }

                if (!expectedSha256.isNullOrBlank()) {
                    val actual = RootfsManifest.computeSha256(part)
                    if (!actual.equals(expectedSha256, ignoreCase = true)) {
                        part.delete()
                        throw IllegalStateException("安装包 SHA-256 校验失败")
                    }
                }

                if (dest.exists()) dest.delete()
                if (!part.renameTo(dest)) {
                    throw IllegalStateException("无法写入更新文件")
                }
                return dest
            } catch (ie: InterruptedIOException) {
                part.delete()
                throw ie
            } catch (t: Throwable) {
                lastError = t
                part.delete()
            } finally {
                conn?.disconnect()
            }
        }
        throw IllegalStateException("下载更新失败：${lastError?.message ?: "网络不可用"}")
    }

    private fun fetchExpectedSha256(shaUrl: String, apkName: String, preferredMirrorId: String): String? {
        val candidates = AppUpdateChecker.buildDownloadCandidates(shaUrl, preferredMirrorId)
        for (urlStr in candidates) {
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 8_000
                    readTimeout = 10_000
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", "PocketLX-Updater/1.0")
                }
                if (conn.responseCode in 200..299) {
                    val text = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    return RootfsManifest.parseSha256Manifest(text, apkName)
                }
            } catch (_: Throwable) {
            } finally {
                conn?.disconnect()
            }
        }
        return null
    }

    fun createInstallIntent(context: Context, apkFile: File): Intent {
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile
        )
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }
}
