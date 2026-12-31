package io.github.wkbin.pocketlx.onboarding

import android.app.ActivityManager
import android.content.Context
import android.graphics.SurfaceTexture
import android.os.Build
import android.os.StatFs
import android.provider.Settings
import android.system.Os
import android.system.OsConstants
import android.view.Surface
import io.github.wkbin.pocketlx.RootfsManager
import io.github.wkbin.pocketlx.display.GpuDiagnostics
import io.github.wkbin.pocketlx.display.GpuInfo
import io.github.wkbin.pocketlx.display.PocketLxDisplayNative
import io.github.wkbin.pocketlx.rootfs.DesktopEnvironment
import io.github.wkbin.pocketlx.settings.PocketLxSettings
import java.util.Locale

object ReadinessChecker {

    const val RECOMMENDED_STORAGE_BYTES = RootfsManager.UBUNTU_MIN_FREE_BYTES // 3.5 GB
    const val RECOMMENDED_RAM_BYTES = 4_000_000_000L // ~4 GB

    const val MIN_ANDROID_SDK = 29
    const val MIN_KERNEL_MAJOR = 4
    const val MIN_KERNEL_MINOR = 14
    const val RECOMMENDED_KERNEL_MAJOR = 5
    const val RECOMMENDED_KERNEL_MINOR = 4
    const val MIN_STORAGE_ABSOLUTE_BYTES = 200_000_000L // 200 MB hard floor
    val XFCE_STORAGE_BYTES = DesktopEnvironment.XFCE.downloadMinFreeBytes // 4.1 GB
    val KDE_STORAGE_BYTES = DesktopEnvironment.KDE.downloadMinFreeBytes // 6.2 GB
    const val PHANTOM_PROC_SETTING_KEY = "settings_enable_monitor_phantom_procs"
    const val PHANTOM_PROC_ADB_CMD =
        "adb shell settings put global settings_enable_monitor_phantom_procs false"

    private val KERNEL_VERSION_REGEX = Regex("""^\s*(\d+)\.(\d+)(?:\.(\d+))?""")

    enum class CheckStatus {
        PASS,
        WARN,
        FAIL
    }

    enum class CheckAction {
        NONE,
        OPEN_DEVELOPER_OPTIONS,
        OPEN_STORAGE_SETTINGS
    }

    enum class PhantomProcessState {
        NOT_APPLICABLE,
        DISABLED,
        RESTRICTED,
        UNKNOWN
    }

    data class KernelVersion(
        val major: Int,
        val minor: Int,
        val patch: Int,
        val raw: String
    ) {
        fun isAtLeast(minMajor: Int, minMinor: Int): Boolean {
            return major > minMajor || (major == minMajor && minor >= minMinor)
        }
    }

    data class ReadinessItem(
        val id: String,
        val title: String,
        val detail: String,
        val status: CheckStatus,
        val remediation: String = "",
        val action: CheckAction = CheckAction.NONE,
        val blocking: Boolean = false
    )

    data class EnvironmentPreflightReport(
        val items: List<ReadinessItem>,
        val hasBlocker: Boolean,
        val warningCount: Int,
        val allPassed: Boolean,
        val kernelRelease: String,
        val phantomState: PhantomProcessState,
        val developerOptionsEnabled: Boolean,
        val freeStorageBytes: Long,
        val hasHardwareGpu: Boolean,
        val summaryTitle: String,
        val summarySubtitle: String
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
            title = "设备与芯片",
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
            formatBytes(totalRamBytes) + if (ramStatus == CheckStatus.WARN) "（建议 4 GB 以上以流畅运行桌面与浏览器）" else "（充足）"
        } else {
            "无法读取"
        }
        items += ReadinessItem(
            id = "ram",
            title = "运行内存 (RAM)",
            detail = ramDetail,
            status = ramStatus,
            remediation = if (ramStatus == CheckStatus.WARN) {
                "建议先清理后台应用再启动 Ubuntu 桌面，或先使用轻量命令行模式。"
            } else {
                ""
            }
        )

