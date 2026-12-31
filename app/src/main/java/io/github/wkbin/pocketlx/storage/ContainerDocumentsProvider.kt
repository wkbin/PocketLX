package io.github.wkbin.pocketlx.storage

import android.database.Cursor
import android.database.MatrixCursor
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import android.system.Os
import android.system.OsConstants
import android.webkit.MimeTypeMap
import io.github.wkbin.pocketlx.R
import io.github.wkbin.pocketlx.container.ContainerStore
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.Locale

class ContainerDocumentsProvider : DocumentsProvider() {

    companion object {
        const val AUTHORITY_SUFFIX = ".documents"
        private const val DOC_ID_SEP = ":"

        private val DEFAULT_ROOT_PROJECTION = arrayOf(
            Root.COLUMN_ROOT_ID,
            Root.COLUMN_FLAGS,
            Root.COLUMN_ICON,
            Root.COLUMN_TITLE,
            Root.COLUMN_SUMMARY,
            Root.COLUMN_DOCUMENT_ID
        )

        private val DEFAULT_DOCUMENT_PROJECTION = arrayOf(
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_MIME_TYPE,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_LAST_MODIFIED,
            Document.COLUMN_FLAGS,
            Document.COLUMN_SIZE
        )

        fun authority(packageName: String): String = "$packageName$AUTHORITY_SUFFIX"

        fun encodeDocumentId(containerId: String, relPath: String): String {
            val clean = sanitizeRelPath(relPath)
            return if (clean.isEmpty()) "$containerId$DOC_ID_SEP" else "$containerId$DOC_ID_SEP$clean"
        }

        fun decodeDocumentId(documentId: String): Pair<String, String>? {
            val idx = documentId.indexOf(DOC_ID_SEP)
            if (idx <= 0) return null
            val containerId = documentId.substring(0, idx).trim()
            if (containerId.isEmpty() || containerId.length > 32) return null
            if (!containerId.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_' }) {
                return null
            }
            val rawRel = documentId.substring(idx + 1)
            val segments = rawRel.replace('\\', '/').split('/')
            if (segments.any { it == ".." }) return null
            val cleanRel = segments.filter { it.isNotEmpty() && it != "." }.joinToString("/")
            return containerId to cleanRel
        }

        fun sanitizeRelPath(raw: String): String {
            val segments = raw.replace('\\', '/').split('/')
            if (segments.any { it == ".." }) return ""
            return segments.filter { it.isNotEmpty() && it != "." }.joinToString("/")
        }

        fun resolveSafeFile(rootfsDir: File, relPath: String, allowCreateLeaf: Boolean = false): File? {
            val rootCanonical = try {
                rootfsDir.canonicalFile
            } catch (_: IOException) {
                return null
            }
            val rootPrefix = rootCanonical.path.trimEnd(File.separatorChar) + File.separatorChar
            val clean = relPath.replace('\\', '/').trimStart('/')
            if (clean.isEmpty()) return rootCanonical
            val parts = clean.split('/')
            if (parts.any { it == ".." || it.contains('\u0000') }) return null
            val candidate = File(rootCanonical, parts.filter { it.isNotEmpty() && it != "." }.joinToString(File.separator))
            return try {
                val targetCanonical = if (allowCreateLeaf && !candidate.exists()) {
                    val parentCanonical = candidate.parentFile?.canonicalFile ?: return null
                    if (parentCanonical != rootCanonical && !parentCanonical.path.startsWith(rootPrefix)) {
                        return null
                    }
                    File(parentCanonical, candidate.name)
                } else {
                    candidate.canonicalFile
                }
                if (targetCanonical == rootCanonical || targetCanonical.path.startsWith(rootPrefix)) {
                    targetCanonical
                } else {
                    null
                }
            } catch (_: IOException) {
                null
            }
        }
    }

    private val store: ContainerStore by lazy {
        ContainerStore(requireNotNull(context))
    }

    override fun onCreate(): Boolean = true

