package io.github.wkbin.pocketlx.onboarding

import android.app.ActivityManager
import android.content.Context
import android.graphics.SurfaceTexture
import android.os.Build
import android.os.StatFs
import android.system.Os
import android.system.OsConstants
import android.view.Surface
import io.github.wkbin.pocketlx.RootfsManager
import io.github.wkbin.pocketlx.display.GpuDiagnostics
import io.github.wkbin.pocketlx.display.GpuInfo
import io.github.wkbin.pocketlx.display.PocketLxDisplayNative
import java.util.Locale

object ReadinessChecker {

    const val RECOMMENDED_STORAGE_BYTES = RootfsManager.UBUNTU_MIN_FREE_BYTES // 3.5 GB
    const val RECOMMENDED_RAM_BYTES = 4_000_000_000L // ~4 GB

    enum class CheckStatus {
        PASS,
        WARN,
        FAIL
    }

    data class ReadinessItem(
        val id: String,
        val title: String,
        val detail: String,
        val status: CheckStatus,
        val remediation: String = ""
    )

    data class ReadinessEvaluation(
        val items: List<ReadinessItem>,
        val ubuntuReady: Boolean,
        val alpineReady: Boolean,
        val hasHardwareGpu: Boolean,
        val hasEnoughStorageForUbuntu: Boolean,
        val summaryMessage: String
    )

    data class DeviceReadinessReport(
        val deviceModel: String,
        val socModel: String,
        val abi: String,
        val androidRelease: String,
        val sdkInt: Int,
        val totalRamBytes: Long,
        val freeStorageBytes: Long,
        val pageSizeBytes: Long,
        val gpuInfo: GpuInfo,
        val gpuRawJson: String,
        val evaluation: ReadinessEvaluation
    )

    /**
     * Pure evaluation function for unit testing and UI rendering.
     */
    fun evaluateReadiness(
        freeBytes: Long,
        totalRamBytes: Long,
        gpuInfo: GpuInfo
    ): ReadinessEvaluation {
        return evaluateReadinessDetailed(
            freeBytes = freeBytes,
            totalRamBytes = totalRamBytes,
            gpuInfo = gpuInfo,
            pageSizeBytes = 4096L,
            deviceModel = "ARM64 Device",
            socModel = "ARM64"
        )
    }

    fun evaluateReadinessDetailed(
        freeBytes: Long,
        totalRamBytes: Long,
        gpuInfo: GpuInfo,
        pageSizeBytes: Long,
        deviceModel: String,
        socModel: String
    ): ReadinessEvaluation {
        val items = mutableListOf<ReadinessItem>()

        // 1. Architecture / SoC
        items += ReadinessItem(
            id = "soc",
            title = "Device & SoC",
            detail = "$deviceModel · $socModel",
            status = CheckStatus.PASS
        )

        // 2. RAM
        val ramStatus = when {
            totalRamBytes <= 0L -> CheckStatus.WARN
            totalRamBytes < RECOMMENDED_RAM_BYTES -> CheckStatus.WARN
            else -> CheckStatus.PASS
        }
        val ramDetail = if (totalRamBytes > 0L) {
            formatBytes(totalRamBytes) + if (ramStatus == CheckStatus.WARN) " (4 GB+ recommended for XFCE4 + browser)" else " (OK)"
        } else {
            "Unavailable"
        }
        items += ReadinessItem(
            id = "ram",
            title = "Memory (RAM)",
            detail = ramDetail,
            status = ramStatus,
            remediation = if (ramStatus == CheckStatus.WARN) {
                "Close background apps before launching Ubuntu XFCE4, or use Alpine CLI mode."
            } else {
                ""
            }
        )

        // 3. Free Storage
        val hasEnoughStorage = freeBytes >= RECOMMENDED_STORAGE_BYTES
        val storageStatus = if (hasEnoughStorage) CheckStatus.PASS else CheckStatus.WARN
        val storageDetail = "${formatBytes(freeBytes.coerceAtLeast(0L))} free (${formatBytes(RECOMMENDED_STORAGE_BYTES)} required for Ubuntu)"
        items += ReadinessItem(
            id = "storage",
            title = "Internal Storage",
            detail = storageDetail,
            status = storageStatus,
            remediation = if (!hasEnoughStorage) {
                "Free up at least 3.5 GB for Ubuntu 24.04 XFCE4, or continue directly with Alpine CLI (~15 MB)."
            } else {
                ""
            }
        )

        // 4. Kernel Page Size (4KB / 16KB)
        val pageOk = pageSizeBytes == 4096L || pageSizeBytes == 16384L
        items += ReadinessItem(
            id = "pagesize",
            title = "Kernel Page Size",
            detail = "${pageSizeBytes / 1024} KB (${if (pageOk) "4K/16K supported" else "non-standard"})",
            status = if (pageOk) CheckStatus.PASS else CheckStatus.WARN
        )

        // 5. Hardware GPU Probe (Vulkan / GLES 3.2)
        val gpuValidation = GpuDiagnostics.validateHardwareGpu(gpuInfo)
        val hasGpu = gpuValidation.isSuccess
        val gpuStatus = if (hasGpu) CheckStatus.PASS else CheckStatus.FAIL
        val gpuDetail = if (hasGpu) {
            val driverPart = if (gpuInfo.driver.isNotBlank()) " · ${gpuInfo.driver}" else ""
            "${gpuInfo.backend.uppercase(Locale.US)} · ${gpuInfo.vendor} ${gpuInfo.device}$driverPart".trim()
        } else {
            gpuValidation.exceptionOrNull()?.message ?: "Hardware GPU probe failed"
        }
        items += ReadinessItem(
            id = "gpu",
            title = "Hardware GPU (Vulkan / GLES 3.2)",
            detail = gpuDetail,
            status = gpuStatus,
            remediation = if (!hasGpu) {
                "PocketLX requires hardware Vulkan/GLES 3.2 (zero CPU display fallback). You can export diagnostics or still use Alpine CLI."
            } else {
                ""
            }
        )

        val ubuntuReady = hasGpu && hasEnoughStorage
        val summary = when {
            ubuntuReady -> "All checks passed. Ready for Ubuntu 24.04 XFCE4 Desktop."
            !hasEnoughStorage && hasGpu -> "Storage below 3.5 GB for Ubuntu Desktop. Free space or continue to Alpine CLI."
            hasEnoughStorage && !hasGpu -> "Hardware GPU probe failed. Export diagnostics or continue to Alpine CLI."
            else -> "Storage < 3.5 GB and GPU check failed. You can still use Alpine CLI mode."
        }

        return ReadinessEvaluation(
            items = items,
            ubuntuReady = ubuntuReady,
            alpineReady = true,
            hasHardwareGpu = hasGpu,
            hasEnoughStorageForUbuntu = hasEnoughStorage,
            summaryMessage = summary
        )
    }

