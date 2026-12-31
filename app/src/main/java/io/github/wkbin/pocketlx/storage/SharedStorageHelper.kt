package io.github.wkbin.pocketlx.storage

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.Settings
import androidx.core.content.ContextCompat
import io.github.wkbin.pocketlx.container.CustomMountSpec
import io.github.wkbin.pocketlx.container.LinuxContainer
import java.io.File

object SharedStorageHelper {

    fun hasAllFilesAccess(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            val readOk = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.READ_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
            val writeOk = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
            readOk && writeOk
        }
    }

    fun resolveHostSharedDir(context: Context, enabled: Boolean): File? {
        if (!enabled) return null
        if (hasAllFilesAccess(context)) {
            val publicRoot = Environment.getExternalStorageDirectory()
            if (publicRoot != null && publicRoot.exists() && publicRoot.isDirectory) {
                return publicRoot
            }
        }
        val appShared = context.getExternalFilesDir("shared")
            ?: File(context.filesDir, "shared")
        if (!appShared.exists()) {
            appShared.mkdirs()
        }
        return appShared
    }

    fun describeMountSource(context: Context, enabled: Boolean, isZh: Boolean): String {
        if (!enabled) {
            return if (isZh) "未挂载" else "Unmounted"
        }
        return if (hasAllFilesAccess(context)) {
            if (isZh) "/mnt/sdcard（完整存储）" else "/mnt/sdcard (full)"
        } else {
            if (isZh) "/mnt/sdcard（共享目录）" else "/mnt/sdcard (shared)"
        }
    }

    fun createAllFilesAccessIntent(context: Context): Intent {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return Intent(
                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.parse("package:${context.packageName}")
            )
        }
        return Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:${context.packageName}")
        )
    }

    fun resolveTreeUriToHostPath(uri: Uri): String? {
        val docId = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull() ?: return null
        return resolveDocumentIdToHostPath(docId)
    }

    internal fun resolveDocumentIdToHostPath(docId: String): String? {
        val colon = docId.indexOf(':')
        if (colon <= 0) return null
        val volume = docId.substring(0, colon)
        val rel = docId.substring(colon + 1).trim('/').replace('\\', '/')
        if (rel.split('/').any { it == ".." }) return null
        val base = if (volume.equals("primary", ignoreCase = true)) {
            "/storage/emulated/0"
        } else if (volume.equals("home", ignoreCase = true)) {
            "/storage/emulated/0/Documents"
        } else {
            "/storage/$volume"
        }
        return if (rel.isEmpty()) base else "$base/$rel"
    }

    fun ensureCustomMountPoints(rootfsDir: File, mounts: List<CustomMountSpec>) {
        if (mounts.isEmpty() || !rootfsDir.exists()) return
        for (m in mounts) {
            if (!LinuxContainer.isValidCustomGuestPath(m.guestPath)) continue
            val norm = LinuxContainer.normalizeGuestMountPath(m.guestPath).trimStart('/')
            if (norm.isEmpty()) continue
            runCatching {
                val mp = File(rootfsDir, norm)
                if (!mp.exists()) mp.mkdirs()
            }
        }
    }

    fun createAllFilesFallbackIntent(): Intent {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
        } else {
            Intent(Settings.ACTION_SETTINGS)
        }
    }
}
