package io.github.wkbin.pocketlx.container

import android.content.Context
import android.system.Os
import android.util.Log
import io.github.wkbin.pocketlx.RootfsManager
import io.github.wkbin.pocketlx.onboarding.OnboardingPrefs
import io.github.wkbin.pocketlx.root.RootEngineManager
import io.github.wkbin.pocketlx.rootfs.DesktopEnvironment
import io.github.wkbin.pocketlx.rootfs.RootfsManifest
import io.github.wkbin.pocketlx.settings.PocketLxSettings
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.util.UUID

class ContainerStore(private val context: Context) {

    companion object {
        private const val TAG = "PocketLX_Container"
        const val CONTAINERS_DIR_NAME = "containers"
        const val META_FILENAME = "container.json"
        const val ROOTFS_DIR_NAME = "rootfs"
        const val LOGS_DIR_NAME = "logs"
        const val LEGACY_UBUNTU_ID = "ubuntu-legacy"
        const val LEGACY_ALPINE_ID = "alpine-legacy"

        private val migrationLock = Any()

        /**
         * Keep generated IDs short so Unix domain socket paths inside rootfs/tmp/
         * stay comfortably under Linux sun_path's 108-byte limit.
         */
        fun generateContainerId(distro: ContainerDistro): String {
            val shortHash = UUID.randomUUID().toString().replace("-", "").take(8)
            val prefix = when (distro) {
                ContainerDistro.UBUNTU -> "ub"
                ContainerDistro.DEBIAN -> "db"
                ContainerDistro.DEEPIN -> "dp"
                ContainerDistro.ALPINE -> "al"
                ContainerDistro.ARCH -> "ar"
                ContainerDistro.CUSTOM -> "lx"
            }
            return "$prefix-$shortHash"
        }
    }

    val containersRoot: File
        get() = File(context.filesDir, CONTAINERS_DIR_NAME)

    fun containerDir(id: String): File {
        require(isSafeContainerId(id)) { "Invalid container id: $id" }
        return File(containersRoot, id)
    }

    fun metaFile(id: String): File = File(containerDir(id), META_FILENAME)

    fun rootfsDir(id: String): File = File(containerDir(id), ROOTFS_DIR_NAME)

    fun logsDir(id: String): File = File(containerDir(id), LOGS_DIR_NAME)

    fun ensureContainerDirectories(id: String): File {
        val dir = containerDir(id)
        dir.mkdirs()
        logsDir(id).mkdirs()
        return dir
    }

    fun isSafeContainerId(id: String): Boolean {
        if (id.isBlank() || id.length > 32) return false
        return id.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_' }
    }

    fun migrateLegacyIfNeeded() {
        synchronized(migrationLock) {
            val legacyUbuntu = File(context.filesDir, "rootfs_ubuntu")
            if (legacyUbuntu.exists() && legacyUbuntu.isDirectory && !metaFile(LEGACY_UBUNTU_ID).exists()) {
                val hasContent = legacyUbuntu.list()?.isNotEmpty() == true
                if (hasContent) {
                    migrateLegacyDir(
                        id = LEGACY_UBUNTU_ID,
                        legacyDir = legacyUbuntu,
                        name = "Ubuntu 24.04",
                        distro = ContainerDistro.UBUNTU,
                        osVersion = "24.04 LTS",
                        isAlpine = false
                    )
                }
            }

            val legacyAlpine = File(context.filesDir, "rootfs")
            if (legacyAlpine.exists() &&
                legacyAlpine.isDirectory &&
                File(legacyAlpine, "bin/busybox").exists() &&
                !metaFile(LEGACY_ALPINE_ID).exists()
            ) {
                migrateLegacyDir(
                    id = LEGACY_ALPINE_ID,
                    legacyDir = legacyAlpine,
                    name = "Alpine Linux",
                    distro = ContainerDistro.ALPINE,
                    osVersion = RootfsManager.ALPINE_VERSION,
                    isAlpine = true
                )
            }
        }
    }

    private fun migrateLegacyDir(
        id: String,
        legacyDir: File,
        name: String,
        distro: ContainerDistro,
        osVersion: String,
        isAlpine: Boolean
    ) {
        val targetContainerDir = containerDir(id)
        val targetRootfs = rootfsDir(id)
        val targetLogs = logsDir(id)
        try {
            containersRoot.mkdirs()
            targetContainerDir.mkdirs()
            targetLogs.mkdirs()

            if (!targetRootfs.exists()) {
                moveDirectoryPreservingContent(legacyDir, targetRootfs)
            }

            val desktop = if (isAlpine) {
                DesktopEnvironment.NONE
            } else {
                detectLegacyDesktop(targetRootfs)
            }

            val container = LinuxContainer(
                id = id,
                name = name,
                distro = distro,
                osVersion = osVersion,
                desktop = desktop,
                gpuMode = PocketLxSettings.getGpuRenderMode(context),
                uiScaleMode = PocketLxSettings.getUiScaleMode(context),
                aptMirrorId = OnboardingPrefs.getSelectedAptMirrorId(context),
                createdAtEpochMs = System.currentTimeMillis(),
                lastLaunchedAtEpochMs = if (!isAlpine) System.currentTimeMillis() else 0L
            )
            saveContainer(container)

            if (PocketLxSettings.getLastContainerId(context).isNullOrBlank()) {
                PocketLxSettings.setLastContainerId(context, id)
            }
            Log.i(TAG, "Migrated legacy ${legacyDir.name} -> ${targetRootfs.absolutePath} (desktop=${desktop.id})")
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to migrate legacy dir ${legacyDir.absolutePath}: ${t.message}", t)
            throw t
        }
    }

