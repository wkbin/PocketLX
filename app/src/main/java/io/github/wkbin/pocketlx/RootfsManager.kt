package io.github.wkbin.pocketlx

import android.content.Context
import android.net.Uri
import android.os.StatFs
import android.system.Os
import android.util.Log
import io.github.wkbin.pocketlx.rootfs.AptMirrorPreset
import io.github.wkbin.pocketlx.rootfs.DesktopEnvironment
import io.github.wkbin.pocketlx.rootfs.Distro
import io.github.wkbin.pocketlx.rootfs.GuestArch
import io.github.wkbin.pocketlx.rootfs.MirrorConfig
import io.github.wkbin.pocketlx.rootfs.MirrorPreset
import io.github.wkbin.pocketlx.rootfs.RootfsManifest
import io.github.wkbin.pocketlx.rootfs.RootfsReadySentinel
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Arrays
import java.util.UUID
import java.util.regex.Matcher
import java.util.zip.GZIPInputStream

class RootfsManager(private val context: Context) {

    companion object {
        private const val TAG = "PocketLX"
        const val ALPINE_VERSION = "3.21.3"

        fun alpineUrl(arch: GuestArch = GuestArch.host()): String =
            "https://dl-cdn.alpinelinux.org/alpine/v3.21/releases/${arch.alpineArch}/alpine-minirootfs-$ALPINE_VERSION-${arch.alpineArch}.tar.gz"

        val ALPINE_URL: String
            get() = alpineUrl(GuestArch.host())

        const val UBUNTU_VERSION = "24.04"
        const val UBUNTU_MIN_FREE_BYTES = 3_500_000_000L
        const val UBUNTU_DOWNLOAD_MIN_FREE_BYTES = 4_100_000_000L
    }

    data class TransferProgress(
        val stage: String,
        val percent: Int,
        val bytesProcessed: Long = 0L,
        val totalBytes: Long = 0L,
        val bytesPerSecond: Long = 0L
    )

    val rootfsDir: File
        get() = File(context.filesDir, "rootfs")

    val ubuntuRootfsDir: File
        get() = File(context.filesDir, "rootfs_ubuntu")

    val loaderFile: File
        get() = File(context.applicationInfo.nativeLibraryDir, "liblxloader.so")

    fun rootfsDirFor(distro: Distro): File = when (distro) {
        Distro.ALPINE -> rootfsDir
        Distro.UBUNTU_NOBLE -> ubuntuRootfsDir
    }

    fun isInstalled(): Boolean {
        val ldMusl = File(rootfsDir, GuestArch.host().ldMuslPath)
        val busybox = File(rootfsDir, "bin/busybox")
        return ldMusl.exists() && busybox.exists()
    }

    fun isUbuntuInstalled(): Boolean {
        val ready = RootfsManifest.readFrom(ubuntuRootfsDir)
        return hasUbuntuDynamicLinker(ubuntuRootfsDir, GuestArch.host()) && ready != null &&
            ready.distro.equals(Distro.UBUNTU_NOBLE.id, ignoreCase = true)
    }

    fun getInstalledUbuntuDesktop(): DesktopEnvironment {
        val ready = RootfsManifest.readFrom(ubuntuRootfsDir)
        if (ready != null && ready.desktop.isNotBlank()) {
            return detectDesktopInDir(ubuntuRootfsDir, DesktopEnvironment.fromId(ready.desktop))
        }
        return detectDesktopInDir(ubuntuRootfsDir, DesktopEnvironment.XFCE)
    }

    private fun detectDesktopInDir(
        dir: File,
        fallback: DesktopEnvironment = DesktopEnvironment.XFCE
    ): DesktopEnvironment {
        val hasPlasma = File(dir, "usr/bin/startplasma-x11").exists()
        val hasXfce = File(dir, "usr/bin/startxfce4").exists()
        return when {
            hasPlasma && !hasXfce -> DesktopEnvironment.KDE
            hasXfce && !hasPlasma -> DesktopEnvironment.XFCE
            else -> fallback
        }
    }

    private fun hasUbuntuDynamicLinker(dir: File, arch: GuestArch = GuestArch.host()): Boolean {
        if (File(dir, arch.ldLinuxPath).exists()) return true
        if (arch == GuestArch.AMD64) {
            return File(dir, "lib/x86_64-linux-gnu/ld-linux-x86-64.so.2").exists()
        }
        return false
    }

    fun getAvailableStorageBytes(): Long {
        return try {
            StatFs(context.filesDir.path).availableBytes
        } catch (t: Throwable) {
            Log.w(TAG, "StatFs failed: ${t.message}")
            0L
        }
    }

    fun hasEnoughSpaceForUbuntu(requiredBytes: Long = UBUNTU_MIN_FREE_BYTES): Boolean {
        return getAvailableStorageBytes() >= requiredBytes
    }

    fun hasEnoughSpaceForUbuntuDownload(): Boolean {
        return hasEnoughSpaceForUbuntu(UBUNTU_DOWNLOAD_MIN_FREE_BYTES)
    }

    fun installAlpine(
        onProgress: (stage: String, percent: Int) -> Unit
    ) {
        val hostArch = GuestArch.host()
        val tarFile = File(context.cacheDir, "alpine-minirootfs-$ALPINE_VERSION-${hostArch.alpineArch}.tar.gz")
        if (!tarFile.exists() || tarFile.length() < 1_000_000L) {
            onProgress("Downloading Alpine $ALPINE_VERSION (${hostArch.alpineArch})...", 0)
            downloadFile(alpineUrl(hostArch), tarFile) { pct ->
                onProgress("Downloading Alpine $ALPINE_VERSION... $pct%", pct)
            }
        } else {
            onProgress("Using cached Alpine tarball...", 100)
        }

        if (rootfsDir.exists()) {
            onProgress("Cleaning previous rootfs...", 0)
            deleteRecursive(rootfsDir)
        }
        rootfsDir.mkdirs()

        onProgress("Extracting Alpine rootfs...", 10)
        BufferedInputStream(FileInputStream(tarFile), 65536).use { raw ->
            GZIPInputStream(raw, 65536).use { gz ->
                extractTar(gz, rootfsDir)
            }
        }

        onProgress("Configuring rootfs...", 95)
        ensureStandardDirsAndConfig()
        onProgress("Alpine $ALPINE_VERSION ready", 100)
        Log.i(TAG, "Alpine $ALPINE_VERSION installed at ${rootfsDir.absolutePath}")
    }