    override fun queryRoots(projection: Array<out String>?): Cursor {
        val result = MatrixCursor(projection ?: DEFAULT_ROOT_PROJECTION)
        val ctx = context ?: return result
        runCatching { store.migrateLegacyIfNeeded() }
        val containers = store.listContainers()
        for (c in containers) {
            val rootDocId = encodeDocumentId(c.id, "")
            val row = result.newRow()
            row.add(Root.COLUMN_ROOT_ID, c.id)
            row.add(Root.COLUMN_FLAGS, Root.FLAG_SUPPORTS_CREATE or Root.FLAG_SUPPORTS_IS_CHILD or Root.FLAG_LOCAL_ONLY)
            row.add(Root.COLUMN_ICON, R.mipmap.ic_launcher)
            row.add(Root.COLUMN_TITLE, "PocketLX · ${c.name}")
            row.add(Root.COLUMN_SUMMARY, c.localizedSubtitle(ctx))
            row.add(Root.COLUMN_DOCUMENT_ID, rootDocId)
        }
        return result
    }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor {
        val result = MatrixCursor(projection ?: DEFAULT_DOCUMENT_PROJECTION)
        val (containerId, relPath) = decodeDocumentId(documentId)
            ?: throw FileNotFoundException("Invalid documentId: $documentId")
        val rootfs = store.rootfsDir(containerId)
        val file = resolveSafeFile(rootfs, relPath)
            ?: throw FileNotFoundException("Blocked or invalid path: $documentId")
        if (!file.exists()) throw FileNotFoundException("Not found: $documentId")
        val displayOverride = if (relPath.isEmpty()) {
            store.getContainer(containerId)?.name ?: containerId
        } else null
        includeFile(result, containerId, rootfs, file, displayOverride)
        return result
    }

    override fun queryChildDocuments(
        parentDocumentId: String,
        projection: Array<out String>?,
        sortOrder: String?
    ): Cursor {
        val result = MatrixCursor(projection ?: DEFAULT_DOCUMENT_PROJECTION)
        val (containerId, relPath) = decodeDocumentId(parentDocumentId)
            ?: throw FileNotFoundException("Invalid parent: $parentDocumentId")
        val rootfs = store.rootfsDir(containerId)
        val parent = resolveSafeFile(rootfs, relPath)
            ?: throw FileNotFoundException("Blocked parent: $parentDocumentId")
        if (!parent.exists() || !parent.isDirectory) return result

        val children = parent.listFiles() ?: return result
        children.sortedWith(compareBy<File>({ !it.isDirectory }, { it.name.lowercase(Locale.US) }))
            .forEach { child ->
                if (!isRegularOrDir(child)) return@forEach
                includeFile(result, containerId, rootfs, child, null)
            }
        return result
    }

    override fun openDocument(
        documentId: String,
        mode: String,
        signal: CancellationSignal?
    ): ParcelFileDescriptor {
        val (containerId, relPath) = decodeDocumentId(documentId)
            ?: throw FileNotFoundException("Invalid documentId: $documentId")
        val rootfs = store.rootfsDir(containerId)
        val file = resolveSafeFile(rootfs, relPath)
            ?: throw FileNotFoundException("Blocked path: $documentId")
        if (!file.exists() && !mode.contains('w')) {
            throw FileNotFoundException("Not found: $documentId")
        }
        val pfdMode = ParcelFileDescriptor.parseMode(mode)
        return ParcelFileDescriptor.open(file, pfdMode)
    }

    override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String {
        val (containerId, relPath) = decodeDocumentId(parentDocumentId)
            ?: throw FileNotFoundException("Invalid parent: $parentDocumentId")
        val safeName = displayName.trim()
        if (safeName.isEmpty() || safeName.contains('/') || safeName.contains('\\') || safeName == "." || safeName == "..") {
            throw FileNotFoundException("Invalid file name: $displayName")
        }
        val rootfs = store.rootfsDir(containerId)
        val parent = resolveSafeFile(rootfs, relPath)
            ?: throw FileNotFoundException("Invalid parent directory")
        val targetRel = if (relPath.isEmpty()) safeName else "$relPath/$safeName"
        val target = resolveSafeFile(rootfs, targetRel, allowCreateLeaf = true)
            ?: throw FileNotFoundException("Blocked target path")
        if (!parent.exists()) parent.mkdirs()

        var finalFile = target
        var counter = 1
        while (finalFile.exists()) {
            val dot = safeName.lastIndexOf('.')
            val candidateName = if (dot > 0 && mimeType != Document.MIME_TYPE_DIR) {
                "${safeName.substring(0, dot)} ($counter)${safeName.substring(dot)}"
            } else {
                "$safeName ($counter)"
            }
            finalFile = File(parent, candidateName)
            counter++
        }

        val ok = if (mimeType == Document.MIME_TYPE_DIR) {
            finalFile.mkdir()
        } else {
            runCatching { finalFile.createNewFile() }.getOrDefault(false)
        }
        if (!ok) throw FileNotFoundException("Failed to create ${finalFile.name}")
        val newRel = relativePath(rootfs, finalFile)
        return encodeDocumentId(containerId, newRel)
    }