    private fun moveDirectoryPreservingContent(source: File, dest: File) {
        val srcPath = source.toPath()
        val dstPath = dest.toPath()
        try {
            Files.move(srcPath, dstPath, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(srcPath, dstPath)
        } catch (moveErr: Throwable) {
            if (source.renameTo(dest)) return
            throw IllegalStateException(
                "Unable to move legacy rootfs ${source.absolutePath} -> ${dest.absolutePath}: ${moveErr.message}",
                moveErr
            )
        }
    }

    private fun detectLegacyDesktop(rootfs: File): DesktopEnvironment {
        val hasPlasma = File(rootfs, "usr/bin/startplasma-x11").exists()
        val hasXfce = File(rootfs, "usr/bin/startxfce4").exists()
        val hasDde = File(rootfs, "usr/bin/startdde").exists() ||
            File(rootfs, "usr/bin/dde-session").exists() ||
            File(rootfs, "usr/bin/dde-shell").exists()
        // Deepin rootfs includes XFCE as a fallback desktop; DDE takes precedence.
        if (hasDde) return DesktopEnvironment.DDE
        if (hasPlasma && !hasXfce) return DesktopEnvironment.KDE
        if (hasXfce && !hasPlasma) return DesktopEnvironment.XFCE
        val sentinel = RootfsManifest.readFrom(rootfs)
        if (sentinel != null && sentinel.desktop.isNotBlank()) {
            return DesktopEnvironment.fromId(sentinel.desktop)
        }
        return if (hasPlasma) DesktopEnvironment.KDE else DesktopEnvironment.XFCE
    }

    fun listContainers(): List<LinuxContainer> {
        val root = containersRoot
        if (!root.exists() || !root.isDirectory) return emptyList()
        val dirs = root.listFiles() ?: return emptyList()
        val result = ArrayList<LinuxContainer>(dirs.size)
        for (d in dirs) {
            if (!d.isDirectory) continue
            val meta = File(d, META_FILENAME)
            if (!meta.exists() || !meta.isFile) continue
            val parsed = runCatching { LinuxContainer.fromJson(meta.readText(Charsets.UTF_8)) }.getOrNull()
            if (parsed != null) {
                result.add(parsed)
            }
        }
        return result.sortedWith(
            compareByDescending<LinuxContainer> { it.lastLaunchedAtEpochMs }
                .thenByDescending { it.createdAtEpochMs }
        )
    }

    fun getContainer(id: String): LinuxContainer? {
        if (!isSafeContainerId(id)) return null
        val meta = metaFile(id)
        if (!meta.exists() || !meta.isFile) return null
        return runCatching { LinuxContainer.fromJson(meta.readText(Charsets.UTF_8)) }.getOrNull()
    }

    fun saveContainer(container: LinuxContainer) {
        ensureContainerDirectories(container.id)
        val meta = metaFile(container.id)
        val tmp = File(meta.parentFile, "$META_FILENAME.tmp")
        tmp.writeText(container.toJson() + "\n", Charsets.UTF_8)
        if (!tmp.renameTo(meta)) {
            meta.writeText(container.toJson() + "\n", Charsets.UTF_8)
            tmp.delete()
        }
    }

    fun updateContainer(
        id: String,
        transform: (LinuxContainer) -> LinuxContainer
    ): LinuxContainer? {
        val existing = getContainer(id) ?: return null
        val updated = transform(existing).copy(id = existing.id)
        saveContainer(updated)
        return updated
    }

    fun markLaunched(id: String) {
        updateContainer(id) { it.copy(lastLaunchedAtEpochMs = System.currentTimeMillis()) }
        PocketLxSettings.setLastContainerId(context, id)
    }

    fun deleteContainer(id: String): Boolean {
        if (!isSafeContainerId(id)) return false
        val dir = containerDir(id)
        var deleted = if (dir.exists()) deleteRecursiveSafe(dir) else true
        if ((!deleted || dir.exists()) && PocketLxSettings.isRootAccessGranted(context)) {
            deleted = RootEngineManager.deleteDirectoryAsRoot(context.filesDir, dir)
        }
        if (PocketLxSettings.getLastContainerId(context) == id) {
            val next = listContainers().firstOrNull()?.id
            PocketLxSettings.setLastContainerId(context, next)
        }
        return deleted
    }

    private fun deleteRecursiveSafe(file: File): Boolean {
        val path = file.toPath()
        return try {
            if (!Files.isSymbolicLink(path) && Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                file.listFiles()?.forEach { child ->
                    deleteRecursiveSafe(child)
                }
            }
            if (Files.deleteIfExists(path)) {
                true
            } else {
                Os.remove(file.path)
                true
            }
        } catch (_: Throwable) {
            !file.exists()
        }
    }
}
