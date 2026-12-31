package io.github.wkbin.pocketlx.display

import org.json.JSONObject
import java.io.File

data class GpuInfo(
    val backend: String,
    val vendor: String,
    val device: String,
    val driver: String,
    val active: Boolean,
    val error: String = ""
) {
    fun isHardwareAccelerated(): Boolean = GpuDiagnostics.isHardwareAccelerated(this)

    fun isSoftwareFallback(): Boolean = GpuDiagnostics.isSoftwareRenderer(this)

    fun toSummary(): String = buildString {
        append("backend=").append(backend)
        if (vendor.isNotBlank()) append(", vendor=").append(vendor)
        if (device.isNotBlank()) append(", device=").append(device)
        if (driver.isNotBlank()) append(", driver=").append(driver)
        append(", active=").append(active)
        if (error.isNotBlank()) append(", error=").append(error)
    }
}

object GpuDiagnostics {
    private val SOFTWARE_TOKENS = listOf(
        "llvmpipe",
        "softpipe",
        "swiftshader",
        "lavapipe",
        "swrast",
        "software",
        "cpu"
    )

    private val HARDWARE_BACKENDS = setOf("vulkan", "gles32")

    fun parse(json: String?): GpuInfo {
        val raw = json?.trim().orEmpty()
        if (raw.isEmpty()) {
            return GpuInfo(
                backend = "none",
                vendor = "",
                device = "",
                driver = "",
                active = false,
                error = "Empty GPU diagnostics payload"
            )
        }

        return try {
            val obj = JSONObject(raw)
            val backend = obj.optString("backend", "none").trim().ifEmpty { "none" }
            val vendor = obj.optString("vendor", "").trim()
            val device = obj.optString("device", "").trim()
            val driver = obj.optString("driver", "").trim()
            val active = obj.optBoolean("active", false)
            val error = obj.optString("error", "").trim()
            GpuInfo(
                backend = backend,
                vendor = vendor,
                device = device,
                driver = driver,
                active = active,
                error = error
            )
        } catch (t: Throwable) {
            GpuInfo(
                backend = "none",
                vendor = "",
                device = "",
                driver = "",
                active = false,
                error = "Invalid GPU diagnostics JSON: ${t.message ?: "parse error"}"
            )
        }
    }

    fun isSoftwareRenderer(info: GpuInfo): Boolean {
        val backendLower = info.backend.lowercase()
        if (backendLower == "none" || backendLower == "sw" || backendLower == "cpu") {
            return true
        }
        val fields = listOf(
            backendLower,
            info.vendor.lowercase(),
            info.device.lowercase(),
            info.driver.lowercase()
        )
        return fields.any { field ->
            field.isNotEmpty() && SOFTWARE_TOKENS.any { token -> field.contains(token) }
        }
    }

    fun isHardwareAccelerated(info: GpuInfo): Boolean {
        if (!info.active) return false
        if (!HARDWARE_BACKENDS.contains(info.backend.lowercase())) return false
        if (isSoftwareRenderer(info)) return false
        return true
    }

    fun validateHardwareGpu(info: GpuInfo): Result<GpuInfo> {
        return if (isHardwareAccelerated(info)) {
            Result.success(info)
        } else {
            val reason = when {
                info.error.isNotBlank() -> info.error
                isSoftwareRenderer(info) -> "Software renderer detected (${info.toSummary()}); CPU fallback is forbidden"
                !info.active -> "GPU presenter inactive (${info.toSummary()})"
                else -> "Unsupported GPU backend (${info.toSummary()})"
            }
            Result.failure(IllegalStateException(reason))
        }
    }

    private val TURNIP_ICD_CANDIDATES = listOf(
        "usr/share/vulkan/icd.d/freedreno_icd.aarch64.json",
        "usr/share/vulkan/icd.d/freedreno_icd.json",
        "usr/share/vulkan/icd.d/turnip_icd.aarch64.json"
    )

    fun isQualcommAdreno(
        socModel: String,
        gpuVendor: String = "",
        gpuDevice: String = ""
    ): Boolean {
        val combined = "$socModel $gpuVendor $gpuDevice".lowercase()
        return combined.contains("adreno") ||
            combined.contains("qualcomm") ||
            combined.contains("snapdragon") ||
            combined.contains("qcom") ||
            Regex("""\bsm\d{4}\b""").containsMatchIn(combined)
    }

    fun hasKgslDevice(kgslPath: File = File("/dev/kgsl-3d0")): Boolean =
        runCatching { kgslPath.exists() }.getOrDefault(false)

    fun findTurnipIcdInRootfs(rootfsDir: File): String? {
        for (rel in TURNIP_ICD_CANDIDATES) {
            val f = File(rootfsDir, rel)
            if (f.exists() && f.isFile && f.length() > 0L) {
                return "/$rel"
            }
        }
        return null
    }
}
