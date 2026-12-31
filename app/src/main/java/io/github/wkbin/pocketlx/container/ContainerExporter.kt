package io.github.wkbin.pocketlx.container

import android.system.Os
import android.system.OsConstants
import io.github.wkbin.pocketlx.RootfsManager
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.util.zip.GZIPOutputStream

object ContainerExporter {

    private val SKIP_PREFIXES = listOf(
        "proc/",
        "sys/",
        "dev/pts/",
        "mnt/sdcard/"
    )

    private val SKIP_EXACT = setOf(
        "tmp/wayland-0",
        "tmp/wayland-0.lock",
        "tmp/.pocketlx_gpu",
        "tmp/.pocketlx_pulse",
        "tmp/pocketlx_session.log",
        "tmp/.X0-lock"
    )

    fun exportToTarGz(
        rootfsDir: File,
        outStream: OutputStream,
        isCancelled: () -> Boolean = { false },
        onProgress: (RootfsManager.TransferProgress) -> Unit = {}
    ): Long {
        val rootPath = rootfsDir.canonicalPath.trimEnd(File.separatorChar)
        val buf = ByteArray(64 * 1024)
        var bytesWritten = 0L
        var filesCount = 0
        val startNs = System.nanoTime()

        GZIPOutputStream(BufferedOutputStream(outStream, 64 * 1024)).use { gz ->
            fun walk(dir: File) {
                val children = dir.listFiles() ?: return
                children.sortBy { it.name }
                for (child in children) {
                    if (isCancelled()) throw InterruptedIOException("Export cancelled")
                    val rel = relativePath(rootPath, child) ?: continue
                    if (shouldSkip(rel)) continue

                    val st = runCatching { Os.lstat(child.path) }.getOrNull() ?: continue
                    val mode = st.st_mode and 0x1FF
                    when {
                        OsConstants.S_ISLNK(st.st_mode) -> {
                            val linkTarget = runCatching { Os.readlink(child.path) }.getOrNull() ?: continue
                            writeTarEntryHeader(gz, rel, '2', mode or 0x1FF, 0L, st.st_mtime, linkTarget)
                            filesCount++
                        }
                        OsConstants.S_ISDIR(st.st_mode) -> {
                            val dirName = if (rel.endsWith("/")) rel else "$rel/"
                            writeTarEntryHeader(gz, dirName, '5', mode or 0x1C0, 0L, st.st_mtime, "")
                            walk(child)
                        }
                        OsConstants.S_ISREG(st.st_mode) -> {
                            val size = st.st_size.coerceAtLeast(0L)
                            writeTarEntryHeader(gz, rel, '0', mode or 0x180, size, st.st_mtime, "")
                            FileInputStream(child).use { fis ->
                                var remaining = size
                                while (remaining > 0L) {
                                    if (isCancelled()) throw InterruptedIOException("Export cancelled")
                                    val toRead = minOf(remaining, buf.size.toLong()).toInt()
                                    val n = fis.read(buf, 0, toRead)
                                    if (n <= 0) break
                                    gz.write(buf, 0, n)
                                    remaining -= n
                                    bytesWritten += n
                                }
                                if (remaining > 0L) {
                                    val pad = ByteArray(minOf(remaining, 4096L).toInt())
                                    while (remaining > 0L) {
                                        val chunk = minOf(remaining, pad.size.toLong()).toInt()
                                        gz.write(pad, 0, chunk)
                                        remaining -= chunk
                                    }
                                }
                            }
                            val padLen = ((512L - (size % 512L)) % 512L).toInt()
                            if (padLen > 0) gz.write(ByteArray(padLen))
                            filesCount++
                            if (filesCount % 200 == 0) {
                                val elapsedNs = (System.nanoTime() - startNs).coerceAtLeast(1L)
                                val bps = (bytesWritten * 1_000_000_000L) / elapsedNs
                                onProgress(
                                    RootfsManager.TransferProgress(
                                        stage = "$filesCount files",
                                        percent = 50,
                                        bytesProcessed = bytesWritten,
                                        totalBytes = 0L,
                                        bytesPerSecond = bps
                                    )
                                )
                            }
                        }
                        else -> {
                            // Skip Unix sockets, FIFOs, block/char device nodes
                        }
                    }
                }
            }

            if (rootfsDir.exists() && rootfsDir.isDirectory) {
                walk(rootfsDir)
            }
            // Write two 512-byte EOF zero blocks
            gz.write(ByteArray(1024))
            gz.finish()
        }
        onProgress(
            RootfsManager.TransferProgress(
                stage = "Done",
                percent = 100,
                bytesProcessed = bytesWritten,
                totalBytes = bytesWritten,
                bytesPerSecond = 0L
            )
        )
        return bytesWritten
    }