        // 3. Free Storage
        val hasEnoughStorage = freeBytes >= RECOMMENDED_STORAGE_BYTES
        val storageStatus = if (hasEnoughStorage) CheckStatus.PASS else CheckStatus.WARN
        val storageDetail = "可用 ${formatBytes(freeBytes.coerceAtLeast(0L))}（Ubuntu 桌面需要至少 ${formatBytes(RECOMMENDED_STORAGE_BYTES)}）"
        items += ReadinessItem(
            id = "storage",
            title = "可用存储空间",
            detail = storageDetail,
            status = storageStatus,
            remediation = if (!hasEnoughStorage) {
                "请先释放至少 3.5 GB 空间用于安装 Ubuntu 24.04 桌面，或先体验 Alpine 命令行模式（仅约 15 MB）。"
            } else {
                ""
            }
        )

        // 4. Kernel Page Size (4KB / 16KB)
        val pageOk = pageSizeBytes == 4096L || pageSizeBytes == 16384L
        items += ReadinessItem(
            id = "pagesize",
            title = "系统内存页大小",
            detail = "${pageSizeBytes / 1024} KB（${if (pageOk) "已支持 4K/16K" else "非标准页大小"}）",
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
            gpuValidation.exceptionOrNull()?.message ?: "硬件图形加速检测未通过"
        }
        items += ReadinessItem(
            id = "gpu",
            title = "硬件图形加速 (GPU)",
            detail = gpuDetail,
            status = gpuStatus,
            remediation = if (!hasGpu) {
                "PocketLX 桌面需要硬件 Vulkan / GLES 3.2 支持（不使用 CPU 软渲染）。可导出诊断报告或先使用命令行模式。"
            } else {
                ""
            }
        )

