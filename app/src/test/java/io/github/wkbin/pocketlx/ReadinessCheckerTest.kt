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

    @Test
    fun parsesKernelVersionStrings() {
        val gki = ReadinessChecker.parseKernelVersion("6.6.127-android15-8-g74f250df")
        assertEquals(6, gki?.major)
        assertEquals(6, gki?.minor)
        assertEquals(127, gki?.patch)
        assertTrue(gki!!.isAtLeast(5, 4))

        val older = ReadinessChecker.parseKernelVersion("4.14.190-perf+")
        assertEquals(4, older?.major)
        assertEquals(14, older?.minor)
        assertEquals(190, older?.patch)
        assertTrue(older!!.isAtLeast(4, 14))
        assertFalse(older.isAtLeast(5, 4))

        val twoPart = ReadinessChecker.parseKernelVersion("5.4")
        assertEquals(5, twoPart?.major)
        assertEquals(4, twoPart?.minor)
        assertEquals(0, twoPart?.patch)

        assertEquals(null, ReadinessChecker.parseKernelVersion("invalid"))
        assertEquals(null, ReadinessChecker.parseKernelVersion(""))
    }

    @Test
    fun preflightPassesAllWhenDeviceMeetsRecommendedSpecs() {
        val report = ReadinessChecker.evaluateEnvironmentPreflight(
            sdkInt = 35,
            androidRelease = "15",
            supportedAbis = listOf("arm64-v8a"),
            kernelRelease = "6.6.127-android15-8-g74f250df",
            pageSizeBytes = 4096L,
            freeBytes = 20_000_000_000L,
            totalRamBytes = 8_000_000_000L,
            phantomState = ReadinessChecker.PhantomProcessState.DISABLED,
            developerOptionsEnabled = true,
            gpuInfo = maliGpu,
            isZh = true
        )

        assertTrue(report.allPassed)
        assertFalse(report.hasBlocker)
        assertEquals(0, report.warningCount)
        assertEquals(6, report.items.size)
        assertTrue(report.items.all { it.status == ReadinessChecker.CheckStatus.PASS })
    }

    @Test
    fun preflightBlocksOldKernelAndUnsupportedArchOrSdk() {
        val oldKernel = ReadinessChecker.evaluateEnvironmentPreflight(
            sdkInt = 35,
            androidRelease = "15",
            supportedAbis = listOf("arm64-v8a"),
            kernelRelease = "4.9.227-perf",
            pageSizeBytes = 4096L,
            freeBytes = 10_000_000_000L,
            totalRamBytes = 8_000_000_000L,
            phantomState = ReadinessChecker.PhantomProcessState.DISABLED,
            developerOptionsEnabled = true,
            gpuInfo = maliGpu,
            isZh = false
        )
        assertTrue(oldKernel.hasBlocker)
        val kernelItem = oldKernel.items.first { it.id == "kernel" }
        assertEquals(ReadinessChecker.CheckStatus.FAIL, kernelItem.status)
        assertTrue(kernelItem.blocking)

        val badAbi = ReadinessChecker.evaluateEnvironmentPreflight(
            sdkInt = 35,
            androidRelease = "15",
            supportedAbis = listOf("armeabi-v7a"),
            kernelRelease = "6.1.0",
            pageSizeBytes = 4096L,
            freeBytes = 10_000_000_000L,
            totalRamBytes = 8_000_000_000L,
            phantomState = ReadinessChecker.PhantomProcessState.DISABLED,
            developerOptionsEnabled = true,
            gpuInfo = maliGpu,
            isZh = true
        )
        assertTrue(badAbi.hasBlocker)
        assertEquals(ReadinessChecker.CheckStatus.FAIL, badAbi.items.first { it.id == "system_arch" }.status)

        val badSdk = ReadinessChecker.evaluateEnvironmentPreflight(
            sdkInt = 28,
            androidRelease = "9",
            supportedAbis = listOf("arm64-v8a"),
            kernelRelease = "4.14.190",
            pageSizeBytes = 4096L,
            freeBytes = 10_000_000_000L,
            totalRamBytes = 8_000_000_000L,
            phantomState = ReadinessChecker.PhantomProcessState.NOT_APPLICABLE,
            developerOptionsEnabled = false,
            gpuInfo = maliGpu,
            isZh = false
        )
        assertTrue(badSdk.hasBlocker)
        assertEquals(ReadinessChecker.CheckStatus.FAIL, badSdk.items.first { it.id == "system_arch" }.status)
    }

    @Test
    fun preflightEvaluatesStorageTiersCorrectly() {
        fun checkStorage(freeBytes: Long) = ReadinessChecker.evaluateEnvironmentPreflight(
            sdkInt = 35,
            androidRelease = "15",
            supportedAbis = listOf("arm64-v8a"),
            kernelRelease = "6.6.0",
            pageSizeBytes = 4096L,
            freeBytes = freeBytes,
            totalRamBytes = 8_000_000_000L,
            phantomState = ReadinessChecker.PhantomProcessState.DISABLED,
            developerOptionsEnabled = true,
            gpuInfo = maliGpu,
            isZh = true
        )

        val critical = checkStorage(100_000_000L)
        assertTrue(critical.hasBlocker)
        assertEquals(ReadinessChecker.CheckStatus.FAIL, critical.items.first { it.id == "storage" }.status)
        assertEquals(
            ReadinessChecker.CheckAction.OPEN_STORAGE_SETTINGS,
            critical.items.first { it.id == "storage" }.action
        )

        val lowForDesktop = checkStorage(1_500_000_000L)
        assertFalse(lowForDesktop.hasBlocker)
        assertEquals(ReadinessChecker.CheckStatus.WARN, lowForDesktop.items.first { it.id == "storage" }.status)
        assertEquals(
            ReadinessChecker.CheckAction.OPEN_STORAGE_SETTINGS,
            lowForDesktop.items.first { it.id == "storage" }.action
        )

        val xfceOnly = checkStorage(5_000_000_000L)
        assertFalse(xfceOnly.hasBlocker)
        assertEquals(ReadinessChecker.CheckStatus.WARN, xfceOnly.items.first { it.id == "storage" }.status)
        assertEquals(
            ReadinessChecker.CheckAction.OPEN_STORAGE_SETTINGS,
            xfceOnly.items.first { it.id == "storage" }.action
        )

        val enoughForKde = checkStorage(10_000_000_000L)
        assertTrue(enoughForKde.allPassed)
        assertEquals(ReadinessChecker.CheckStatus.PASS, enoughForKde.items.first { it.id == "storage" }.status)
    }

    @Test
    fun preflightHandlesPhantomProcessAndSoftwareGpuAsNonBlockingWarnings() {
        val na = ReadinessChecker.evaluateEnvironmentPreflight(
            sdkInt = 30,
            androidRelease = "11",
            supportedAbis = listOf("arm64-v8a"),
            kernelRelease = "4.19.157",
            pageSizeBytes = 4096L,
            freeBytes = 10_000_000_000L,
            totalRamBytes = 8_000_000_000L,
            phantomState = ReadinessChecker.PhantomProcessState.NOT_APPLICABLE,
            developerOptionsEnabled = false,
            gpuInfo = maliGpu,
            isZh = false
        )
        assertTrue(na.allPassed)
        assertEquals(ReadinessChecker.CheckStatus.PASS, na.items.first { it.id == "phantom_procs" }.status)

        val restrictedAndSw = ReadinessChecker.evaluateEnvironmentPreflight(
            sdkInt = 35,
            androidRelease = "15",
            supportedAbis = listOf("arm64-v8a"),
            kernelRelease = "6.6.127",
            pageSizeBytes = 4096L,
            freeBytes = 10_000_000_000L,
            totalRamBytes = 8_000_000_000L,
            phantomState = ReadinessChecker.PhantomProcessState.RESTRICTED,
            developerOptionsEnabled = false,
            gpuInfo = softwareGpu,
            isZh = true
        )
        assertFalse(restrictedAndSw.hasBlocker)
        assertFalse(restrictedAndSw.allPassed)
        assertEquals(2, restrictedAndSw.warningCount)
        val phantomItem = restrictedAndSw.items.first { it.id == "phantom_procs" }
        assertEquals(ReadinessChecker.CheckStatus.WARN, phantomItem.status)
        assertEquals(ReadinessChecker.CheckAction.OPEN_DEVELOPER_OPTIONS, phantomItem.action)
        assertEquals(ReadinessChecker.CheckStatus.WARN, restrictedAndSw.items.first { it.id == "gpu" }.status)

        val unknownEn = ReadinessChecker.evaluateEnvironmentPreflight(
            sdkInt = 35,
            androidRelease = "15",
            supportedAbis = listOf("x86_64"),
            kernelRelease = "6.1.0",
            pageSizeBytes = 16384L,
            freeBytes = 10_000_000_000L,
            totalRamBytes = 8_000_000_000L,
            phantomState = ReadinessChecker.PhantomProcessState.UNKNOWN,
            developerOptionsEnabled = true,
            gpuInfo = glesGpu,
            isZh = false
        )
        assertFalse(unknownEn.hasBlocker)
        assertEquals(1, unknownEn.warningCount)
        assertTrue(unknownEn.items.all { it.title.isNotBlank() && it.detail.isNotBlank() })
    }
}