    fun fetchUbuntuSha256(
        mirror: MirrorPreset,
        arch: GuestArch = GuestArch.host(),
        desktop: DesktopEnvironment = DesktopEnvironment.XFCE
    ): String? {
        val shaUrl = MirrorConfig.buildSha256Url(mirror, arch, desktop)
        if (shaUrl.isBlank()) return null
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(shaUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 20_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "PocketLX/0.2")
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                Log.w(TAG, "Failed to fetch SHA-256 manifest ($code) from $shaUrl")
                return null
            }
            val text = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            RootfsManifest.parseSha256Manifest(text, MirrorConfig.archiveFilename(arch, desktop))
        } catch (t: Throwable) {
            Log.w(TAG, "Error fetching SHA-256 from $shaUrl: ${t.message}")
            null
        } finally {
            conn?.disconnect()
        }
    }

    fun installUbuntuFromMirror(
        mirror: MirrorPreset,
        aptMirror: AptMirrorPreset = MirrorConfig.DEFAULT_APT_MIRROR,
        expectedSha256: String? = null,
        requireManifestSha256: Boolean = true,
        desktop: DesktopEnvironment = DesktopEnvironment.XFCE,
        isCancelled: () -> Boolean = { false },
        onProgress: (TransferProgress) -> Unit
    ) {
        val hostArch = GuestArch.host()
        val archiveUrl = MirrorConfig.buildArchiveUrl(mirror, hostArch, desktop)
        if (archiveUrl.isBlank()) {
            throw IllegalArgumentException("Invalid mirror URL: ${mirror.baseUrl}")
        }

        val cacheDir = File(context.cacheDir, "ubuntu_downloads").apply { mkdirs() }
        val archiveFile = File(cacheDir, MirrorConfig.archiveFilename(hostArch, desktop))
        val hasCachedCandidate = archiveFile.exists() && archiveFile.length() > 1_000_000L
        val preflightRequiredBytes =
            if (hasCachedCandidate) desktop.minFreeBytes else desktop.downloadMinFreeBytes

        if (!hasEnoughSpaceForUbuntu(preflightRequiredBytes)) {
            cleanupCachedUbuntuDownload(archiveFile, removePartAndMeta = true)
            val availMb = getAvailableStorageBytes() / (1024L * 1024L)
            val reqMb = preflightRequiredBytes / (1024L * 1024L)
            throw IllegalStateException(
                "Insufficient storage for Ubuntu 24.04 ${desktop.shortName}: ${availMb} MB available, at least ${reqMb} MB required"
            )
        }

        onProgress(TransferProgress("Fetching SHA-256 manifest...", 0))
        val resolvedSha256 = expectedSha256?.trim()?.lowercase()?.takeIf { it.length == 64 }
            ?: fetchUbuntuSha256(mirror, hostArch, desktop)

        if (requireManifestSha256 && resolvedSha256.isNullOrBlank()) {
            throw IllegalStateException(
                "Unable to retrieve SHA-256 manifest from ${MirrorConfig.buildSha256Url(mirror, hostArch, desktop)}"
            )
        }

        val needDownload = if (archiveFile.exists() && archiveFile.length() > 1_000_000L) {
            if (!resolvedSha256.isNullOrBlank()) {
                onProgress(TransferProgress("Verifying cached archive SHA-256...", 5))
                !RootfsManifest.verifySha256(archiveFile, resolvedSha256)
            } else {
                false
            }
        } else {
            true
        }

        if (needDownload) {
            if (archiveFile.exists()) {
                archiveFile.delete()
            }
            if (!hasEnoughSpaceForUbuntu(UBUNTU_DOWNLOAD_MIN_FREE_BYTES)) {
                cleanupCachedUbuntuDownload(archiveFile, removePartAndMeta = true)
                val availMb = getAvailableStorageBytes() / (1024L * 1024L)
                val reqMb = UBUNTU_DOWNLOAD_MIN_FREE_BYTES / (1024L * 1024L)
                throw IllegalStateException(
                    "Insufficient storage for Ubuntu 24.04 download: ${availMb} MB available, at least ${reqMb} MB required"
                )
            }
            try {
                downloadFileResumable(
                    urlStr = archiveUrl,
                    dest = archiveFile,
                    isCancelled = isCancelled
                ) { downloaded, total, bps ->
                    val pct = if (total > 0L) ((downloaded * 100L) / total).toInt().coerceIn(0, 100) else 0
                    onProgress(
                        TransferProgress(
                            stage = "Downloading Ubuntu $UBUNTU_VERSION...",
                            percent = pct,
                            bytesProcessed = downloaded,
                            totalBytes = total,
                            bytesPerSecond = bps
                        )
                    )
                }
            } catch (t: Throwable) {
                if (t !is InterruptedIOException && !hasEnoughSpaceForUbuntu(UBUNTU_MIN_FREE_BYTES)) {
                    cleanupCachedUbuntuDownload(archiveFile, removePartAndMeta = true)
                }
                throw t
            }
        }

        if (!resolvedSha256.isNullOrBlank()) {
            onProgress(TransferProgress("Verifying SHA-256 checksum...", 100))
            val actual = RootfsManifest.computeSha256(archiveFile)
            if (!actual.equals(resolvedSha256, ignoreCase = true)) {
                cleanupCachedUbuntuDownload(archiveFile, removePartAndMeta = true)
                throw IllegalStateException(
                    "SHA-256 verification failed (expected=$resolvedSha256, actual=$actual)"
                )
            }
        }

        installUbuntuFromArchiveInternal(
            archiveFile = archiveFile,
            expectedSha256 = resolvedSha256,
            skipSha256Verify = !resolvedSha256.isNullOrBlank(),
            aptMirror = aptMirror,
            expectedDesktop = desktop,
            onProgress = onProgress
        )

        // Clean cached download after atomic install succeeds to reclaim flash space
        cleanupCachedUbuntuDownload(archiveFile, removePartAndMeta = true)
    }

    fun importUbuntuFromUri(
        uri: Uri,
        aptMirror: AptMirrorPreset = MirrorConfig.DEFAULT_APT_MIRROR,
        expectedSha256: String? = null,
        isCancelled: () -> Boolean = { false },
        onProgress: (TransferProgress) -> Unit
    ) {
        if (!hasEnoughSpaceForUbuntu(UBUNTU_DOWNLOAD_MIN_FREE_BYTES)) {
            val availMb = getAvailableStorageBytes() / (1024L * 1024L)
            val reqMb = UBUNTU_DOWNLOAD_MIN_FREE_BYTES / (1024L * 1024L)
            throw IllegalStateException(
                "Insufficient storage for Ubuntu 24.04 import: ${availMb} MB available, at least ${reqMb} MB required"
            )
        }

        val cacheDir = File(context.cacheDir, "ubuntu_downloads").apply { mkdirs() }
        val stagedArchive = File(cacheDir, "ubuntu-import.tar.zst")
        val partFile = File(cacheDir, "ubuntu-import.tar.zst.part")
        if (partFile.exists()) partFile.delete()
        if (stagedArchive.exists()) stagedArchive.delete()

        onProgress(TransferProgress("Copying local .tar.zst archive...", 0))
        val inputStream = context.contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("Cannot open selected URI: $uri")

        try {
            inputStream.use { input ->
                FileOutputStream(partFile).use { output ->
                    val buf = ByteArray(64 * 1024)
                    var copied = 0L
                    val t0 = System.nanoTime()
                    while (true) {
                        if (isCancelled()) throw InterruptedIOException("Import cancelled")
                        val n = input.read(buf)
                        if (n <= 0) break
                        output.write(buf, 0, n)
                        copied += n
                        val elapsedNs = (System.nanoTime() - t0).coerceAtLeast(1L)
                        val bps = (copied * 1_000_000_000L) / elapsedNs
                        onProgress(
                            TransferProgress(
                                stage = "Copying local .tar.zst archive...",
                                percent = 0,
                                bytesProcessed = copied,
                                totalBytes = 0L,
                                bytesPerSecond = bps
                            )
                        )
                    }
                }
            }
            if (!partFile.renameTo(stagedArchive)) {
                throw IllegalStateException("Failed to stage imported archive")
            }

            if (!expectedSha256.isNullOrBlank()) {
                onProgress(TransferProgress("Verifying SHA-256 checksum...", 100))
                val actual = RootfsManifest.computeSha256(stagedArchive)
                if (!actual.equals(expectedSha256.trim(), ignoreCase = true)) {
                    throw IllegalStateException(
                        "Imported archive SHA-256 mismatch (expected=${expectedSha256.trim()}, actual=$actual)"
                    )
                }
            }

            installUbuntuFromArchive(
                archiveFile = stagedArchive,
                expectedSha256 = expectedSha256,
                aptMirror = aptMirror,
                onProgress = onProgress
            )
        } finally {
            partFile.delete()
            stagedArchive.delete()
        }
    }

    fun installUbuntuFromArchive(
        archiveFile: File,
        expectedSha256: String? = null,
        aptMirror: AptMirrorPreset = MirrorConfig.DEFAULT_APT_MIRROR,
        onProgress: (TransferProgress) -> Unit
    ) {
        installUbuntuFromArchiveInternal(
            archiveFile = archiveFile,
            expectedSha256 = expectedSha256,
            skipSha256Verify = false,
            aptMirror = aptMirror,
            onProgress = onProgress
        )
    }

    private fun installUbuntuFromArchiveInternal(
        archiveFile: File,
        expectedSha256: String?,
        skipSha256Verify: Boolean,
        aptMirror: AptMirrorPreset,
        expectedDesktop: DesktopEnvironment = DesktopEnvironment.XFCE,
        onProgress: (TransferProgress) -> Unit
    ) {
        if (!archiveFile.exists() || !archiveFile.isFile) {
            throw IllegalArgumentException("Archive file does not exist: ${archiveFile.absolutePath}")
        }
        val cleanCachedOnFailure = isArchiveInCacheDir(archiveFile)
        if (!hasEnoughSpaceForUbuntu(UBUNTU_MIN_FREE_BYTES)) {
            if (cleanCachedOnFailure) {
                cleanupCachedUbuntuDownload(archiveFile, removePartAndMeta = true)
            }
            val availMb = getAvailableStorageBytes() / (1024L * 1024L)
            val reqMb = UBUNTU_MIN_FREE_BYTES / (1024L * 1024L)
            throw IllegalStateException(
                "Insufficient storage for Ubuntu 24.04 extraction: ${availMb} MB available, at least ${reqMb} MB required"
            )
        }

        val normalizedExpected = expectedSha256?.trim()?.lowercase()
        val verifiedSha256 = if (!normalizedExpected.isNullOrEmpty()) {
            if (normalizedExpected.length != 64) {
                if (cleanCachedOnFailure) {
                    cleanupCachedUbuntuDownload(archiveFile, removePartAndMeta = true)
                }
                throw IllegalArgumentException("Invalid expected SHA-256 length: ${normalizedExpected.length}")
            }
            if (!skipSha256Verify) {
                onProgress(TransferProgress("Verifying SHA-256 checksum...", 0))
                val actual = RootfsManifest.computeSha256(archiveFile)
                if (!actual.equals(normalizedExpected, ignoreCase = true)) {
                    if (cleanCachedOnFailure) {
                        cleanupCachedUbuntuDownload(archiveFile, removePartAndMeta = true)
                    }
                    throw IllegalStateException(
                        "SHA-256 verification failed (expected=$normalizedExpected, actual=$actual)"
                    )
                }
            }
            normalizedExpected
        } else {
            onProgress(TransferProgress("Computing archive SHA-256...", 0))
            RootfsManifest.computeSha256(archiveFile)
        }

        val stagingDir = File(context.filesDir, "rootfs_ubuntu.tmp")
        if (stagingDir.exists()) {
            onProgress(TransferProgress("Cleaning previous staging directory...", 0))
            deleteRecursive(stagingDir)
        }
        if (!stagingDir.mkdirs()) {
            throw IllegalStateException("Failed to create staging dir: ${stagingDir.absolutePath}")
        }

        try {
            onProgress(TransferProgress("Extracting Ubuntu $UBUNTU_VERSION (.tar.zst)...", 0))
            val t0 = System.nanoTime()
            val rc = PocketLxZstdNative.nativeExtractTarZst(
                archivePath = archiveFile.absolutePath,
                destDir = stagingDir.absolutePath,
                progressCallback = PocketLxZstdNative.ProgressListener { bytesRead, totalBytes ->
                    val pct = if (totalBytes > 0L) {
                        ((bytesRead * 95L) / totalBytes).toInt().coerceIn(0, 95)
                    } else {
                        0
                    }
                    val elapsedNs = (System.nanoTime() - t0).coerceAtLeast(1L)
                    val bps = (bytesRead * 1_000_000_000L) / elapsedNs
                    onProgress(
                        TransferProgress(
                            stage = "Extracting Ubuntu $UBUNTU_VERSION... $pct%",
                            percent = pct,
                            bytesProcessed = bytesRead,
                            totalBytes = totalBytes,
                            bytesPerSecond = bps
                        )
                    )
                }
            )
            if (rc != 0) {
                throw IllegalStateException("nativeExtractTarZst failed with code $rc")
            }

            val hostArch = GuestArch.host()
            if (!hasUbuntuDynamicLinker(stagingDir, hostArch)) {
                throw IllegalStateException("Extracted rootfs missing ${hostArch.ldLinuxPath}")
            }

            onProgress(TransferProgress("Configuring Ubuntu $UBUNTU_VERSION...", 97))
            val detectedDesktop = detectDesktopInDir(stagingDir, expectedDesktop)
            ensureUbuntuConfigInternal(stagingDir, aptMirror)

            RootfsManifest.writeReadySentinel(
                stagingDir,
                RootfsReadySentinel(
                    distro = Distro.UBUNTU_NOBLE.id,
                    version = UBUNTU_VERSION,
                    sha256 = verifiedSha256,
                    extractedAt = System.currentTimeMillis(),
                    desktop = detectedDesktop.id
                )
            )

            onProgress(TransferProgress("Finalizing rootfs...", 99))
            atomicSwapRootfs(stagingDir, ubuntuRootfsDir)

            onProgress(TransferProgress("Ubuntu $UBUNTU_VERSION ready", 100))
            Log.i(TAG, "Ubuntu $UBUNTU_VERSION installed atomically at ${ubuntuRootfsDir.absolutePath}")
        } catch (t: Throwable) {
            deleteRecursive(stagingDir)
            if (cleanCachedOnFailure) {
                cleanupCachedUbuntuDownload(archiveFile, removePartAndMeta = true)
            }
            throw t
        }
    }

    private fun isArchiveInCacheDir(file: File): Boolean {
        return try {
            val cacheCanonical = context.cacheDir.canonicalPath.trimEnd(File.separatorChar) + File.separator
            file.canonicalPath.startsWith(cacheCanonical)
        } catch (_: Throwable) {
            false
        }
    }

    private fun cleanupCachedUbuntuDownload(archiveFile: File, removePartAndMeta: Boolean) {
        try {
            if (archiveFile.exists()) {
                archiveFile.delete()
            }
            if (removePartAndMeta) {
                val parent = archiveFile.parentFile
                if (parent != null) {
                    File(parent, "${archiveFile.name}.part").delete()
                    File(parent, "${archiveFile.name}.meta").delete()
                }
            }
        } catch (_: Throwable) {
        }
    }

    fun hasSvgPixbufLoader(): Boolean {
        val candidates = listOf(
            "usr/lib/aarch64-linux-gnu/gdk-pixbuf-2.0/2.10.0/loaders/libpixbufloader-svg.so",
            "usr/lib/x86_64-linux-gnu/gdk-pixbuf-2.0/2.10.0/loaders/libpixbufloader-svg.so"
        )
        return candidates.any { File(ubuntuRootfsDir, it).exists() }
    }

    fun ensureUbuntuConfig(
        aptMirror: AptMirrorPreset = MirrorConfig.DEFAULT_APT_MIRROR,
        uiScale: Int = 1,
        xftDpi: Int = 96
    ) {
        if (!ubuntuRootfsDir.exists()) return
        ensureUbuntuConfigInternal(ubuntuRootfsDir, aptMirror, uiScale, xftDpi)
    }

    private fun ensureUbuntuConfigInternal(
        targetDir: File,
        aptMirror: AptMirrorPreset,
        uiScale: Int = 1,
        xftDpi: Int = 96
    ) {
        val dirs = listOf(
            "tmp",
            "root",
            "dev",
            "dev/shm",
            "proc",
            "sys",
            "etc",
            "var/tmp",
            "run",
            "run/user/0"
        )
        for (d in dirs) {
            val f = File(targetDir, d)
            if (!f.exists()) f.mkdirs()
        }
        tryChmod(File(targetDir, "tmp").path, 0b111_111_111)
        tryChmod(File(targetDir, "dev/shm").path, 0b111_111_111)
        tryChmod(File(targetDir, "var/tmp").path, 0b111_111_111)
        tryChmod(File(targetDir, "run/user/0").path, 0b111_000_000)

        File(targetDir, "etc/resolv.conf").writeText(
            "nameserver 223.5.5.5\nnameserver 8.8.8.8\nnameserver 1.1.1.1\n",
            Charsets.UTF_8
        )
        File(targetDir, "etc/hostname").writeText("pocketlx\n", Charsets.UTF_8)
        val hostsFile = File(targetDir, "etc/hosts")
        if (!hostsFile.exists()) {
            hostsFile.writeText(
                "127.0.0.1 localhost pocketlx\n::1 localhost ip6-localhost ip6-loopback\n",
                Charsets.UTF_8
            )
        }
        val machineIdFile = File(targetDir, "etc/machine-id")
        if (!machineIdFile.exists() || machineIdFile.readText(Charsets.UTF_8).trim().isEmpty()) {
            val id = UUID.randomUUID().toString().replace("-", "")
            machineIdFile.writeText("$id\n", Charsets.UTF_8)
        }

        RootfsManifest.configureUbuntuAptMirror(targetDir, aptMirror, GuestArch.host())
        val desktop = detectDesktopInDir(targetDir, DesktopEnvironment.XFCE)
        if (desktop == DesktopEnvironment.KDE) {
            applyKdeDisplaySettings(targetDir, uiScale.coerceIn(1, 3), xftDpi.coerceIn(96, 240))
        } else {
            applyXfceDisplaySettings(targetDir, uiScale.coerceIn(1, 3), xftDpi.coerceIn(96, 240))
        }
        applyBrowserConfig(targetDir, uiScale.coerceIn(1, 3))
        applyGtk3CsdFix(targetDir)
        syncGuestVulkanIcd(targetDir)
        patchSessionStartGpuMode(targetDir)
    }

    private fun patchSessionStartGpuMode(targetDir: File) {
        val scriptFile = File(targetDir, "usr/local/bin/pocketlx-session-start")
        if (!scriptFile.exists() || !scriptFile.isFile) return
        try {
            val content = scriptFile.readText(Charsets.UTF_8)
            var updated = content

            if (!updated.contains("POCKETLX_GPU_MODE")) {
                val gpuBlockReplacement = """
export POCKETLX_GPU_MODE="${'$'}{POCKETLX_GPU_MODE:-zink}"
if [ "${'$'}POCKETLX_GPU_MODE" = "software" ]; then
    unset VK_ICD_FILENAMES || true
    export LIBGL_ALWAYS_SOFTWARE="1"
    export MESA_LOADER_DRIVER_OVERRIDE="llvmpipe"
    export GALLIUM_DRIVER="llvmpipe"
else
    unset LIBGL_ALWAYS_SOFTWARE || true
    DEFAULT_VK_ICD="/usr/share/vulkan/icd.d/pocketlx_icd.aarch64.json"
    if [ "${'$'}(uname -m)" = "x86_64" ] && [ -f "/usr/share/vulkan/icd.d/pocketlx_icd.x86_64.json" ]; then
        DEFAULT_VK_ICD="/usr/share/vulkan/icd.d/pocketlx_icd.x86_64.json"
    fi
    if [ -z "${'$'}{VK_ICD_FILENAMES:-}" ]; then
        export VK_ICD_FILENAMES="${'$'}DEFAULT_VK_ICD"
    elif [[ "${'$'}{VK_ICD_FILENAMES}" == /usr/share/vulkan/icd.d/pocketlx_icd.*.json ]] && [ ! -f "${'$'}{VK_ICD_FILENAMES}" ]; then
        export VK_ICD_FILENAMES="${'$'}DEFAULT_VK_ICD"
    else
        export VK_ICD_FILENAMES
    fi
    export MESA_LOADER_DRIVER_OVERRIDE="${'$'}{MESA_LOADER_DRIVER_OVERRIDE:-zink}"
    export GALLIUM_DRIVER="${'$'}{GALLIUM_DRIVER:-zink}"
    export LIBGL_KOPPER_DRI2="${'$'}{LIBGL_KOPPER_DRI2:-1}"
    if [ "${'$'}POCKETLX_GPU_MODE" = "zink_safe" ]; then
        export ZINK_DEBUG="${'$'}{ZINK_DEBUG:-sync}"
        export MESA_SHADER_CACHE_DISABLE="${'$'}{MESA_SHADER_CACHE_DISABLE:-1}"
        export QSG_RENDER_LOOP="${'$'}{QSG_RENDER_LOOP:-basic}"
    fi
fi
                """.trimIndent()

                updated = updated.replace(
                    Regex("(?m)^# Never allow software GL override\\s*\\nunset LIBGL_ALWAYS_SOFTWARE \\|\\| true\\s*\\n"),
                    ""
                )
                val vkBlockRegex = Regex(
                    """(?s)DEFAULT_VK_ICD=.*?export LIBGL_KOPPER_DRI2="[^"]*""""
                )
                if (vkBlockRegex.containsMatchIn(updated)) {
                    updated = vkBlockRegex.replace(updated, Matcher.quoteReplacement(gpuBlockReplacement))
                } else {
                    val fallbackRegex = Regex(
                        """(?m)^export MESA_LOADER_DRIVER_OVERRIDE=.*\nexport GALLIUM_DRIVER=.*(?:\nexport LIBGL_KOPPER_DRI2=.*)?"""
                    )
                    if (fallbackRegex.containsMatchIn(updated)) {
                        updated = fallbackRegex.replace(updated, Matcher.quoteReplacement(gpuBlockReplacement))
                    }
                }
            }

            if (!updated.contains("QT_XCB_GL_INTEGRATION")) {
                val qtPlatformRegex = Regex("""(?m)^export QT_QPA_PLATFORM=.*$""")
                val match = qtPlatformRegex.find(updated)
                if (match != null) {
                    val inserted = match.value + "\nexport QT_XCB_GL_INTEGRATION=\"\${QT_XCB_GL_INTEGRATION:-xcb_egl}\""
                    updated = updated.replaceRange(match.range, inserted)
                }
            }

            val kdeXlibMatch = Regex("""(?m)^(\s*export XLIB_SKIP_ARGB_VISUALS="1"\s*)$""").find(updated)
            if (kdeXlibMatch != null) {
                val afterLine = updated.substring(kdeXlibMatch.range.last + 1).take(120)
                if (!afterLine.contains("QSG_RENDER_LOOP")) {
                    val indent = Regex("""^\s*""").find(kdeXlibMatch.value)?.value.orEmpty()
                    val inserted = kdeXlibMatch.value + "\n${indent}export QSG_RENDER_LOOP=\"\${QSG_RENDER_LOOP:-basic}\""
                    updated = updated.replaceRange(kdeXlibMatch.range, inserted)
                }
            }

            if (updated.contains("dbus-update-activation-environment") &&
                !updated.contains("POCKETLX_GPU_MODE LIBGL_ALWAYS_SOFTWARE")
            ) {
                updated = updated.replace(
                    "dbus-update-activation-environment DISPLAY WAYLAND_DISPLAY XDG_RUNTIME_DIR ",
                    "dbus-update-activation-environment DISPLAY WAYLAND_DISPLAY XDG_RUNTIME_DIR POCKETLX_GPU_MODE LIBGL_ALWAYS_SOFTWARE GALLIUM_DRIVER MESA_LOADER_DRIVER_OVERRIDE ZINK_DEBUG MESA_SHADER_CACHE_DISABLE QSG_RENDER_LOOP "
                )
            }

            val dbusLineRegex = Regex("""(?m)^(\s*dbus-update-activation-environment\s+)(.*)$""")
            updated = dbusLineRegex.replace(updated) { match ->
                val args = match.groupValues[2]
                if (args.contains("QT_XCB_GL_INTEGRATION")) {
                    match.value
                } else {
                    match.groupValues[1] + "QT_XCB_GL_INTEGRATION " + args
                }
            }

            if (updated != content) {
                scriptFile.writeText(updated, Charsets.UTF_8)
                tryChmod(scriptFile.path, 0b111_101_101)
                Log.i(TAG, "Patched pocketlx-session-start for POCKETLX_GPU_MODE and QT_XCB_GL_INTEGRATION")
            }
        } catch (t: Throwable) {
            Log.w(TAG, "patchSessionStartGpuMode failed: ${t.message}")
        }
    }

    private fun syncGuestVulkanIcd(targetDir: File) {
        val (assetPath, relDest) = when (GuestArch.host()) {
            GuestArch.ARM64 -> "guest-icd/aarch64/libvulkan_pocketlx.so" to "usr/lib/aarch64-linux-gnu/libvulkan_pocketlx.so"
            GuestArch.AMD64 -> "guest-icd/x86_64/libvulkan_pocketlx.so" to "usr/lib/x86_64-linux-gnu/libvulkan_pocketlx.so"
        }
        val assetBytes = runCatching {
            context.assets.open(assetPath).use { it.readBytes() }
        }.getOrNull() ?: return

        val dest = File(targetDir, relDest)
        val parent = dest.parentFile ?: return
        if (!parent.exists()) parent.mkdirs()

        val upToDate = runCatching {
            dest.exists() && dest.length() == assetBytes.size.toLong() && Arrays.equals(dest.readBytes(), assetBytes)
        }.getOrDefault(false)
        if (upToDate) return

        val tmp = File(parent, "${dest.name}.tmp")
        try {
            tmp.writeBytes(assetBytes)
            tryChmod(tmp.path, 0b111_101_101)
            try {
                Files.move(
                    tmp.toPath(),
                    dest.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE
                )
            } catch (_: Throwable) {
                Files.move(
                    tmp.toPath(),
                    dest.toPath(),
                    StandardCopyOption.REPLACE_EXISTING
                )
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to sync guest Vulkan ICD to ${dest.path}: ${t.message}")
            runCatching { tmp.delete() }
        }
    }

    private fun applyGtk3CsdFix(targetDir: File) {
        // Remove invisible GTK3 CSD shadow margins so maximized windows never overflow screen edges or taskbar.
        val gtk3Css = """
            decoration,
            window.csd decoration,
            window.csd > decoration {
                box-shadow: none;
                margin: 0;
            }
        """.trimIndent() + "\n"
        val userGtk3Dir = File(targetDir, "root/.config/gtk-3.0")
        if (!userGtk3Dir.exists()) userGtk3Dir.mkdirs()
        File(userGtk3Dir, "gtk.css").writeText(gtk3Css, Charsets.UTF_8)
    }

    private fun cleanDanglingSymlinks(dir: File, maxDepth: Int = 3) {
        if (!dir.exists()) return
        dir.listFiles()?.forEach { entry ->
            try {
                val path = entry.toPath()
                val isSymLink = Files.isSymbolicLink(path)
                val pointsToDeletedTmp = if (isSymLink) {
                    runCatching { Files.readSymbolicLink(path).toString().contains("(deleted)") }
                        .getOrDefault(false)
                } else {
                    false
                }
                val isDanglingLink = isSymLink && (!Files.exists(path) || pointsToDeletedTmp)
                val isStaleTmp = entry.name.startsWith("#") && entry.name.endsWith("(deleted)")
                if (isDanglingLink || isStaleTmp) {
                    Files.deleteIfExists(path)
                } else if (!isSymLink && entry.isDirectory && maxDepth > 0) {
                    cleanDanglingSymlinks(entry, maxDepth - 1)
                }
            } catch (_: Throwable) {
            }
        }
    }

    private fun applyKdeDisplaySettings(targetDir: File, uiScale: Int, xftDpi: Int) {
        val configDir = File(targetDir, "root/.config")
        if (!configDir.exists()) configDir.mkdirs()

        // Self-heal dangling symlinks previously left by QSaveFile O_TMPFILE + linkat fallback.
        cleanDanglingSymlinks(configDir)
        cleanDanglingSymlinks(File(targetDir, "root/.cache"))

        File(configDir, "startkderc").writeText(
            "[General]\nsystemdBoot=false\n",
            Charsets.UTF_8
        )
        File(configDir, "kwinrc").writeText(
            "[Compositing]\nEnabled=false\nOpenGLIsUnsafe=true\n\n[Windows]\nPlacement=Centered\n",
            Charsets.UTF_8
        )
        val dpi = if (uiScale >= 2) 96 else xftDpi
        File(configDir, "kcmfonts").writeText(
            "[General]\nforceFontDPI=$dpi\n",
            Charsets.UTF_8
        )
        File(configDir, "plasmarc").writeText(
            "[Theme]\nname=breeze-dark\n",
            Charsets.UTF_8
        )
        File(configDir, "kscreenlockerrc").writeText(
            "[Daemon]\nAutolock=false\nLockOnResume=false\n",
            Charsets.UTF_8
        )
        File(configDir, "kdeglobals").writeText(
            """
            [General]
            ColorScheme=BreezeDark
            font=Noto Sans CJK SC,10,-1,5,50,0,0,0,0,0
            fixed=Noto Sans Mono CJK SC,10,-1,5,50,0,0,0,0,0
            menuFont=Noto Sans CJK SC,10,-1,5,50,0,0,0,0,0
            smallestReadableFont=Noto Sans CJK SC,9,-1,5,50,0,0,0,0,0
            toolBarFont=Noto Sans CJK SC,10,-1,5,50,0,0,0,0,0
            BrowserApplication=firefox.desktop

            [Icons]
            Theme=breeze-dark

            [KDE]
            SingleClick=false
            widgetStyle=Breeze

            [KScreen]
            ScaleFactor=$uiScale
            """.trimIndent() + "\n",
            Charsets.UTF_8
        )

        patchKdeWallpaperHiDpi(targetDir, configDir)
    }

    private fun patchKdeWallpaperHiDpi(targetDir: File, configDir: File) {
        val staticImageQml = File(
            targetDir,
            "usr/share/plasma/wallpapers/org.kde.image/contents/ui/mediacomponent/StaticImageComponent.qml"
        )
        if (staticImageQml.exists() && staticImageQml.isFile) {
            runCatching {
                val content = staticImageQml.readText(Charsets.UTF_8)
                if (!content.contains("PocketLX HiDPI crop fix") &&
                    content.contains("sourceSize: staticImageComponent.sourceSize")
                ) {
                    val replacement = """
        source: String(staticImageComponent.source).replace(/\/(440x247|360x720|720x1440)\.png$/, "/3840x2160.png")
        // PocketLX HiDPI crop fix: Qt5 sourceSize fits inside (KeepAspectRatio),
        // which downscales 16:9 wallpapers on 20:9 portrait/landscape screens before cropping.
        sourceSize: staticImageComponent.fillMode === Image.PreserveAspectCrop
            ? Qt.size(
                Math.min(3840, Math.round(Math.max(staticImageComponent.sourceSize.width, staticImageComponent.sourceSize.height) * 1.8)),
                Math.min(3840, Math.round(Math.max(staticImageComponent.sourceSize.width, staticImageComponent.sourceSize.height) * 1.8))
            )
            : staticImageComponent.sourceSize
                    """.trimEnd()
                    val patched = content.replaceFirst(
                        "        source: staticImageComponent.source\n        sourceSize: staticImageComponent.sourceSize",
                        replacement
                    )
                    if (patched != content) {
                        staticImageQml.writeText(patched, Charsets.UTF_8)
                        Log.i(TAG, "Patched StaticImageComponent.qml for HiDPI 4K wallpaper decoding")
                    }
                }
            }.onFailure {
                Log.w(TAG, "Failed to patch StaticImageComponent.qml: ${it.message}")
            }
        }

        val hiResWallpaper = File(targetDir, "usr/share/wallpapers/Next/contents/images_dark/3840x2160.png")
        val appletsRc = File(configDir, "plasma-org.kde.plasma.desktop-appletsrc")
        if (hiResWallpaper.exists() && appletsRc.exists() && appletsRc.isFile) {
            runCatching {
                val rcText = appletsRc.readText(Charsets.UTF_8)
                val hasCustomWallpaper = Regex("""(?ms)\[Wallpaper\]\[org\.kde\.image\]\[General\].*?^Image=\S+""")
                    .containsMatchIn(rcText)
                val desktopContainmentMatch = Regex("""(?m)^\[Containments\]\[(\d+)\]\s*$""")
                    .findAll(rcText)
                    .firstOrNull { m ->
                        val start = m.range.last + 1
                        val nextHeader = rcText.indexOf("\n[", start).let { if (it < 0) rcText.length else it }
                        val section = rcText.substring(start, nextHeader)
                        section.contains("plugin=org.kde.plasma.folder") ||
                            section.contains("plugin=org.kde.desktopcontainment")
                    }
                if (!hasCustomWallpaper && desktopContainmentMatch != null) {
                    val cid = desktopContainmentMatch.groupValues[1]
                    val sep = if (rcText.endsWith("\n")) "\n" else "\n\n"
                    val addition = "${sep}[Containments][$cid][Wallpaper][org.kde.image][General]\n" +
                        "Image=file:///usr/share/wallpapers/Next/contents/images_dark/3840x2160.png\n"
                    appletsRc.writeText(rcText + addition, Charsets.UTF_8)
                    Log.i(TAG, "Pinned KDE default wallpaper containment [$cid] to 3840x2160.png")
                }
            }.onFailure {
                Log.w(TAG, "Failed to pin 4K wallpaper in plasma-org.kde.plasma.desktop-appletsrc: ${it.message}")
            }
        }
    }

    private fun applyBrowserConfig(targetDir: File, uiScale: Int) {
        val chromiumDir = File(targetDir, "etc/chromium.d")
        if (!chromiumDir.exists()) chromiumDir.mkdirs()
        val chromiumFlags = """
            # PocketLX rootless Android runtime flags for Chromium
            export CHROMIUM_FLAGS="${'$'}CHROMIUM_FLAGS --no-sandbox --no-zygote --disable-seccomp-filter-sandbox --disable-gpu-sandbox --disable-dev-shm-usage --no-first-run --test-type --force-device-scale-factor=$uiScale"
        """.trimIndent() + "\n"
        File(chromiumDir, "99-pocketlx").writeText(chromiumFlags, Charsets.UTF_8)

        val helpersRc = """
            WebBrowser=firefox
            TerminalEmulator=debian-x-terminal-emulator
            FileManager=thunar
        """.trimIndent() + "\n"
        val userXfceDir = File(targetDir, "root/.config/xfce4")
        if (!userXfceDir.exists()) userXfceDir.mkdirs()
        File(userXfceDir, "helpers.rc").writeText(helpersRc, Charsets.UTF_8)

        val etcXfceDir = File(targetDir, "etc/xdg/xfce4")
        if (etcXfceDir.exists()) {
            File(etcXfceDir, "helpers.rc").writeText(helpersRc, Charsets.UTF_8)
        }
    }

    private fun applyXfceDisplaySettings(targetDir: File, uiScale: Int, xftDpi: Int) {
        val xsettingsXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <channel name="xsettings" version="1.0">
              <property name="Net" type="empty">
                <property name="ThemeName" type="string" value="Greybird-dark"/>
                <property name="IconThemeName" type="string" value="Papirus-Dark"/>
                <property name="DoubleClickTime" type="int" value="400"/>
                <property name="DoubleClickDistance" type="int" value="5"/>
                <property name="DndDragThreshold" type="int" value="8"/>
                <property name="CursorThemeName" type="string" value="Adwaita"/>
                <property name="CursorThemeSize" type="int" value="24"/>
                <property name="EnableEventSounds" type="bool" value="false"/>
                <property name="EnableInputFeedbackSounds" type="bool" value="false"/>
              </property>
              <property name="Gdk" type="empty">
                <property name="WindowScalingFactor" type="int" value="$uiScale"/>
              </property>
              <property name="Xft" type="empty">
                <property name="DPI" type="int" value="$xftDpi"/>
                <property name="Antialias" type="int" value="1"/>
                <property name="Hinting" type="int" value="1"/>
                <property name="HintStyle" type="string" value="hintslight"/>
                <property name="RGBA" type="string" value="rgb"/>
              </property>
              <property name="Gtk" type="empty">
                <property name="FontName" type="string" value="Noto Sans CJK SC 10"/>
                <property name="MonospaceFontName" type="string" value="Noto Sans Mono CJK SC 10"/>
                <property name="CursorThemeName" type="string" value="Adwaita"/>
                <property name="CursorThemeSize" type="int" value="24"/>
                <property name="DecorationLayout" type="string" value="menu:minimize,maximize,close"/>
              </property>
            </channel>
        """.trimIndent() + "\n"

        val desktopXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <channel name="xfce4-desktop" version="1.0">
              <property name="backdrop" type="empty">
                <property name="screen0" type="empty">
                  <property name="monitor0" type="empty">
                    <property name="workspace0" type="empty">
                      <property name="color-style" type="int" value="1"/>
                      <property name="image-style" type="int" value="0"/>
                      <property name="rgba1" type="array">
                        <value type="double" value="0.066667"/>
                        <value type="double" value="0.094118"/>
                        <value type="double" value="0.152941"/>
                        <value type="double" value="1.000000"/>
                      </property>
                      <property name="rgba2" type="array">
                        <value type="double" value="0.117647"/>
                        <value type="double" value="0.160784"/>
                        <value type="double" value="0.231373"/>
                        <value type="double" value="1.000000"/>
                      </property>
                    </property>
                  </property>
                  <property name="monitorXWAYLAND0" type="empty">
                    <property name="workspace0" type="empty">
                      <property name="color-style" type="int" value="1"/>
                      <property name="image-style" type="int" value="0"/>
                      <property name="rgba1" type="array">
                        <value type="double" value="0.066667"/>
                        <value type="double" value="0.094118"/>
                        <value type="double" value="0.152941"/>
                        <value type="double" value="1.000000"/>
                      </property>
                      <property name="rgba2" type="array">
                        <value type="double" value="0.117647"/>
                        <value type="double" value="0.160784"/>
                        <value type="double" value="0.231373"/>
                        <value type="double" value="1.000000"/>
                      </property>
                    </property>
                  </property>
                </property>
              </property>
              <property name="desktop-icons" type="empty">
                <property name="style" type="int" value="2"/>
                <property name="icon-size" type="uint" value="44"/>
              </property>
            </channel>
        """.trimIndent() + "\n"

        val panelXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <channel name="xfce4-panel" version="1.0">
              <property name="configver" type="int" value="2"/>
              <property name="panels" type="array">
                <value type="int" value="1"/>
                <property name="dark-mode" type="bool" value="true"/>
                <property name="panel-1" type="empty">
                  <property name="position" type="string" value="p=8;x=0;y=0"/>
                  <property name="length" type="uint" value="100"/>
                  <property name="position-locked" type="bool" value="true"/>
                  <property name="icon-size" type="uint" value="22"/>
                  <property name="size" type="uint" value="34"/>
                  <property name="background-style" type="uint" value="0"/>
                  <property name="plugin-ids" type="array">
                    <value type="int" value="1"/>
                    <value type="int" value="2"/>
                    <value type="int" value="3"/>
                    <value type="int" value="4"/>
                    <value type="int" value="5"/>
                    <value type="int" value="6"/>
                  </property>
                </property>
              </property>
              <property name="plugins" type="empty">
                <property name="plugin-1" type="string" value="whiskermenu"/>
                <property name="plugin-2" type="string" value="tasklist">
                  <property name="grouping" type="uint" value="1"/>
                  <property name="show-labels" type="bool" value="true"/>
                  <property name="flat-buttons" type="bool" value="true"/>
                </property>
                <property name="plugin-3" type="string" value="separator">
                  <property name="expand" type="bool" value="true"/>
                  <property name="style" type="uint" value="0"/>
                </property>
                <property name="plugin-4" type="string" value="systray">
                  <property name="square-icons" type="bool" value="true"/>
                </property>
                <property name="plugin-5" type="string" value="clock">
                  <property name="digital-layout" type="uint" value="3"/>
                  <property name="digital-time-format" type="string" value="%H:%M"/>
                </property>
                <property name="plugin-6" type="string" value="actions">
                  <property name="appearance" type="uint" value="0"/>
                </property>
              </property>
            </channel>
        """.trimIndent() + "\n"

        val xfwmTheme = if (uiScale >= 2) {
            val themeName = io.github.wkbin.pocketlx.display.HiDpiXfwmThemeGenerator.THEME_NAME
            io.github.wkbin.pocketlx.display.HiDpiXfwmThemeGenerator.installTheme(
                File(targetDir, "root/.local/share/themes/$themeName/xfwm4")
            )
            val sysThemesDir = File(targetDir, "usr/share/themes")
            if (sysThemesDir.exists()) {
                io.github.wkbin.pocketlx.display.HiDpiXfwmThemeGenerator.installTheme(
                    File(sysThemesDir, "$themeName/xfwm4")
                )
            }
            themeName
        } else {
            "Greybird-dark"
        }
        val xfwmXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <channel name="xfwm4" version="1.0">
              <property name="general" type="empty">
                <property name="theme" type="string" value="$xfwmTheme"/>
                <property name="title_font" type="string" value="Noto Sans CJK SC Bold 10"/>
                <property name="button_layout" type="string" value="O|HMC"/>
                <property name="use_compositing" type="bool" value="true"/>
                <property name="vblank_mode" type="string" value="off"/>
                <property name="frame_opacity" type="int" value="100"/>
                <property name="inactive_opacity" type="int" value="100"/>
                <property name="show_frame_shadow" type="bool" value="true"/>
                <property name="show_popup_shadow" type="bool" value="false"/>
                <property name="workspace_count" type="int" value="2"/>
                <property name="snap_to_border" type="bool" value="true"/>
                <property name="snap_to_windows" type="bool" value="true"/>
                <property name="tile_on_move" type="bool" value="true"/>
                <property name="box_move" type="bool" value="false"/>
                <property name="box_resize" type="bool" value="false"/>
                <property name="titleless_maximize" type="bool" value="false"/>
                <property name="full_width_title" type="bool" value="true"/>
                <property name="placement_mode" type="string" value="center"/>
              </property>
            </channel>
        """.trimIndent() + "\n"

        val userXfconfDir = File(targetDir, "root/.config/xfce4/xfconf/xfce-perchannel-xml")
        if (!userXfconfDir.exists()) userXfconfDir.mkdirs()
        File(userXfconfDir, "xsettings.xml").writeText(xsettingsXml, Charsets.UTF_8)
        File(userXfconfDir, "xfce4-desktop.xml").writeText(desktopXml, Charsets.UTF_8)
        File(userXfconfDir, "xfce4-panel.xml").writeText(panelXml, Charsets.UTF_8)
        File(userXfconfDir, "xfwm4.xml").writeText(xfwmXml, Charsets.UTF_8)

        val etcXfconfDir = File(targetDir, "etc/xdg/xfce4/xfconf/xfce-perchannel-xml")
        if (etcXfconfDir.exists()) {
            File(etcXfconfDir, "xsettings.xml").writeText(xsettingsXml, Charsets.UTF_8)
            File(etcXfconfDir, "xfce4-desktop.xml").writeText(desktopXml, Charsets.UTF_8)
            File(etcXfconfDir, "xfce4-panel.xml").writeText(panelXml, Charsets.UTF_8)
            File(etcXfconfDir, "xfwm4.xml").writeText(xfwmXml, Charsets.UTF_8)
        }

        // Remove invisible GTK3 CSD shadow margins so maximized windows never overflow screen edges or taskbar.
        val gtk3Css = """
            decoration,
            window.csd decoration,
            window.csd > decoration {
                box-shadow: none;
                margin: 0;
            }
        """.trimIndent() + "\n"
        val userGtk3Dir = File(targetDir, "root/.config/gtk-3.0")
        if (!userGtk3Dir.exists()) userGtk3Dir.mkdirs()
        File(userGtk3Dir, "gtk.css").writeText(gtk3Css, Charsets.UTF_8)
    }

    private fun atomicSwapRootfs(stagingDir: File, targetDir: File) {
        val backupDir = File(context.filesDir, "${targetDir.name}.old")
        if (backupDir.exists()) {
            deleteRecursive(backupDir)
        }
        if (targetDir.exists()) {
            if (!targetDir.renameTo(backupDir)) {
                throw IllegalStateException("Failed to move existing rootfs to backup: ${targetDir.absolutePath}")
            }
            if (!stagingDir.renameTo(targetDir)) {
                backupDir.renameTo(targetDir)
                throw IllegalStateException("Failed to rename staging dir to ${targetDir.absolutePath}")
            }
            deleteRecursive(backupDir)
        } else {
            if (!stagingDir.renameTo(targetDir)) {
                throw IllegalStateException("Failed to rename staging dir to ${targetDir.absolutePath}")
            }
        }
    }

    private fun downloadFileResumable(
        urlStr: String,
        dest: File,
        isCancelled: () -> Boolean,
        onBytes: (downloaded: Long, total: Long, bytesPerSecond: Long) -> Unit
    ) {
        val partFile = File(dest.parentFile, "${dest.name}.part")
        val metaFile = File(dest.parentFile, "${dest.name}.meta")
        var attempt = 0
        while (attempt < 2) {
            attempt++
            var existingLen = if (partFile.exists()) partFile.length() else 0L
            val savedMeta = readDownloadMeta(metaFile)

            var conn: HttpURLConnection? = null
            try {
                conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 20_000
                    readTimeout = 60_000
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", "PocketLX/0.2")
                    if (existingLen > 0L) {
                        setRequestProperty("Range", "bytes=$existingLen-")
                    }
                }
                val code = conn.responseCode
                val serverEtag = conn.getHeaderField("ETag")?.trim().orEmpty()
                val savedEtag = savedMeta["etag"].orEmpty()

                if (code == 416) {
                    val contentRange = conn.getHeaderField("Content-Range").orEmpty()
                    val totalFromRange = parseTotalFromContentRange(contentRange)
                    if (totalFromRange != null && existingLen == totalFromRange && existingLen > 0L) {
                        if (dest.exists()) dest.delete()
                        if (!partFile.renameTo(dest)) {
                            throw IllegalStateException("Failed to finalize ${dest.name}")
                        }
                        metaFile.delete()
                        return
                    }
                    // Stale/oversized .part: wipe and retry once from byte 0
                    partFile.delete()
                    metaFile.delete()
                    continue
                }

                if (code !in 200..299) {
                    throw IllegalStateException("HTTP $code downloading $urlStr")
                }

                val isPartial = (code == HttpURLConnection.HTTP_PARTIAL)
                val etagChanged = isPartial && savedEtag.isNotEmpty() && serverEtag.isNotEmpty() && savedEtag != serverEtag
                if (etagChanged) {
                    partFile.delete()
                    metaFile.delete()
                    continue
                }

                val appendMode = isPartial && existingLen > 0L
                if (!appendMode) {
                    existingLen = 0L
                }

                val totalBytes = if (isPartial) {
                    parseTotalFromContentRange(conn.getHeaderField("Content-Range").orEmpty())
                        ?: (existingLen + conn.contentLengthLong.coerceAtLeast(0L))
                } else {
                    conn.contentLengthLong.coerceAtLeast(0L)
                }

                writeDownloadMeta(metaFile, serverEtag, totalBytes)

                var downloaded = existingLen
                val t0 = System.nanoTime()
                var sessionBytes = 0L
                var lastReportNs = t0

                conn.inputStream.use { input ->
                    FileOutputStream(partFile, appendMode).use { output ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            if (isCancelled()) {
                                throw InterruptedIOException("Download paused/cancelled")
                            }
                            val n = input.read(buf)
                            if (n <= 0) break
                            output.write(buf, 0, n)
                            downloaded += n
                            sessionBytes += n

                            val now = System.nanoTime()
                            if (now - lastReportNs >= 150_000_000L || (totalBytes > 0L && downloaded >= totalBytes)) {
                                lastReportNs = now
                                val elapsedNs = (now - t0).coerceAtLeast(1L)
                                val bps = (sessionBytes * 1_000_000_000L) / elapsedNs
                                onBytes(downloaded, totalBytes, bps)
                            }
                        }
                    }
                }

                if (totalBytes > 0L && downloaded < totalBytes) {
                    throw IllegalStateException("Incomplete download: $downloaded / $totalBytes bytes")
                }

                if (dest.exists()) dest.delete()
                if (!partFile.renameTo(dest)) {
                    throw IllegalStateException("Failed to rename ${partFile.path} to ${dest.path}")
                }
                metaFile.delete()
                return
            } finally {
                conn?.disconnect()
            }
        }
        throw IllegalStateException("Failed to download $urlStr after retry")
    }

    private fun parseTotalFromContentRange(header: String): Long? {
        val slash = header.lastIndexOf('/')
        if (slash < 0 || slash + 1 >= header.length) return null
        return header.substring(slash + 1).trim().toLongOrNull()
    }

    private fun readDownloadMeta(metaFile: File): Map<String, String> {
        if (!metaFile.exists()) return emptyMap()
        return try {
            metaFile.readLines(Charsets.UTF_8)
                .mapNotNull { line ->
                    val eq = line.indexOf('=')
                    if (eq > 0) line.substring(0, eq) to line.substring(eq + 1) else null
                }.toMap()
        } catch (_: Throwable) {
            emptyMap()
        }
    }

    private fun writeDownloadMeta(metaFile: File, etag: String, totalBytes: Long) {
        try {
            metaFile.writeText("etag=$etag\ntotal=$totalBytes\n", Charsets.UTF_8)
        } catch (_: Throwable) {
        }
    }

    private fun downloadFile(urlStr: String, dest: File, onPercent: (Int) -> Unit) {
        val tmp = File(dest.parentFile, "${dest.name}.part")
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 20_000
                readTimeout = 60_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "PocketLX/0.1")
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("HTTP $code downloading $urlStr")
            }
            val total = conn.contentLengthLong
            var readTotal = 0L
            var lastPct = -1
            conn.inputStream.use { input ->
                FileOutputStream(tmp).use { output ->
                    val buf = ByteArray(32 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        output.write(buf, 0, n)
                        readTotal += n
                        if (total > 0) {
                            val pct = ((readTotal * 100L) / total).toInt().coerceIn(0, 100)
                            if (pct != lastPct) {
                                lastPct = pct
                                onPercent(pct)
                            }
                        }
                    }
                }
            }
            if (dest.exists()) dest.delete()
            if (!tmp.renameTo(dest)) {
                throw IllegalStateException("Failed to rename ${tmp.path} to ${dest.path}")
            }
        } finally {
            conn?.disconnect()
            if (tmp.exists()) tmp.delete()
        }
    }

    private data class HardLink(val target: String, val linkPath: String)

    private fun extractTar(input: InputStream, destRoot: File) {
        val header = ByteArray(512)
        val buf = ByteArray(32 * 1024)
        var pendingLongName: String? = null
        var pendingLongLink: String? = null
        var pendingPaxPath: String? = null
        var pendingPaxLink: String? = null
        val deferredHardLinks = mutableListOf<HardLink>()

        while (true) {
            if (!readFully(input, header, 512)) break
            if (isAllZero(header)) break

            val rawName = readTarString(header, 0, 100)
            val mode = readTarOctal(header, 100, 8).toInt()
            val size = readTarOctal(header, 124, 12)
            val typeFlag = header[156].toInt().toChar()
            val rawLink = readTarString(header, 157, 100)
            val magic = readTarString(header, 257, 6)
            val prefix = if (magic.startsWith("ustar")) readTarString(header, 345, 155) else ""

            val defaultName = if (prefix.isNotEmpty()) "$prefix/$rawName" else rawName
            val paddedSkip = (512L - (size % 512L)) % 512L

            when (typeFlag) {
                'L' -> {
                    val data = readExactBytes(input, size.toInt())
                    skipFully(input, paddedSkip)
                    pendingLongName = String(data, Charsets.UTF_8).trimEnd('\u0000', '\n')
                    continue
                }
                'K' -> {
                    val data = readExactBytes(input, size.toInt())
                    skipFully(input, paddedSkip)
                    pendingLongLink = String(data, Charsets.UTF_8).trimEnd('\u0000', '\n')
                    continue
                }
                'x', 'g' -> {
                    val data = readExactBytes(input, size.toInt())
                    skipFully(input, paddedSkip)
                    val pax = parsePax(String(data, Charsets.UTF_8))
                    if (typeFlag == 'x') {
                        pax["path"]?.let { pendingPaxPath = it }
                        pax["linkpath"]?.let { pendingPaxLink = it }
                    }
                    continue
                }
            }

            val entryName = sanitizeRelPath(pendingPaxPath ?: pendingLongName ?: defaultName)
            val linkTarget = pendingPaxLink ?: pendingLongLink ?: rawLink
            pendingLongName = null
            pendingLongLink = null
            pendingPaxPath = null
            pendingPaxLink = null

            if (entryName.isEmpty()) {
                skipFully(input, size + paddedSkip)
                continue
            }

            val outFile = File(destRoot, entryName)
            val rootPrefix = destRoot.path.trimEnd('/') + "/"
            if (!outFile.path.startsWith(rootPrefix)) {
                skipFully(input, size + paddedSkip)
                continue
            }

            when (typeFlag) {
                '5' -> {
                    outFile.mkdirs()
                    skipFully(input, size + paddedSkip)
                    tryChmod(outFile.path, (mode and 0x1FF) or 0x1C0) // ensure owner rwx
                }
                '2' -> {
                    outFile.parentFile?.mkdirs()
                    skipFully(input, size + paddedSkip)
                    tryDelete(outFile)
                    try {
                        Os.symlink(linkTarget, outFile.path)
                    } catch (e: Throwable) {
                        Log.w(TAG, "symlink failed $entryName -> $linkTarget: ${e.message}")
                    }
                }
                '1' -> {
                    outFile.parentFile?.mkdirs()
                    skipFully(input, size + paddedSkip)
                    val cleanTarget = sanitizeRelPath(linkTarget)
                    if (cleanTarget.isNotEmpty()) {
                        deferredHardLinks.add(HardLink(File(destRoot, cleanTarget).path, outFile.path))
                    }
                }
                '0', '\u0000' -> {
                    outFile.parentFile?.mkdirs()
                    tryDelete(outFile)
                    FileOutputStream(outFile).use { fos ->
                        var remaining = size
                        while (remaining > 0) {
                            val toRead = minOf(remaining, buf.size.toLong()).toInt()
                            val n = input.read(buf, 0, toRead)
                            if (n <= 0) throw IllegalStateException("Unexpected EOF in tar entry $entryName")
                            fos.write(buf, 0, n)
                            remaining -= n
                        }
                    }
                    skipFully(input, paddedSkip)
                    tryChmod(outFile.path, (mode and 0x1FF) or 0x180) // preserve exec, ensure owner rw
                }
                else -> {
                    // Device nodes, FIFOs, etc. cannot be created without root; skip safely.
                    skipFully(input, size + paddedSkip)
                }
            }
        }

        for (hl in deferredHardLinks) {
            try {
                tryDelete(File(hl.linkPath))
                Os.link(hl.target, hl.linkPath)
            } catch (e: Throwable) {
                Log.w(TAG, "hardlink failed ${hl.linkPath} -> ${hl.target}: ${e.message}")
            }
        }
    }

    private fun ensureStandardDirsAndConfig() {
        val dirs = listOf("tmp", "root", "dev", "dev/shm", "proc", "sys", "etc", "var/tmp")
        for (d in dirs) {
            val f = File(rootfsDir, d)
            if (!f.exists()) f.mkdirs()
        }
        tryChmod(File(rootfsDir, "tmp").path, 0b111_111_111)
        tryChmod(File(rootfsDir, "dev/shm").path, 0b111_111_111)

        File(rootfsDir, "etc/resolv.conf").writeText(
            "nameserver 8.8.8.8\nnameserver 1.1.1.1\n"
        )
        File(rootfsDir, "etc/hostname").writeText("pocketlx\n")
    }

    private fun sanitizeRelPath(raw: String): String {
        var s = raw.replace('\\', '/')
        while (s.startsWith("./")) s = s.substring(2)
        s = s.trimStart('/')
        val parts = s.split('/').filter { it.isNotEmpty() && it != "." }
        if (parts.any { it == ".." }) return ""
        return parts.joinToString("/")
    }

    private fun parsePax(text: String): Map<String, String> {
        val map = mutableMapOf<String, String>()
        var idx = 0
        while (idx < text.length) {
            val space = text.indexOf(' ', idx)
            if (space <= idx) break
            val recLen = text.substring(idx, space).toIntOrNull() ?: break
            val end = (idx + recLen).coerceAtMost(text.length)
            val kv = text.substring(space + 1, end).trimEnd('\n')
            val eq = kv.indexOf('=')
            if (eq > 0) {
                map[kv.substring(0, eq)] = kv.substring(eq + 1)
            }
            idx = end
        }
        return map
    }

    private fun tryChmod(path: String, mode: Int) {
        try {
            Os.chmod(path, mode)
        } catch (_: Throwable) {
        }
    }

    private fun tryDelete(f: File) {
        try {
            Os.remove(f.path)
        } catch (_: Throwable) {
        }
    }

    private fun deleteRecursive(file: File) {
        try {
            val st = Os.lstat(file.path)
            val isDir = (st.st_mode and 0xF000) == 0x4000
            if (isDir) {
                file.listFiles()?.forEach { deleteRecursive(it) }
            }
            Os.remove(file.path)
        } catch (_: Throwable) {
        }
    }

    private fun readFully(input: InputStream, buf: ByteArray, len: Int): Boolean {
        var off = 0
        while (off < len) {
            val n = input.read(buf, off, len - off)
            if (n < 0) return off > 0
            if (n == 0) continue
            off += n
        }
        return true
    }

    private fun readExactBytes(input: InputStream, len: Int): ByteArray {
        val buf = ByteArray(len)
        readFully(input, buf, len)
        return buf
    }

    private fun skipFully(input: InputStream, count: Long) {
        var remaining = count
        val sink = ByteArray(4096)
        while (remaining > 0) {
            val skipped = input.skip(remaining)
            if (skipped > 0) {
                remaining -= skipped
            } else {
                val n = input.read(sink, 0, minOf(remaining, sink.size.toLong()).toInt())
                if (n <= 0) break
                remaining -= n
            }
        }
    }

    private fun isAllZero(buf: ByteArray): Boolean {
        for (b in buf) if (b.toInt() != 0) return false
        return true
    }

    private fun readTarString(buf: ByteArray, off: Int, len: Int): String {
        var end = off
        val max = off + len
        while (end < max && buf[end].toInt() != 0) end++
        return String(buf, off, end - off, Charsets.UTF_8)
    }

    private fun readTarOctal(buf: ByteArray, off: Int, len: Int): Long {
        var result = 0L
        val max = off + len
        var i = off
        while (i < max && (buf[i].toInt() == 0 || buf[i] == ' '.code.toByte())) i++
        while (i < max) {
            val b = buf[i].toInt()
            if (b == 0 || b == ' '.code) break
            if (b in '0'.code..'7'.code) {
                result = (result shl 3) or (b - '0'.code).toLong()
            }
            i++
        }
        return result
    }
}
