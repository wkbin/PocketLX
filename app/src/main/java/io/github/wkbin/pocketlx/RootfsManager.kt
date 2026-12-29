package io.github.wkbin.pocketlx

import android.content.Context
import android.system.Os
import android.util.Log
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream

class RootfsManager(private val context: Context) {

    companion object {
        private const val TAG = "PocketLX"
        const val ALPINE_VERSION = "3.21.3"
        const val ALPINE_URL =
            "https://dl-cdn.alpinelinux.org/alpine/v3.21/releases/aarch64/alpine-minirootfs-$ALPINE_VERSION-aarch64.tar.gz"
    }

    val rootfsDir: File
        get() = File(context.filesDir, "rootfs")

    val loaderFile: File
        get() = File(context.applicationInfo.nativeLibraryDir, "liblxloader.so")

    fun isInstalled(): Boolean {
        val ldMusl = File(rootfsDir, "lib/ld-musl-aarch64.so.1")
        val busybox = File(rootfsDir, "bin/busybox")
        return ldMusl.exists() && busybox.exists()
    }

    fun installAlpine(
        onProgress: (stage: String, percent: Int) -> Unit
    ) {
        val tarFile = File(context.cacheDir, "alpine-minirootfs-$ALPINE_VERSION-aarch64.tar.gz")
        if (!tarFile.exists() || tarFile.length() < 1_000_000L) {
            onProgress("Downloading Alpine $ALPINE_VERSION (aarch64)...", 0)
            downloadFile(ALPINE_URL, tarFile) { pct ->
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
