package io.github.wkbin.pocketlx.onboarding

import io.github.wkbin.pocketlx.display.GpuInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReadinessCheckerTest {

    private val maliGpu = GpuInfo(
        backend = "vulkan",
        vendor = "ARM",
        device = "Mali-G925",
        driver = "52.0.0",
        active = true
    )

    private val glesGpu = GpuInfo(
        backend = "gles32",
        vendor = "Qualcomm",
        device = "Adreno (TM) 740",
        driver = "OpenGL ES 3.2",
        active = true
    )

    private val softwareGpu = GpuInfo(
        backend = "vulkan",
        vendor = "Mesa",
        device = "llvmpipe (LLVM 18.1.3)",
        driver = "24.0.9",
        active = true
    )

    @Test
    fun passesAllChecksWhenStorageRamAndHardwareGpuAreSufficient() {
        val eval = ReadinessChecker.evaluateReadiness(
            freeBytes = 8_000_000_000L,
            totalRamBytes = 8_000_000_000L,
            gpuInfo = maliGpu
        )

        assertTrue(eval.ubuntuReady)
        assertTrue(eval.alpineReady)
        assertTrue(eval.hasHardwareGpu)
        assertTrue(eval.hasEnoughStorageForUbuntu)

        val byId = eval.items.associateBy { it.id }
        assertEquals(ReadinessChecker.CheckStatus.PASS, byId["soc"]?.status)
        assertEquals(ReadinessChecker.CheckStatus.PASS, byId["ram"]?.status)
        assertEquals(ReadinessChecker.CheckStatus.PASS, byId["storage"]?.status)
        assertEquals(ReadinessChecker.CheckStatus.PASS, byId["pagesize"]?.status)
        assertEquals(ReadinessChecker.CheckStatus.PASS, byId["gpu"]?.status)
    }

    @Test
    fun warnsOnLowStorageAndAllowsAlpineFallback() {
        val eval = ReadinessChecker.evaluateReadiness(
            freeBytes = 1_500_000_000L, // < 3.5 GB
            totalRamBytes = 8_000_000_000L,
            gpuInfo = maliGpu
        )

        assertFalse(eval.ubuntuReady)
        assertTrue("Alpine CLI must remain available as non-dead-end fallback", eval.alpineReady)
        assertTrue(eval.hasHardwareGpu)
        assertFalse(eval.hasEnoughStorageForUbuntu)

        val storage = eval.items.first { it.id == "storage" }
        assertEquals(ReadinessChecker.CheckStatus.WARN, storage.status)
        assertTrue(storage.remediation.isNotBlank())
    }

    @Test
    fun warnsOnLowRamWhileKeepingUbuntuEligibleIfStorageAndGpuPass() {
        val eval = ReadinessChecker.evaluateReadiness(
            freeBytes = 6_000_000_000L,
            totalRamBytes = 2_000_000_000L, // < 4 GB
            gpuInfo = glesGpu
        )

        assertTrue(eval.ubuntuReady)
        assertTrue(eval.alpineReady)
        val ram = eval.items.first { it.id == "ram" }
        assertEquals(ReadinessChecker.CheckStatus.WARN, ram.status)
        assertTrue(ram.remediation.isNotBlank())
    }

    @Test
    fun rejectsSoftwareAndInactiveGpuWithoutDeadEnd() {
        val evalSw = ReadinessChecker.evaluateReadiness(
            freeBytes = 8_000_000_000L,
            totalRamBytes = 8_000_000_000L,
            gpuInfo = softwareGpu
        )
        assertFalse(evalSw.hasHardwareGpu)
        assertFalse(evalSw.ubuntuReady)
        assertTrue(evalSw.alpineReady)
        val gpuSw = evalSw.items.first { it.id == "gpu" }
        assertEquals(ReadinessChecker.CheckStatus.FAIL, gpuSw.status)
        assertTrue(gpuSw.remediation.isNotBlank())

        val inactiveGpu = maliGpu.copy(active = false, error = "Vulkan init failed")
        val evalFail = ReadinessChecker.evaluateReadiness(
            freeBytes = 8_000_000_000L,
            totalRamBytes = 8_000_000_000L,
            gpuInfo = inactiveGpu
        )
        assertFalse(evalFail.hasHardwareGpu)
        assertFalse(evalFail.ubuntuReady)
        assertTrue(evalFail.alpineReady)
        assertEquals(ReadinessChecker.CheckStatus.FAIL, evalFail.items.first { it.id == "gpu" }.status)
    }
}
