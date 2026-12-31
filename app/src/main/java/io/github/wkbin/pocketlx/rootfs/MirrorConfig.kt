package io.github.wkbin.pocketlx.rootfs

import android.content.Context
import android.os.Build
import io.github.wkbin.pocketlx.settings.PocketLxSettings
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Callable
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

enum class GuestArch(
    val debianArch: String,
    val alpineArch: String,
    val ldLinuxPath: String,
    val ldMuslPath: String,
    val vkIcdFilename: String
) {
    ARM64(
        debianArch = "arm64",
        alpineArch = "aarch64",
        ldLinuxPath = "lib/ld-linux-aarch64.so.1",
        ldMuslPath = "lib/ld-musl-aarch64.so.1",
        vkIcdFilename = "pocketlx_icd.aarch64.json"
    ),
    AMD64(
        debianArch = "amd64",
        alpineArch = "x86_64",
        ldLinuxPath = "lib64/ld-linux-x86-64.so.2",
        ldMuslPath = "lib/ld-musl-x86_64.so.1",
        vkIcdFilename = "pocketlx_icd.x86_64.json"
    );

    companion object {
        fun fromHostAbis(abis: Array<String>? = safeHostAbis()): GuestArch {
            if (abis != null) {
                for (abi in abis) {
                    when (abi.trim()) {
                        "x86_64" -> return AMD64
                        "arm64-v8a" -> return ARM64
                    }
                }
            }
            return ARM64
        }

        fun host(): GuestArch = fromHostAbis(safeHostAbis())

        private fun safeHostAbis(): Array<String>? {
            return try {
                Build.SUPPORTED_ABIS
            } catch (_: Throwable) {
                null
            }
        }
    }
}

enum class DesktopEnvironment(
    val id: String,
    val archiveSlug: String,
    val displayName: String,
    val shortName: String,
    val minFreeBytes: Long,
    val downloadMinFreeBytes: Long
) {
    XFCE(
        id = "xfce",
        archiveSlug = "xfce",
        displayName = "XFCE 桌面（推荐 · 轻量流畅）",
        shortName = "XFCE",
        minFreeBytes = 3_500_000_000L,
        downloadMinFreeBytes = 4_100_000_000L
    ),
    KDE(
        id = "kde",
        archiveSlug = "kde",
        displayName = "KDE Plasma（现代类 Windows）",
        shortName = "KDE Plasma",
        minFreeBytes = 5_000_000_000L,
        downloadMinFreeBytes = 6_200_000_000L
    ),
    DDE(
        id = "dde",
        archiveSlug = "dde",
        displayName = "Deepin DDE 桌面（官方）",
        shortName = "DDE",
        minFreeBytes = 8_000_000_000L,
        downloadMinFreeBytes = 10_000_000_000L
    ),
    NONE(
        id = "none",
        archiveSlug = "cli",
        displayName = "仅终端（无桌面）",
        shortName = "仅终端",
        minFreeBytes = 128_000_000L,
        downloadMinFreeBytes = 160_000_000L
    );

    fun localizedShortName(context: Context): String = when (this) {
        NONE -> if (PocketLxSettings.isChineseLocale(context)) "仅终端" else "CLI Only"
        KDE, XFCE, DDE -> shortName
    }

    companion object {
        fun fromId(id: String?): DesktopEnvironment {
            return when (id?.trim()?.lowercase()) {
                "kde", "plasma", "kde-plasma" -> KDE
                "dde", "deepin", "deepin-dde" -> DDE
                "xfce", "xfce4" -> XFCE
                "none", "cli", "terminal" -> NONE
                else -> XFCE
            }
        }
    }
}

enum class MirrorRegion {
    CHINA,
    GLOBAL,
    CUSTOM
}

data class MirrorPreset(
    val id: String,
    val name: String,
    val region: MirrorRegion,
    val baseUrl: String,
    val displayNameZh: String = name
) {
    fun localizedName(context: Context): String =
        if (PocketLxSettings.isChineseLocale(context)) displayNameZh else name
}

