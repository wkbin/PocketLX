package io.github.wkbin.pocketlx.rootfs

import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Callable
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

enum class MirrorRegion {
    CHINA,
    GLOBAL,
    CUSTOM
}

data class MirrorPreset(
    val id: String,
    val name: String,
    val region: MirrorRegion,
    val baseUrl: String
)

data class AptMirrorPreset(
    val id: String,
    val name: String,
    val uri: String,
    val isChinaMirror: Boolean
)

data class MirrorProbeResult(
    val preset: MirrorPreset,
    val latencyMs: Long,
    val reachable: Boolean,
    val httpCode: Int = -1,
    val error: String? = null
)

object MirrorConfig {
    const val GITHUB_RELEASE_TAG = "golden-latest"
    const val UBUNTU_ARCHIVE_FILENAME = "ubuntu-24.04-xfce-arm64.tar.zst"
    const val UBUNTU_SHA256_FILENAME = "ubuntu-24.04-xfce-arm64.tar.zst.sha256"
    const val UBUNTU_MANIFEST_FILENAME = "manifest.json"

    const val GITHUB_RELEASE_BASE_URL =
        "https://github.com/wkbin/PocketLX/releases/download/$GITHUB_RELEASE_TAG"

    val PRESET_GH_PROXY = MirrorPreset(
        id = "gh-proxy",
        name = "China Accelerated (gh-proxy.com)",
        region = MirrorRegion.CHINA,
        baseUrl = "https://gh-proxy.com/$GITHUB_RELEASE_BASE_URL"
    )

    val PRESET_GHFAST = MirrorPreset(
        id = "ghfast",
        name = "China Accelerated (ghfast.top)",
        region = MirrorRegion.CHINA,
        baseUrl = "https://ghfast.top/$GITHUB_RELEASE_BASE_URL"
    )

    val PRESET_GITHUB_DIRECT = MirrorPreset(
        id = "github-direct",
        name = "Global Direct (GitHub Releases)",
        region = MirrorRegion.GLOBAL,
        baseUrl = GITHUB_RELEASE_BASE_URL
    )

    val DEFAULT_DOWNLOAD_MIRRORS: List<MirrorPreset> = listOf(
        PRESET_GH_PROXY,
        PRESET_GHFAST,
        PRESET_GITHUB_DIRECT
    )

    val APT_TUNA = AptMirrorPreset(
        id = "tuna",
        name = "Tsinghua TUNA (China)",
        uri = "https://mirrors.tuna.tsinghua.edu.cn/ubuntu-ports",
        isChinaMirror = true
    )

    val APT_USTC = AptMirrorPreset(
        id = "ustc",
        name = "USTC (China)",
        uri = "https://mirrors.ustc.edu.cn/ubuntu-ports",
        isChinaMirror = true
    )

    val APT_ALIYUN = AptMirrorPreset(
        id = "aliyun",
        name = "Aliyun (China)",
        uri = "https://mirrors.aliyun.com/ubuntu-ports",
        isChinaMirror = true
    )

    val APT_OFFICIAL = AptMirrorPreset(
        id = "official",
        name = "Ubuntu Ports Official (Global)",
        uri = "http://ports.ubuntu.com/ubuntu-ports",
        isChinaMirror = false
    )

    val DEFAULT_APT_MIRRORS: List<AptMirrorPreset> = listOf(
        APT_TUNA,
        APT_USTC,
        APT_ALIYUN,
        APT_OFFICIAL
    )

    val DEFAULT_APT_MIRROR: AptMirrorPreset = APT_OFFICIAL

    fun customMirror(urlOrBase: String): MirrorPreset {
        return MirrorPreset(
            id = "custom",
            name = "Custom Mirror",
            region = MirrorRegion.CUSTOM,
            baseUrl = urlOrBase.trim()
        )
    }

    fun buildArchiveUrl(preset: MirrorPreset): String = buildArchiveUrl(preset.baseUrl)

    fun buildArchiveUrl(baseOrFullUrl: String): String {
        val trimmed = baseOrFullUrl.trim().trimEnd('/')
        if (trimmed.isEmpty()) return ""
        if (trimmed.endsWith(".tar.zst", ignoreCase = true)) {
            return trimmed
        }
        return "$trimmed/$UBUNTU_ARCHIVE_FILENAME"
    }