    override fun deleteDocument(documentId: String) {
        val (containerId, relPath) = decodeDocumentId(documentId)
            ?: throw FileNotFoundException("Invalid documentId: $documentId")
        if (relPath.isEmpty()) throw FileNotFoundException("Cannot delete container root")
        val rootfs = store.rootfsDir(containerId)
        val file = resolveSafeFile(rootfs, relPath)
            ?: throw FileNotFoundException("Blocked path: $documentId")
        if (!file.deleteRecursively()) {
            throw FileNotFoundException("Failed to delete $documentId")
        }
    }

    override fun renameDocument(documentId: String, displayName: String): String {
        val (containerId, relPath) = decodeDocumentId(documentId)
            ?: throw FileNotFoundException("Invalid documentId: $documentId")
        if (relPath.isEmpty()) throw FileNotFoundException("Cannot rename container root")
        val safeName = displayName.trim()
        if (safeName.isEmpty() || safeName.contains('/') || safeName.contains('\\') || safeName == "." || safeName == "..") {
            throw FileNotFoundException("Invalid target name: $displayName")
        }
        val rootfs = store.rootfsDir(containerId)
        val file = resolveSafeFile(rootfs, relPath)
            ?: throw FileNotFoundException("Blocked path: $documentId")
        val parent = file.parentFile ?: throw FileNotFoundException("No parent directory")
        val dest = File(parent, safeName)
        if (dest.exists()) throw FileNotFoundException("Target already exists: $safeName")
        if (!file.renameTo(dest)) throw FileNotFoundException("Rename failed")
        return encodeDocumentId(containerId, relativePath(rootfs, dest))
    }

    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean {
        val parent = decodeDocumentId(parentDocumentId) ?: return false
        val child = decodeDocumentId(documentId) ?: return false
        if (parent.first != child.first) return false
        if (parent.second.isEmpty()) return child.second.isNotEmpty()
        return child.second.startsWith(parent.second + "/")
    }

    override fun getDocumentType(documentId: String): String {
        val (containerId, relPath) = decodeDocumentId(documentId)
            ?: throw FileNotFoundException("Invalid documentId: $documentId")
        val rootfs = store.rootfsDir(containerId)
        val file = resolveSafeFile(rootfs, relPath) ?: return "application/octet-stream"
        return mimeTypeOf(file)
    }

    private fun includeFile(
        cursor: MatrixCursor,
        containerId: String,
        rootfs: File,
        file: File,
        displayOverride: String?
    ) {
        val rel = relativePath(rootfs, file)
        val docId = encodeDocumentId(containerId, rel)
        val mime = mimeTypeOf(file)
        var flags = 0
        if (file.isDirectory) {
            if (file.canWrite()) {
                flags = flags or Document.FLAG_DIR_SUPPORTS_CREATE
            }
        } else if (file.canWrite()) {
            flags = flags or Document.FLAG_SUPPORTS_WRITE
        }
        if (rel.isNotEmpty() && file.parentFile?.canWrite() == true) {
            flags = flags or Document.FLAG_SUPPORTS_DELETE or Document.FLAG_SUPPORTS_RENAME
        }
        val row = cursor.newRow()
        row.add(Document.COLUMN_DOCUMENT_ID, docId)
        row.add(Document.COLUMN_MIME_TYPE, mime)
        row.add(Document.COLUMN_DISPLAY_NAME, displayOverride ?: file.name)
        row.add(Document.COLUMN_LAST_MODIFIED, file.lastModified())
        row.add(Document.COLUMN_FLAGS, flags)
        row.add(Document.COLUMN_SIZE, if (file.isDirectory) 0L else file.length())
    }

    private fun relativePath(rootfs: File, file: File): String {
        val rootPath = rootfs.canonicalPath.trimEnd(File.separatorChar)
        val filePath = file.canonicalPath
        if (filePath == rootPath) return ""
        return if (filePath.startsWith(rootPath + File.separatorChar)) {
            filePath.substring(rootPath.length + 1).replace(File.separatorChar, '/')
        } else ""
    }

    private fun isRegularOrDir(file: File): Boolean {
        return try {
            val st = Os.lstat(file.path)
            OsConstants.S_ISREG(st.st_mode) ||
                OsConstants.S_ISDIR(st.st_mode) ||
                OsConstants.S_ISLNK(st.st_mode)
        } catch (_: Throwable) {
            false
        }
    }

    private fun mimeTypeOf(file: File): String {
        if (file.isDirectory) return Document.MIME_TYPE_DIR
        val ext = file.extension.lowercase(Locale.US)
        if (ext.isNotEmpty()) {
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)?.let { return it }
            if (ext in setOf("sh", "conf", "cfg", "ini", "desktop", "log", "md", "yaml", "yml", "toml", "py", "js", "kt", "cpp", "h")) {
                return "text/plain"
            }
        }
        return "application/octet-stream"
    }
}