data class AptMirrorPreset(
    val id: String,
    val name: String,
    val uri: String,
    val isChinaMirror: Boolean,
    val amd64Uri: String = deriveAmd64Uri(uri),
    val displayNameZh: String = name
) {
    fun localizedName(context: Context): String =
        if (PocketLxSettings.isChineseLocale(context)) displayNameZh else name

    fun uriFor(arch: GuestArch = GuestArch.host()): String = when (arch) {
        GuestArch.ARM64 -> uri
        GuestArch.AMD64 -> amd64Uri
    }

    fun debianUri(): String = when (id) {
        "tuna" -> "https://mirrors.tuna.tsinghua.edu.cn/debian"
        "ustc" -> "https://mirrors.ustc.edu.cn/debian"
        "aliyun" -> "https://mirrors.aliyun.com/debian"
        else -> "https://deb.debian.org/debian"
    }

    fun debianSecurityUri(): String = when (id) {
        "tuna" -> "https://mirrors.tuna.tsinghua.edu.cn/debian-security"
        "ustc" -> "https://mirrors.ustc.edu.cn/debian-security"
        "aliyun" -> "https://mirrors.aliyun.com/debian-security"
        else -> "https://deb.debian.org/debian-security"
    }

    // Deepin 25/27 crimson official repository (China CDN); shared by all mirror presets.
    fun deepinUri(): String = "https://community-packages.deepin.com/deepin/beige/"

    fun archMirrorUrl(arch: GuestArch = GuestArch.host()): String = when (arch) {
        GuestArch.ARM64 -> when (id) {
            "tuna" -> "https://mirrors.tuna.tsinghua.edu.cn/archlinuxarm/\$arch/\$repo"
            "ustc" -> "https://mirrors.ustc.edu.cn/archlinuxarm/\$arch/\$repo"
            "aliyun" -> "https://mirrors.aliyun.com/archlinuxarm/\$arch/\$repo"
            else -> "http://mirror.archlinuxarm.org/\$arch/\$repo"
        }
        GuestArch.AMD64 -> when (id) {
            "tuna" -> "https://mirrors.tuna.tsinghua.edu.cn/archlinux/\$repo/os/\$arch"
            "ustc" -> "https://mirrors.ustc.edu.cn/archlinux/\$repo/os/\$arch"
            "aliyun" -> "https://mirrors.aliyun.com/archlinux/\$repo/os/\$arch"
            else -> "https://geo.mirror.pkgbuild.com/\$repo/os/\$arch"
        }
    }

    fun archBootstrapUrl(arch: GuestArch = GuestArch.host()): String = when (arch) {
        GuestArch.ARM64 -> when (id) {
            "tuna" -> "https://mirrors.tuna.tsinghua.edu.cn/archlinuxarm/os/ArchLinuxARM-aarch64-latest.tar.gz"
            "ustc" -> "https://mirrors.ustc.edu.cn/archlinuxarm/os/ArchLinuxARM-aarch64-latest.tar.gz"
            "aliyun" -> "https://mirrors.aliyun.com/archlinuxarm/os/ArchLinuxARM-aarch64-latest.tar.gz"
            else -> "http://os.archlinuxarm.org/os/ArchLinuxARM-aarch64-latest.tar.gz"
        }
        GuestArch.AMD64 -> when (id) {
            "tuna" -> "https://mirrors.tuna.tsinghua.edu.cn/archlinux/iso/latest/archlinux-bootstrap-x86_64.tar.zst"
            "ustc" -> "https://mirrors.ustc.edu.cn/archlinux/iso/latest/archlinux-bootstrap-x86_64.tar.zst"
            "aliyun" -> "https://mirrors.aliyun.com/archlinux/iso/latest/archlinux-bootstrap-x86_64.tar.zst"
            else -> "https://geo.mirror.pkgbuild.com/iso/latest/archlinux-bootstrap-x86_64.tar.zst"
        }
    }

    companion object {
        private fun deriveAmd64Uri(arm64Uri: String): String {
            return arm64Uri
                .replace("://ports.ubuntu.com/ubuntu-ports", "://archive.ubuntu.com/ubuntu")
                .replace("/ubuntu-ports", "/ubuntu")
        }
    }
}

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
    const val UBUNTU_MANIFEST_FILENAME = "ubuntu-24.04-xfce-arm64.manifest.json"
    const val DEEPIN_VERSION = "27.0.0"

    fun archiveFilename(
        arch: GuestArch = GuestArch.host(),
        desktop: DesktopEnvironment = DesktopEnvironment.XFCE
    ): String = "ubuntu-24.04-${desktop.archiveSlug}-${arch.debianArch}.tar.zst"

    fun sha256Filename(
        arch: GuestArch = GuestArch.host(),
        desktop: DesktopEnvironment = DesktopEnvironment.XFCE
    ): String = "${archiveFilename(arch, desktop)}.sha256"

    fun manifestFilename(
        arch: GuestArch = GuestArch.host(),
        desktop: DesktopEnvironment = DesktopEnvironment.XFCE
    ): String = "ubuntu-24.04-${desktop.archiveSlug}-${arch.debianArch}.manifest.json"

    fun debianArchiveFilename(
        arch: GuestArch = GuestArch.host(),
        desktop: DesktopEnvironment = DesktopEnvironment.XFCE
    ): String = "debian-12-${desktop.archiveSlug}-${arch.debianArch}.tar.zst"

    fun debianSha256Filename(
        arch: GuestArch = GuestArch.host(),
        desktop: DesktopEnvironment = DesktopEnvironment.XFCE
    ): String = "${debianArchiveFilename(arch, desktop)}.sha256"

    fun debianManifestFilename(
        arch: GuestArch = GuestArch.host(),
        desktop: DesktopEnvironment = DesktopEnvironment.XFCE
    ): String = "debian-12-${desktop.archiveSlug}-${arch.debianArch}.manifest.json"

    fun deepinArchiveFilename(
        arch: GuestArch = GuestArch.host(),
        desktop: DesktopEnvironment = DesktopEnvironment.DDE
    ): String = "deepin-$DEEPIN_VERSION-${desktop.archiveSlug}-${arch.debianArch}.tar.zst"

    fun deepinSha256Filename(
        arch: GuestArch = GuestArch.host(),
        desktop: DesktopEnvironment = DesktopEnvironment.DDE
    ): String = "${deepinArchiveFilename(arch, desktop)}.sha256"

    fun deepinManifestFilename(
        arch: GuestArch = GuestArch.host(),
        desktop: DesktopEnvironment = DesktopEnvironment.DDE
    ): String = "deepin-$DEEPIN_VERSION-${desktop.archiveSlug}-${arch.debianArch}.manifest.json"

    fun archBootstrapFilename(arch: GuestArch = GuestArch.host()): String = when (arch) {
        GuestArch.ARM64 -> "ArchLinuxARM-aarch64-latest.tar.gz"
        GuestArch.AMD64 -> "archlinux-bootstrap-x86_64.tar.zst"
    }

    fun archBootstrapUrls(
        arch: GuestArch = GuestArch.host(),
        preferredMirror: AptMirrorPreset = DEFAULT_APT_MIRROR
    ): List<String> {
        val ordered = LinkedHashSet<String>()
        ordered.add(preferredMirror.archBootstrapUrl(arch))
        for (preset in DEFAULT_APT_MIRRORS) {
            ordered.add(preset.archBootstrapUrl(arch))
        }
        return ordered.toList()
    }

    const val GITHUB_RELEASE_BASE_URL =
        "https://github.com/wkbin/PocketLX/releases/download/$GITHUB_RELEASE_TAG"

    val PRESET_GH_PROXY = MirrorPreset(
        id = "gh-proxy",
        name = "China Accelerated (gh-proxy.com)",
        region = MirrorRegion.CHINA,
        baseUrl = "https://gh-proxy.com/$GITHUB_RELEASE_BASE_URL",
        displayNameZh = "国内加速（gh-proxy.com）"
    )

    val PRESET_GHFAST = MirrorPreset(
        id = "ghfast",
        name = "China Accelerated (ghfast.top)",
        region = MirrorRegion.CHINA,
        baseUrl = "https://ghfast.top/$GITHUB_RELEASE_BASE_URL",
        displayNameZh = "国内加速（ghfast.top）"
    )

    val PRESET_GITHUB_DIRECT = MirrorPreset(
        id = "github-direct",
        name = "Global Direct (GitHub Releases)",
        region = MirrorRegion.GLOBAL,
        baseUrl = GITHUB_RELEASE_BASE_URL,
        displayNameZh = "GitHub 官方直连"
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
        isChinaMirror = true,
        amd64Uri = "https://mirrors.tuna.tsinghua.edu.cn/ubuntu",
        displayNameZh = "清华大学 TUNA"
    )

    val APT_USTC = AptMirrorPreset(
        id = "ustc",
        name = "USTC (China)",
        uri = "https://mirrors.ustc.edu.cn/ubuntu-ports",
        isChinaMirror = true,
        amd64Uri = "https://mirrors.ustc.edu.cn/ubuntu",
        displayNameZh = "中科大 USTC"
    )

    val APT_ALIYUN = AptMirrorPreset(
        id = "aliyun",
        name = "Aliyun (China)",
        uri = "https://mirrors.aliyun.com/ubuntu-ports",
        isChinaMirror = true,
        amd64Uri = "https://mirrors.aliyun.com/ubuntu",
        displayNameZh = "阿里云镜像"
    )

    val APT_OFFICIAL = AptMirrorPreset(
        id = "official",
        name = "Ubuntu Official (Global)",
        uri = "http://ports.ubuntu.com/ubuntu-ports",
        isChinaMirror = false,
        amd64Uri = "http://archive.ubuntu.com/ubuntu",
        displayNameZh = "Ubuntu 官方源"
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

    fun buildArchiveUrl(
        preset: MirrorPreset,
        arch: GuestArch = GuestArch.host(),
        desktop: DesktopEnvironment = DesktopEnvironment.XFCE
    ): String = buildArchiveUrl(preset.baseUrl, arch, desktop)

    fun buildArchiveUrl(
        baseOrFullUrl: String,
        arch: GuestArch = GuestArch.host(),
        desktop: DesktopEnvironment = DesktopEnvironment.XFCE
    ): String {
        val trimmed = baseOrFullUrl.trim().trimEnd('/')
        if (trimmed.isEmpty()) return ""
        if (trimmed.endsWith(".tar.zst", ignoreCase = true)) {
            return trimmed
        }
        return "$trimmed/${archiveFilename(arch, desktop)}"
    }

    fun buildSha256Url(
        preset: MirrorPreset,
        arch: GuestArch = GuestArch.host(),
        desktop: DesktopEnvironment = DesktopEnvironment.XFCE
    ): String = buildSha256Url(preset.baseUrl, arch, desktop)

    fun buildSha256Url(
        baseOrFullUrl: String,
        arch: GuestArch = GuestArch.host(),
        desktop: DesktopEnvironment = DesktopEnvironment.XFCE
    ): String {
        val trimmed = baseOrFullUrl.trim().trimEnd('/')
        if (trimmed.isEmpty()) return ""
        if (trimmed.endsWith(".sha256", ignoreCase = true)) {
            return trimmed
        }
        if (trimmed.endsWith(".tar.zst", ignoreCase = true)) {
            return "$trimmed.sha256"
        }
        return "$trimmed/${sha256Filename(arch, desktop)}"
    }

    fun buildManifestUrl(
        preset: MirrorPreset,
        arch: GuestArch = GuestArch.host(),
        desktop: DesktopEnvironment = DesktopEnvironment.XFCE
    ): String = buildManifestUrl(preset.baseUrl, arch, desktop)

    fun buildManifestUrl(
        baseOrFullUrl: String,
        arch: GuestArch = GuestArch.host(),
        desktop: DesktopEnvironment = DesktopEnvironment.XFCE
    ): String {
        val trimmed = baseOrFullUrl.trim().trimEnd('/')
        if (trimmed.isEmpty()) return ""
        if (trimmed.endsWith(".tar.zst", ignoreCase = true)) {
            val slash = trimmed.lastIndexOf('/')
            val parent = if (slash > 0) trimmed.substring(0, slash) else trimmed
            return "$parent/${manifestFilename(arch, desktop)}"
        }
        return "$trimmed/${manifestFilename(arch, desktop)}"
    }

    fun buildDebianArchiveUrl(
        preset: MirrorPreset,
        arch: GuestArch = GuestArch.host(),
        desktop: DesktopEnvironment = DesktopEnvironment.XFCE
    ): String = buildDebianArchiveUrl(preset.baseUrl, arch, desktop)

    fun buildDebianArchiveUrl(
        baseOrFullUrl: String,
        arch: GuestArch = GuestArch.host(),
        desktop: DesktopEnvironment = DesktopEnvironment.XFCE
    ): String {
        val trimmed = baseOrFullUrl.trim().trimEnd('/')
        if (trimmed.isEmpty()) return ""
        if (trimmed.endsWith(".tar.zst", ignoreCase = true)) {
            return trimmed
        }
        return "$trimmed/${debianArchiveFilename(arch, desktop)}"
    }

    fun buildDebianSha256Url(
        preset: MirrorPreset,
        arch: GuestArch = GuestArch.host(),
        desktop: DesktopEnvironment = DesktopEnvironment.XFCE
    ): String = buildDebianSha256Url(preset.baseUrl, arch, desktop)

    fun buildDebianSha256Url(
        baseOrFullUrl: String,
        arch: GuestArch = GuestArch.host(),
        desktop: DesktopEnvironment = DesktopEnvironment.XFCE
    ): String {
        val trimmed = baseOrFullUrl.trim().trimEnd('/')
        if (trimmed.isEmpty()) return ""
        if (trimmed.endsWith(".sha256", ignoreCase = true)) {
            return trimmed
        }
        if (trimmed.endsWith(".tar.zst", ignoreCase = true)) {
            return "$trimmed.sha256"
        }
        return "$trimmed/${debianSha256Filename(arch, desktop)}"
    }

    fun buildDebianManifestUrl(
        preset: MirrorPreset,
        arch: GuestArch = GuestArch.host(),
        desktop: DesktopEnvironment = DesktopEnvironment.XFCE
    ): String = buildDebianManifestUrl(preset.baseUrl, arch, desktop)

    fun buildDebianManifestUrl(
        baseOrFullUrl: String,
        arch: GuestArch = GuestArch.host(),
        desktop: DesktopEnvironment = DesktopEnvironment.XFCE
    ): String {
        val trimmed = baseOrFullUrl.trim().trimEnd('/')
        if (trimmed.isEmpty()) return ""
        if (trimmed.endsWith(".tar.zst", ignoreCase = true)) {
            val slash = trimmed.lastIndexOf('/')
            val parent = if (slash > 0) trimmed.substring(0, slash) else trimmed
            return "$parent/${debianManifestFilename(arch, desktop)}"
        }
        return "$trimmed/${debianManifestFilename(arch, desktop)}"
    }

    fun buildDeepinArchiveUrl(
        preset: MirrorPreset,
        arch: GuestArch = GuestArch.host(),
        desktop: DesktopEnvironment = DesktopEnvironment.DDE
    ): String = buildDeepinArchiveUrl(preset.baseUrl, arch, desktop)

    fun buildDeepinArchiveUrl(
        baseOrFullUrl: String,
        arch: GuestArch = GuestArch.host(),
        desktop: DesktopEnvironment = DesktopEnvironment.DDE
    ): String {
        val trimmed = baseOrFullUrl.trim().trimEnd('/')
        if (trimmed.isEmpty()) return ""
        if (trimmed.endsWith(".tar.zst", ignoreCase = true)) {
            return trimmed
        }
        return "$trimmed/${deepinArchiveFilename(arch, desktop)}"
    }

    fun buildDeepinSha256Url(
        preset: MirrorPreset,
        arch: GuestArch = GuestArch.host(),
        desktop: DesktopEnvironment = DesktopEnvironment.DDE
    ): String = buildDeepinSha256Url(preset.baseUrl, arch, desktop)

    fun buildDeepinSha256Url(
        baseOrFullUrl: String,
        arch: GuestArch = GuestArch.host(),
        desktop: DesktopEnvironment = DesktopEnvironment.DDE
    ): String {
        val trimmed = baseOrFullUrl.trim().trimEnd('/')
        if (trimmed.isEmpty()) return ""
        if (trimmed.endsWith(".sha256", ignoreCase = true)) {
            return trimmed
        }
        if (trimmed.endsWith(".tar.zst", ignoreCase = true)) {
            return "$trimmed.sha256"
        }
        return "$trimmed/${deepinSha256Filename(arch, desktop)}"
    }

    fun buildDeepinManifestUrl(
        preset: MirrorPreset,
        arch: GuestArch = GuestArch.host(),
        desktop: DesktopEnvironment = DesktopEnvironment.DDE
    ): String = buildDeepinManifestUrl(preset.baseUrl, arch, desktop)

    fun buildDeepinManifestUrl(
        baseOrFullUrl: String,
        arch: GuestArch = GuestArch.host(),
        desktop: DesktopEnvironment = DesktopEnvironment.DDE
    ): String {
        val trimmed = baseOrFullUrl.trim().trimEnd('/')
        if (trimmed.isEmpty()) return ""
        if (trimmed.endsWith(".tar.zst", ignoreCase = true)) {
            val slash = trimmed.lastIndexOf('/')
            val parent = if (slash > 0) trimmed.substring(0, slash) else trimmed
            return "$parent/${deepinManifestFilename(arch, desktop)}"
        }
        return "$trimmed/${deepinManifestFilename(arch, desktop)}"
    }

    fun probeMirrors(
        presets: List<MirrorPreset> = DEFAULT_DOWNLOAD_MIRRORS,
        timeoutMs: Int = 5_000,
        arch: GuestArch = GuestArch.host(),
        desktop: DesktopEnvironment = DesktopEnvironment.XFCE,
        probeTarget: (MirrorPreset) -> String = { buildSha256Url(it, arch, desktop) }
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