    internal fun shouldSkip(relPath: String): Boolean {
        if (relPath in SKIP_EXACT) return true
        if (relPath == "proc" || relPath == "sys") return false
        for (p in SKIP_PREFIXES) {
            if (relPath.startsWith(p)) return true
        }
        if (relPath.startsWith("tmp/.X11-unix/")) return true
        if (relPath.startsWith("dev/shm/.sysvshm_")) return true
        return false
    }

    private fun relativePath(rootCanonical: String, file: File): String? {
        val full = file.path
        val prefix = "$rootCanonical/"
        return if (full.startsWith(prefix)) full.substring(prefix.length) else null
    }

    private fun writeTarEntryHeader(
        out: OutputStream,
        rawName: String,
        typeFlag: Char,
        mode: Int,
        size: Long,
        mtimeSec: Long,
        rawLink: String
    ) {
        val nameBytes = rawName.toByteArray(Charsets.UTF_8)
        if (nameBytes.size > 100) {
            writeGnuLongBlock(out, 'L', nameBytes)
        }
        val linkBytes = rawLink.toByteArray(Charsets.UTF_8)
        if (linkBytes.size > 100) {
            writeGnuLongBlock(out, 'K', linkBytes)
        }

        val header = ByteArray(512)
        val nCopy = minOf(nameBytes.size, 100)
        System.arraycopy(nameBytes, 0, header, 0, nCopy)
        writeOctal(header, 100, 8, mode.toLong())
        writeOctal(header, 108, 8, 0L) // uid
        writeOctal(header, 116, 8, 0L) // gid
        writeOctal(header, 124, 12, size)
        writeOctal(header, 136, 12, mtimeSec.coerceAtLeast(0L))
        // Checksum field filled with spaces during computation
        for (i in 148 until 156) header[i] = ' '.code.toByte()
        header[156] = typeFlag.code.toByte()
        if (linkBytes.isNotEmpty()) {
            val lCopy = minOf(linkBytes.size, 100)
            System.arraycopy(linkBytes, 0, header, 157, lCopy)
        }
        val magic = "ustar\u000000".toByteArray(Charsets.US_ASCII)
        System.arraycopy(magic, 0, header, 257, magic.size)

        var sum = 0L
        for (b in header) sum += (b.toInt() and 0xFF)
        val cksum = String.format("%06o\u0000 ", sum).toByteArray(Charsets.US_ASCII)
        System.arraycopy(cksum, 0, header, 148, 8)
        out.write(header)
    }

    private fun writeGnuLongBlock(out: OutputStream, typeFlag: Char, data: ByteArray) {
        val payloadLen = data.size + 1 // trailing NUL
        val header = ByteArray(512)
        val name = "././@LongLink".toByteArray(Charsets.US_ASCII)
        System.arraycopy(name, 0, header, 0, name.size)
        writeOctal(header, 100, 8, 0L)
        writeOctal(header, 108, 8, 0L)
        writeOctal(header, 116, 8, 0L)
        writeOctal(header, 124, 12, payloadLen.toLong())
        writeOctal(header, 136, 12, 0L)
        for (i in 148 until 156) header[i] = ' '.code.toByte()
        header[156] = typeFlag.code.toByte()
        val magic = "ustar  \u0000".toByteArray(Charsets.US_ASCII)
        System.arraycopy(magic, 0, header, 257, magic.size)
        var sum = 0L
        for (b in header) sum += (b.toInt() and 0xFF)
        val cksum = String.format("%06o\u0000 ", sum).toByteArray(Charsets.US_ASCII)
        System.arraycopy(cksum, 0, header, 148, 8)
        out.write(header)
        out.write(data)
        out.write(0)
        val pad = (512 - (payloadLen % 512)) % 512
        if (pad > 0) out.write(ByteArray(pad))
    }

    private fun writeOctal(header: ByteArray, offset: Int, length: Int, value: Long) {
        val s = String.format("%0${length - 1}o", value)
        val bytes = s.toByteArray(Charsets.US_ASCII)
        val start = offset + (length - 1 - bytes.size).coerceAtLeast(0)
        System.arraycopy(bytes, 0, header, start, minOf(bytes.size, length - 1))
        header[offset + length - 1] = 0
    }
}