        val ubuntuReady = hasGpu && hasEnoughStorage
        val summary = when {
            ubuntuReady -> "设备与 GPU 已就绪"
            !hasEnoughStorage && hasGpu -> "可用空间不足 3.5 GB"
            hasEnoughStorage && !hasGpu -> "硬件 GPU 检测未通过"
            else -> "空间不足且 GPU 未通过"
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

    fun parseKernelVersion(release: String): KernelVersion? {
        val trimmed = release.trim()
        val match = KERNEL_VERSION_REGEX.find(trimmed) ?: return null
        val major = match.groupValues[1].toIntOrNull() ?: return null
        val minor = match.groupValues[2].toIntOrNull() ?: return null
        val patch = match.groupValues.getOrNull(3)?.toIntOrNull() ?: 0
        return KernelVersion(major = major, minor = minor, patch = patch, raw = trimmed)
    }

    fun readKernelRelease(): String {
        val fromUname = try {
            Os.uname().release.orEmpty()
        } catch (_: Throwable) {
            ""
        }
        return fromUname.ifBlank { System.getProperty("os.version").orEmpty() }.trim()
    }

    fun readPhantomProcessState(
        context: Context,
        sdkInt: Int = Build.VERSION.SDK_INT
    ): PhantomProcessState {
        if (sdkInt < Build.VERSION_CODES.S) {
            return PhantomProcessState.NOT_APPLICABLE
        }
        return try {
            val raw = Settings.Global.getString(context.contentResolver, PHANTOM_PROC_SETTING_KEY)
                ?.trim()
                ?.lowercase(Locale.US)
            when (raw) {
                "false", "0" -> PhantomProcessState.DISABLED
                "true", "1" -> PhantomProcessState.RESTRICTED
                else -> PhantomProcessState.UNKNOWN
            }
        } catch (_: Throwable) {
            PhantomProcessState.UNKNOWN
        }
    }

    fun isDeveloperOptionsEnabled(context: Context): Boolean {
        return try {
            Settings.Global.getInt(
                context.contentResolver,
                Settings.Global.DEVELOPMENT_SETTINGS_ENABLED,
                0
            ) != 0
        } catch (_: Throwable) {
            false
        }
    }

    fun evaluateEnvironmentPreflight(
        sdkInt: Int,
        androidRelease: String,
        supportedAbis: List<String>,
        kernelRelease: String,
        pageSizeBytes: Long,
        freeBytes: Long,
        totalRamBytes: Long,
        phantomState: PhantomProcessState,
        developerOptionsEnabled: Boolean,
        gpuInfo: GpuInfo,
        isZh: Boolean
    ): EnvironmentPreflightReport {
        val items = mutableListOf<ReadinessItem>()
        val safeFree = freeBytes.coerceAtLeast(0L)

        // 1. System Version & CPU Architecture
        val supportedAbi = supportedAbis.firstOrNull { it == "arm64-v8a" || it == "x86_64" }
        val sdkOk = sdkInt >= MIN_ANDROID_SDK
        val archOk = supportedAbi != null
        val sysOk = sdkOk && archOk
        val abiLabel = supportedAbi ?: (supportedAbis.firstOrNull() ?: "unknown")
        val sysDetail = if (isZh) {
            "Android $androidRelease (API $sdkInt) · $abiLabel"
        } else {
            "Android $androidRelease (API $sdkInt) · $abiLabel"
        }
        val sysRemediation = when {
            !sdkOk && !archOk -> if (isZh) {
                "最低需要 Android 10 (API 29) 且为 64 位 (arm64-v8a / x86_64) 设备。"
            } else {
                "Requires Android 10 (API 29+) and a 64-bit (arm64-v8a / x86_64) device."
            }
            !sdkOk -> if (isZh) {
                "当前系统低于 Android 10 (API 29)，无法满足 seccomp 运行时要求。"
            } else {
                "Requires Android 10 (API 29+) for seccomp runtime support."
            }
            !archOk -> if (isZh) {
                "当前设备不支持 arm64-v8a 或 x86_64 指令集，无法运行 PocketLX 容器。"
            } else {
                "Requires arm64-v8a or x86_64 CPU architecture."
            }
            else -> ""
        }
        items += ReadinessItem(
            id = "system_arch",
            title = if (isZh) "系统版本与架构" else "Android & Architecture",
            detail = sysDetail,
            status = if (sysOk) CheckStatus.PASS else CheckStatus.FAIL,
            remediation = sysRemediation,
            blocking = !sysOk
        )

        // 2. Linux Kernel Version & Page Size
        val parsedKernel = parseKernelVersion(kernelRelease)
        val pageKb = (pageSizeBytes.takeIf { it > 0L } ?: 4096L) / 1024L
        val pageOk = pageSizeBytes == 4096L || pageSizeBytes == 16384L
        val (kernelStatus, kernelBlocking, kernelDetail, kernelRemediation) = when {
            parsedKernel == null -> {
                val rawLabel = kernelRelease.ifBlank { if (isZh) "未知" else "unknown" }
                Quad(
                    CheckStatus.WARN,
                    false,
                    if (isZh) "$rawLabel · 页大小 ${pageKb} KB" else "$rawLabel · ${pageKb} KB pages",
                    if (isZh) {
                        "无法解析内核版本号（最低建议 Linux 4.14+，推荐 5.4+）。"
                    } else {
                        "Could not parse kernel version (minimum 4.14+, recommended 5.4+)."
                    }
                )
            }
            !parsedKernel.isAtLeast(MIN_KERNEL_MAJOR, MIN_KERNEL_MINOR) -> {
                Quad(
                    CheckStatus.FAIL,
                    true,
                    if (isZh) {
                        "Linux ${parsedKernel.major}.${parsedKernel.minor}.${parsedKernel.patch} · 页大小 ${pageKb} KB（低于最低要求 4.14）"
                    } else {
                        "Linux ${parsedKernel.major}.${parsedKernel.minor}.${parsedKernel.patch} · ${pageKb} KB pages (below min 4.14)"
                    },
                    if (isZh) {
                        "PocketLX 依赖 Linux 4.14+ 内核特性（seccomp-bpf、memfd、statx），当前内核过旧无法启动容器。"
                    } else {
                        "PocketLX requires Linux 4.14+ (seccomp-bpf, memfd, statx). This kernel is too old."
                    }
                )
            }
            !pageOk -> {
                Quad(
                    CheckStatus.WARN,
                    false,
                    if (isZh) {
                        "Linux ${parsedKernel.major}.${parsedKernel.minor}.${parsedKernel.patch} · 非标准页大小 ${pageKb} KB"
                    } else {
                        "Linux ${parsedKernel.major}.${parsedKernel.minor}.${parsedKernel.patch} · Non-standard ${pageKb} KB pages"
                    },
                    if (isZh) {
                        "仅完整验证过 4 KB / 16 KB 页大小，其他页大小可能存在兼容性问题。"
                    } else {
                        "Only 4 KB / 16 KB page sizes are fully verified."
                    }
                )
            }
            !parsedKernel.isAtLeast(RECOMMENDED_KERNEL_MAJOR, RECOMMENDED_KERNEL_MINOR) -> {
                Quad(
                    CheckStatus.PASS,
                    false,
                    if (isZh) {
                        "Linux ${parsedKernel.major}.${parsedKernel.minor}.${parsedKernel.patch} · 页大小 ${pageKb} KB（满足 4.14+，推荐 5.4+）"
                    } else {
                        "Linux ${parsedKernel.major}.${parsedKernel.minor}.${parsedKernel.patch} · ${pageKb} KB pages (meets 4.14+, 5.4+ recommended)"
                    },
                    ""
                )
            }
            else -> {
                Quad(
                    CheckStatus.PASS,
                    false,
                    if (isZh) {
                        "Linux ${parsedKernel.major}.${parsedKernel.minor}.${parsedKernel.patch} · 页大小 ${pageKb} KB（推荐 5.4+）"
                    } else {
                        "Linux ${parsedKernel.major}.${parsedKernel.minor}.${parsedKernel.patch} · ${pageKb} KB pages (5.4+ recommended)"
                    },
                    ""
                )
            }
        }
        items += ReadinessItem(
            id = "kernel",
            title = if (isZh) "Linux 内核版本" else "Linux Kernel",
            detail = kernelDetail,
            status = kernelStatus,
            remediation = kernelRemediation,
            blocking = kernelBlocking
        )

        // 3. Available Storage
        val freeStr = formatBytes(safeFree)
        val (storageStatus, storageBlocking, storageAction, storageDetail, storageRemediation) = when {
            safeFree < MIN_STORAGE_ABSOLUTE_BYTES -> Quint(
                CheckStatus.FAIL,
                true,
                CheckAction.OPEN_STORAGE_SETTINGS,
                if (isZh) "可用 $freeStr（不足 200 MB）" else "$freeStr free (below 200 MB)",
                if (isZh) {
                    "存储空间严重不足，至少需要 200 MB 才能安装轻量 Alpine 容器；XFCE 桌面需 4.1 GB，KDE 桌面需 6.2 GB。"
                } else {
                    "Critically low storage. Need 200 MB+ for Alpine CLI, 4.1 GB+ for XFCE, or 6.2 GB+ for KDE."
                }
            )
            safeFree < XFCE_STORAGE_BYTES -> Quint(
                CheckStatus.WARN,
                false,
                CheckAction.OPEN_STORAGE_SETTINGS,
                if (isZh) {
                    "可用 $freeStr（XFCE 需 4.1 GB，KDE 需 6.2 GB）"
                } else {
                    "$freeStr free (XFCE: 4.1 GB, KDE: 6.2 GB)"
                },
                if (isZh) {
                    "空间不足以安装 Ubuntu 桌面，可先清理存储或改用轻量 Alpine 终端容器。"
                } else {
                    "Not enough for Ubuntu desktop. Free up space or use lightweight Alpine CLI."
                }
            )
            safeFree < KDE_STORAGE_BYTES -> Quint(
                CheckStatus.WARN,
                false,
                CheckAction.OPEN_STORAGE_SETTINGS,
                if (isZh) {
                    "可用 $freeStr（可装 XFCE / Alpine，KDE 需 6.2 GB）"
                } else {
                    "$freeStr free (XFCE / Alpine OK, KDE needs 6.2 GB)"
                },
                if (isZh) {
                    "如需安装 Ubuntu KDE Plasma 桌面，建议再预留至 6.2 GB 以上可用空间。"
                } else {
                    "Free up to 6.2 GB+ if you plan to install Ubuntu KDE Plasma."
                }
            )
            else -> Quint(
                CheckStatus.PASS,
                false,
                CheckAction.NONE,
                if (isZh) {
                    "可用 $freeStr（满足 KDE 6.2 GB / XFCE 4.1 GB 要求）"
                } else {
                    "$freeStr free (meets KDE 6.2 GB / XFCE 4.1 GB)"
                },
                ""
            )
        }
        items += ReadinessItem(
            id = "storage",
            title = if (isZh) "可用存储空间" else "Free Storage",
            detail = storageDetail,
            status = storageStatus,
            remediation = storageRemediation,
            action = storageAction,
            blocking = storageBlocking
        )

        // 4. Phantom Process Restriction (Android 12+)
        val (phantomStatus, phantomDetail, phantomRemediation, phantomAction) = when (phantomState) {
            PhantomProcessState.NOT_APPLICABLE -> Quad(
                CheckStatus.PASS,
                if (isZh) "Android 11 及以下无子进程限制" else "Not applicable on Android 11 and below",
                "",
                CheckAction.NONE
            )
            PhantomProcessState.DISABLED -> Quad(
                CheckStatus.PASS,
                if (isZh) "已停用子进程限制" else "Child process restrictions disabled",
                "",
                CheckAction.NONE
            )
            PhantomProcessState.RESTRICTED -> Quad(
                CheckStatus.WARN,
                if (isZh) "检测到系统可能限制后台子进程（最多 32 个）" else "System may kill child processes (max 32)",
                if (developerOptionsEnabled) {
                    if (isZh) {
                        "桌面环境会产生较多子进程，建议前往「开发者选项 → 停用子进程限制」开启，防止闪退。"
                    } else {
                        "Desktop environments spawn many processes. Enable \"Disable child process restrictions\" in Developer Options."
                    }
                } else {
                    if (isZh) {
                        "请先开启开发者选项，再打开「停用子进程限制」，或通过 ADB 命令关闭。"
                    } else {
                        "Enable Developer Options and turn on \"Disable child process restrictions\", or disable via ADB."
                    }
                },
                CheckAction.OPEN_DEVELOPER_OPTIONS
            )
            PhantomProcessState.UNKNOWN -> Quad(
                CheckStatus.WARN,
                if (isZh) "无法确认子进程限制状态（Android 12+ 默认开启）" else "Status unavailable (enabled by default on Android 12+)",
                if (developerOptionsEnabled) {
                    if (isZh) {
                        "建议在「开发者选项」中确认已开启「停用子进程限制」，避免 Linux 桌面或浏览器被系统杀掉。"
                    } else {
                        "Verify \"Disable child process restrictions\" is ON in Developer Options to prevent random exits."
                    }
                } else {
                    if (isZh) {
                        "未检测到开发者选项已开启。建议开启后启用「停用子进程限制」，或使用 ADB 命令设置。"
                    } else {
                        "Developer Options appears off. Enable it to turn off child process restrictions, or use ADB."
                    }
                },
                CheckAction.OPEN_DEVELOPER_OPTIONS
            )
        }
        items += ReadinessItem(
            id = "phantom_procs",
            title = if (isZh) "子进程限制（Phantom Process）" else "Child Process Restrictions",
            detail = phantomDetail,
            status = phantomStatus,
            remediation = phantomRemediation,
            action = phantomAction,
            blocking = false
        )

        // 5. RAM
        val ramOk = totalRamBytes >= RECOMMENDED_RAM_BYTES
        val ramDetail = if (totalRamBytes > 0L) {
            if (isZh) {
                "${formatBytes(totalRamBytes)}${if (ramOk) "（充足）" else "（建议 4 GB 以上）"}"
            } else {
                "${formatBytes(totalRamBytes)}${if (ramOk) " (sufficient)" else " (4 GB+ recommended)"}"
            }
        } else {
            if (isZh) "无法读取" else "Unavailable"
        }
        items += ReadinessItem(
            id = "ram",
            title = if (isZh) "运行内存 (RAM)" else "Memory (RAM)",
            detail = ramDetail,
            status = if (ramOk) CheckStatus.PASS else CheckStatus.WARN,
            remediation = if (!ramOk) {
                if (isZh) {
                    "内存偏小，运行桌面与浏览器前建议先清理后台应用，或优先使用轻量 XFCE / Alpine。"
                } else {
                    "Close background apps before launching a desktop, or prefer lightweight XFCE / Alpine."
                }
            } else {
                ""
            },
            blocking = false
        )

        // 6. Hardware GPU Probe (Vulkan / GLES 3.2)
        val gpuValidation = GpuDiagnostics.validateHardwareGpu(gpuInfo)
        val hasGpu = gpuValidation.isSuccess
        val gpuDetail = if (hasGpu) {
            val driverPart = if (gpuInfo.driver.isNotBlank()) " · ${gpuInfo.driver}" else ""
            "${gpuInfo.backend.uppercase(Locale.US)} · ${gpuInfo.vendor} ${gpuInfo.device}$driverPart".trim()
        } else {
            gpuValidation.exceptionOrNull()?.message
                ?: if (isZh) "未检测到可用的硬件 Vulkan / GLES 3.2" else "No usable hardware Vulkan / GLES 3.2"
        }
        items += ReadinessItem(
            id = "gpu",
            title = if (isZh) "硬件图形加速 (GPU)" else "Hardware GPU",
            detail = gpuDetail,
            status = if (hasGpu) CheckStatus.PASS else CheckStatus.WARN,
            remediation = if (!hasGpu) {
                if (isZh) {
                    "仍可在后续步骤选择「软件应急」渲染模式或使用 Alpine 命令行模式。"
                } else {
                    "You can still use Software rendering mode or Alpine CLI in later steps."
                }
            } else {
                ""
            },
            blocking = false
        )

        val hasBlocker = items.any { it.blocking && it.status == CheckStatus.FAIL }
        val warningCount = items.count { it.status == CheckStatus.WARN }
        val allPassed = !hasBlocker && warningCount == 0

        val (summaryTitle, summarySubtitle) = when {
            hasBlocker -> {
                if (isZh) {
                    "环境不满足最低要求" to "请先处理标记为「不满足」的必需项后再继续。"
                } else {
                    "Minimum requirements not met" to "Resolve blocked items below before continuing."
                }
            }
            warningCount > 0 -> {
                if (isZh) {
                    "发现 $warningCount 项优化建议" to "可立即按提示优化，也可忽略并继续创建容器。"
                } else {
                    "$warningCount recommendations found" to "Fix these for best stability, or continue anyway."
                }
            }
            else -> {
                if (isZh) {
                    "系统环境已就绪" to "所有关键与推荐项均已通过，可放心创建容器。"
                } else {
                    "Environment ready" to "All required and recommended checks passed."
                }
            }
        }

        return EnvironmentPreflightReport(
            items = items,
            hasBlocker = hasBlocker,
            warningCount = warningCount,
            allPassed = allPassed,
            kernelRelease = kernelRelease,
            phantomState = phantomState,
            developerOptionsEnabled = developerOptionsEnabled,
            freeStorageBytes = safeFree,
            hasHardwareGpu = hasGpu,
            summaryTitle = summaryTitle,
            summarySubtitle = summarySubtitle
        )
    }

    fun runEnvironmentPreflight(context: Context): EnvironmentPreflightReport {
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

        val kernelRelease = readKernelRelease()
        val phantomState = readPhantomProcessState(context, Build.VERSION.SDK_INT)
        val devEnabled = isDeveloperOptionsEnabled(context)
        val (gpuInfo, _) = probeHardwareGpu()
        val abis = Build.SUPPORTED_ABIS?.toList().orEmpty()
        val isZh = PocketLxSettings.isChineseLocale(context)

        return evaluateEnvironmentPreflight(
            sdkInt = Build.VERSION.SDK_INT,
            androidRelease = Build.VERSION.RELEASE ?: "unknown",
            supportedAbis = abis,
            kernelRelease = kernelRelease,
            pageSizeBytes = pageSize,
            freeBytes = freeBytes,
            totalRamBytes = totalRam,
            phantomState = phantomState,
            developerOptionsEnabled = devEnabled,
            gpuInfo = gpuInfo,
            isZh = isZh
        )
    }

    private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)
    private data class Quint<A, B, C, D, E>(val a: A, val b: B, val c: C, val d: D, val e: E)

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