    fun runChecks(context: Context): DeviceReadinessReport {
        val model = listOf(Build.MANUFACTURER, Build.MODEL)
            .filter { it.isNotBlank() }
            .distinct()
            .joinToString(" ")
            .ifBlank { "Android Device" }

        val soc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Build.SOC_MODEL.takeIf { it.isNotBlank() && it != Build.UNKNOWN } ?: Build.HARDWARE
        } else {
            Build.HARDWARE
        }.ifBlank { Build.BOARD }

        val abi = Build.SUPPORTED_ABIS.firstOrNull().orEmpty().ifBlank { "arm64-v8a" }

        val totalRam = try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val mi = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(mi)
            mi.totalMem
        } catch (_: Throwable) {
            0L
        }

        val freeBytes = try {
            StatFs(context.filesDir.path).availableBytes
        } catch (_: Throwable) {
            0L
        }

        val pageSize = try {
            Os.sysconf(OsConstants._SC_PAGESIZE)
        } catch (_: Throwable) {
            4096L
        }

        val (gpuInfo, rawJson) = probeHardwareGpu()
        val evaluation = evaluateReadinessDetailed(
            freeBytes = freeBytes,
            totalRamBytes = totalRam,
            gpuInfo = gpuInfo,
            pageSizeBytes = pageSize,
            deviceModel = model,
            socModel = soc
        )

        return DeviceReadinessReport(
            deviceModel = model,
            socModel = soc,
            abi = abi,
            androidRelease = Build.VERSION.RELEASE ?: "unknown",
            sdkInt = Build.VERSION.SDK_INT,
            totalRamBytes = totalRam,
            freeStorageBytes = freeBytes,
            pageSizeBytes = pageSize,
            gpuInfo = gpuInfo,
            gpuRawJson = rawJson,
            evaluation = evaluation
        )
    }

    fun probeHardwareGpu(): Pair<GpuInfo, String> {
        var surfaceTexture: SurfaceTexture? = null
        var surface: Surface? = null
        var handle = 0L
        var attached = false
        val probeDisplayId = 99
        return try {
            PocketLxDisplayNative.ensureLoaded()
            surfaceTexture = SurfaceTexture(0).apply {
                setDefaultBufferSize(64, 64)
            }
            surface = Surface(surfaceTexture)
            handle = PocketLxDisplayNative.nativeCreate("", "")
            if (handle == 0L) {
                val errJson = """{"backend":"none","vendor":"","device":"","driver":"","active":false,"error":"nativeCreate returned 0"}"""
                return GpuDiagnostics.parse(errJson) to errJson
            }
            val ok = PocketLxDisplayNative.nativeAttachSurface(
                handle = handle,
                displayId = probeDisplayId,
                surface = surface,
                width = 64,
                height = 64,
                dpi = 160,
                refreshHz = 60f
            )
            attached = ok
            val rawJson = PocketLxDisplayNative.nativeGetGpuInfoJson(handle)
            val parsed = GpuDiagnostics.parse(rawJson)
            if (!ok && parsed.error.isBlank() && parsed.active) {
                val adjusted = parsed.copy(active = false, error = "Offscreen GPU surface attach failed")
                adjusted to rawJson
            } else {
                parsed to rawJson
            }
        } catch (t: Throwable) {
            val msg = (t.message ?: t.javaClass.simpleName).replace("\"", "'")
            val errJson = """{"backend":"none","vendor":"","device":"","driver":"","active":false,"error":"$msg"}"""
            GpuDiagnostics.parse(errJson) to errJson
        } finally {
            if (handle != 0L) {
                if (attached) {
                    try {
                        PocketLxDisplayNative.nativeDetachSurface(handle, probeDisplayId)
                    } catch (_: Throwable) {
                    }
                }
                try {
                    PocketLxDisplayNative.nativeDestroy(handle)
                } catch (_: Throwable) {
                }
            }
            try {
                surface?.release()
            } catch (_: Throwable) {
            }
            try {
                surfaceTexture?.release()
            } catch (_: Throwable) {
            }
        }
    }

    fun formatBytes(bytes: Long): String {
        if (bytes < 1024L) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024.0) return String.format(Locale.US, "%.1f MB", mb)
        val gb = mb / 1024.0
        return String.format(Locale.US, "%.2f GB", gb)
    }
}