    fun buildSha256Url(preset: MirrorPreset): String = buildSha256Url(preset.baseUrl)

    fun buildSha256Url(baseOrFullUrl: String): String {
        val trimmed = baseOrFullUrl.trim().trimEnd('/')
        if (trimmed.isEmpty()) return ""
        if (trimmed.endsWith(".sha256", ignoreCase = true)) {
            return trimmed
        }
        if (trimmed.endsWith(".tar.zst", ignoreCase = true)) {
            return "$trimmed.sha256"
        }
        return "$trimmed/$UBUNTU_SHA256_FILENAME"
    }

    fun buildManifestUrl(baseOrFullUrl: String): String {
        val trimmed = baseOrFullUrl.trim().trimEnd('/')
        if (trimmed.isEmpty()) return ""
        if (trimmed.endsWith(".tar.zst", ignoreCase = true)) {
            val slash = trimmed.lastIndexOf('/')
            val parent = if (slash > 0) trimmed.substring(0, slash) else trimmed
            return "$parent/$UBUNTU_MANIFEST_FILENAME"
        }
        return "$trimmed/$UBUNTU_MANIFEST_FILENAME"
    }

    fun probeMirrors(
        presets: List<MirrorPreset> = DEFAULT_DOWNLOAD_MIRRORS,
        timeoutMs: Int = 5_000,
        probeTarget: (MirrorPreset) -> String = { buildSha256Url(it) }
    ): List<MirrorProbeResult> {
        if (presets.isEmpty()) return emptyList()
        val pool = Executors.newFixedThreadPool(presets.size.coerceIn(1, 4))
        return try {
            val tasks = presets.map { preset ->
                Callable {
                    probeSingleMirror(preset, probeTarget(preset), timeoutMs)
                }
            }
            val futures = try {
                pool.invokeAll(tasks, (timeoutMs + 2_000L), TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                pool.shutdownNow()
                return emptyList()
            }
            futures.mapIndexed { idx, future ->
                val preset = presets[idx]
                try {
                    if (future.isCancelled) {
                        MirrorProbeResult(preset, Long.MAX_VALUE, false, error = "Timed out")
                    } else {
                        future.get()
                    }
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    pool.shutdownNow()
                    return emptyList()
                } catch (_: CancellationException) {
                    MirrorProbeResult(preset, Long.MAX_VALUE, false, error = "Cancelled")
                } catch (e: ExecutionException) {
                    val cause = e.cause
                    MirrorProbeResult(
                        preset,
                        Long.MAX_VALUE,
                        false,
                        error = cause?.message ?: e.message ?: "Probe failed"
                    )
                } catch (t: Throwable) {
                    MirrorProbeResult(preset, Long.MAX_VALUE, false, error = t.message ?: "Probe failed")
                }
            }.sortedWith(
                compareBy<MirrorProbeResult> { !it.reachable }.thenBy { it.latencyMs }
            )
        } finally {
            pool.shutdownNow()
        }
    }

    private fun probeSingleMirror(preset: MirrorPreset, urlStr: String, timeoutMs: Int): MirrorProbeResult {
        if (urlStr.isBlank()) {
            return MirrorProbeResult(preset, Long.MAX_VALUE, false, error = "Empty URL")
        }
        var conn: HttpURLConnection? = null
        val t0 = System.nanoTime()
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "HEAD"
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "PocketLX/0.2")
            }
            val code = conn.responseCode
            val elapsedMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
            val ok = code in 200..399
            MirrorProbeResult(
                preset = preset,
                latencyMs = if (ok) elapsedMs else Long.MAX_VALUE,
                reachable = ok,
                httpCode = code,
                error = if (ok) null else "HTTP $code"
            )
        } catch (t: Throwable) {
            MirrorProbeResult(
                preset = preset,
                latencyMs = Long.MAX_VALUE,
                reachable = false,
                error = t.message ?: t.javaClass.simpleName
            )
        } finally {
            conn?.disconnect()
        }
    }
}
