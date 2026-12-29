package io.github.wkbin.pocketlx

import android.system.Os
import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class ZstdTarExtractorInstrumentedTest {

    private lateinit var workDir: File

    // Real zstd-compressed tar archive containing:
    //   1. etc/hello.txt      (0644, "hello pocketlx zstd\n")
    //   2. bin/run.sh         (0755, "#!/bin/sh\necho EXEC_OK\n")
    //   3. bin/sh_link        (symlink -> "run.sh")
    //   4. etc/hello_hard.txt (hardlink -> "etc/hello.txt")
    //   5. ../escape.txt      (malicious traversal entry -> must be blocked)
    private val sampleTarZstBase64 =
        "KLUv/WAAJ0UHANKJIR1QqTwIEx4GvMMnlAcZPQT3iwV227+Xl1OumUwOU74oQpAstCaUQx0YFAphOeKDV2Ksvq61" +
            "x1zKeTQTgytkHh98zx/IybWg1IQuKIuwvQtrBwjMKOfPGKdj3SBqcpDD8NVs3WBV3vexkcT83ydma8qf+cvj" +
            "HwL/3xFE/v/7rnaLcr7Y2X0DISDAAiIJperVk30YQ3VChB6g9PijQABVUhvADIxgEKSpA0oR/AEiiAWaE0z8" +
            "IDGAjqDoLAAagHMDrtWAqxujvstiAMdgbwXWyUOHqv1XAHNRB9Dz9gscYBoEHo6ZgBI="

    @Before
    fun setUp() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        workDir = File(ctx.cacheDir, "zstd_tar_test_${System.nanoTime()}").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        workDir.deleteRecursively()
    }

    @Test
    fun extractsFilesExecutableSymlinkHardlinkBlocksTraversalAndFiresProgress() {
        val archiveBytes = Base64.decode(sampleTarZstBase64, Base64.DEFAULT)
        val archiveFile = File(workDir, "sample.tar.zst").apply { writeBytes(archiveBytes) }
        val outerDir = File(workDir, "sandbox").apply { mkdirs() }
        val destDir = File(outerDir, "rootfs").apply { mkdirs() }

        val progressEvents = mutableListOf<Pair<Long, Long>>()
        val rc = PocketLxZstdNative.nativeExtractTarZst(
            archivePath = archiveFile.absolutePath,
            destDir = destDir.absolutePath,
            progressCallback = PocketLxZstdNative.ProgressListener { bytesRead, totalBytes ->
                progressEvents.add(bytesRead to totalBytes)
            }
        )

        assertEquals("nativeExtractTarZst should succeed", 0, rc)
        assertTrue("Progress callback should fire", progressEvents.isNotEmpty())
        val lastProgress = progressEvents.last()
        assertEquals(archiveBytes.size.toLong(), lastProgress.first)
        assertEquals(archiveBytes.size.toLong(), lastProgress.second)

        val helloFile = File(destDir, "etc/hello.txt")
        assertTrue("etc/hello.txt should exist", helloFile.exists())
        assertEquals("hello pocketlx zstd\n", helloFile.readText(Charsets.UTF_8))

        val scriptFile = File(destDir, "bin/run.sh")
        assertTrue("bin/run.sh should exist", scriptFile.exists())
        assertEquals("#!/bin/sh\necho EXEC_OK\n", scriptFile.readText(Charsets.UTF_8))
        val scriptStat = Os.lstat(scriptFile.absolutePath)
        assertTrue("bin/run.sh should have executable bit", (scriptStat.st_mode and 0b001_000_000) != 0)
        assertTrue("bin/run.sh should be executable", scriptFile.canExecute())

        val symlinkFile = File(destDir, "bin/sh_link")
        val symStat = Os.lstat(symlinkFile.absolutePath)
        assertTrue("bin/sh_link should be a symlink", (symStat.st_mode and 0xF000) == 0xA000)
        assertEquals("run.sh", Os.readlink(symlinkFile.absolutePath))

        val hardlinkFile = File(destDir, "etc/hello_hard.txt")
        assertTrue("etc/hello_hard.txt should exist", hardlinkFile.exists())
        assertEquals("hello pocketlx zstd\n", hardlinkFile.readText(Charsets.UTF_8))

        val escapedFile = File(outerDir, "escape.txt")
        assertFalse("Path traversal ../escape.txt must NOT escape destDir", escapedFile.exists())
        assertFalse(
            "Path traversal ../escape.txt must NOT be written in destDir",
            File(destDir, "escape.txt").exists()
        )
    }

    @Test
    fun corruptedTruncatedAndMissingArchivesReturnNegativeErrorCodes() {
        val destDir = File(workDir, "err_dest").apply { mkdirs() }

        val corruptFile = File(workDir, "corrupt.tar.zst").apply {
            writeBytes("not a valid zstd stream".toByteArray(Charsets.UTF_8))
        }
        val corruptRc = PocketLxZstdNative.nativeExtractTarZst(
            archivePath = corruptFile.absolutePath,
            destDir = destDir.absolutePath,
            progressCallback = null
        )
        assertTrue("Corrupt .zst must return negative error code, got $corruptRc", corruptRc < 0)

        val validBytes = Base64.decode(sampleTarZstBase64, Base64.DEFAULT)
        val truncatedFile = File(workDir, "truncated.tar.zst").apply {
            writeBytes(validBytes.copyOf(validBytes.size - 16))
        }
        val truncRc = PocketLxZstdNative.nativeExtractTarZst(
            archivePath = truncatedFile.absolutePath,
            destDir = destDir.absolutePath,
            progressCallback = null
        )
        assertTrue("Truncated .zst must return negative error code, got $truncRc", truncRc < 0)

        val missingRc = PocketLxZstdNative.nativeExtractTarZst(
            archivePath = File(workDir, "missing.tar.zst").absolutePath,
            destDir = destDir.absolutePath,
            progressCallback = null
        )
        assertTrue("Missing archive must return negative error code, got $missingRc", missingRc < 0)

        val emptyFile = File(workDir, "empty.tar.zst").apply { writeBytes(ByteArray(0)) }
        val emptyRc = PocketLxZstdNative.nativeExtractTarZst(
            archivePath = emptyFile.absolutePath,
            destDir = destDir.absolutePath,
            progressCallback = null
        )
        assertTrue("0-byte empty .tar.zst must return negative error code, got $emptyRc", emptyRc < 0)
    }
}
