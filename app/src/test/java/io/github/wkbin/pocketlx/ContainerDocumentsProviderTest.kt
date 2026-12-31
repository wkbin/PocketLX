package io.github.wkbin.pocketlx

import io.github.wkbin.pocketlx.storage.ContainerDocumentsProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ContainerDocumentsProviderTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun encodesAndDecodesDocumentIdsAndRejectsTraversal() {
        val encoded = ContainerDocumentsProvider.encodeDocumentId("ub-12345678", "/root/hello.txt")
        assertEquals("ub-12345678:root/hello.txt", encoded)

        val decoded = ContainerDocumentsProvider.decodeDocumentId(encoded)
        assertEquals("ub-12345678" to "root/hello.txt", decoded)

        assertNull(ContainerDocumentsProvider.decodeDocumentId("ub-12345678:../etc/passwd"))
        assertNull(ContainerDocumentsProvider.decodeDocumentId("bad/id:root"))
        assertNull(ContainerDocumentsProvider.decodeDocumentId("missing-sep"))
    }

    @Test
    fun resolveSafeFileBlocksPathsOutsideRootfs() {
        val rootfs = tmp.newFolder("rootfs")
        val inside = File(rootfs, "root/note.txt").apply {
            parentFile?.mkdirs()
            writeText("ok")
        }
        assertNotNull(ContainerDocumentsProvider.resolveSafeFile(rootfs, "root/note.txt"))
        assertEquals(inside.canonicalFile, ContainerDocumentsProvider.resolveSafeFile(rootfs, "root/note.txt"))
        assertNull(ContainerDocumentsProvider.resolveSafeFile(rootfs, "../outside.txt"))
        assertNull(ContainerDocumentsProvider.resolveSafeFile(rootfs, "root/../../etc/passwd"))
    }
}
