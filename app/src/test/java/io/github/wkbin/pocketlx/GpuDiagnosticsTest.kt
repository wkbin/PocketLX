package io.github.wkbin.pocketlx.display

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GpuDiagnosticsTest {

    @Test
    fun acceptsVulkanMaliAndAdrenoHardwareBackends() {
        val maliJson = """
            {"backend":"vulkan","vendor":"ARM","device":"Mali-G925-Immortalis MC12","driver":"52.0.0","active":true}
        """.trimIndent()
        val mali = GpuDiagnostics.parse(maliJson)
        assertEquals("vulkan", mali.backend)
        assertEquals("ARM", mali.vendor)
        assertTrue(mali.active)
        assertTrue(mali.isHardwareAccelerated())
        assertFalse(mali.isSoftwareFallback())
        assertTrue(GpuDiagnostics.validateHardwareGpu(mali).isSuccess)

        val adrenoJson = """
            {"backend":"vulkan","vendor":"Qualcomm","device":"Adreno (TM) 750","driver":"512.744.0","active":true}
        """.trimIndent()
        val adreno = GpuDiagnostics.parse(adrenoJson)
        assertEquals("vulkan", adreno.backend)
        assertEquals("Qualcomm", adreno.vendor)
        assertTrue(adreno.isHardwareAccelerated())
        assertFalse(adreno.isSoftwareFallback())
        assertTrue(GpuDiagnostics.validateHardwareGpu(adreno).isSuccess)
    }

    @Test
    fun acceptsGles32HardwareBackend() {
        val glesJson = """
            {"backend":"gles32","vendor":"ARM","device":"Mali-G78","driver":"OpenGL ES 3.2","active":true}
        """.trimIndent()
        val gles = GpuDiagnostics.parse(glesJson)
        assertEquals("gles32", gles.backend)
        assertTrue(gles.isHardwareAccelerated())
        assertFalse(gles.isSoftwareFallback())
        assertTrue(GpuDiagnostics.validateHardwareGpu(gles).isSuccess)
    }

    @Test
    fun rejectsAllSoftwareRenderersAndInactiveDevices() {
        val softwareCases = listOf(
            """{"backend":"vulkan","vendor":"Mesa","device":"llvmpipe (LLVM 18.1.3, 128 bits)","driver":"24.0.9","active":true}""",
            """{"backend":"vulkan","vendor":"Google","device":"SwiftShader Device (LLVM 10.0.0)","driver":"5.0","active":true}""",
            """{"backend":"gles32","vendor":"Mesa","device":"softpipe","driver":"24.0.9","active":true}""",
            """{"backend":"vulkan","vendor":"Mesa","device":"Lavapipe","driver":"24.0.9","active":true}""",
            """{"backend":"cpu","vendor":"Android","device":"Software Rasterizer","driver":"1.0","active":true}""",
            """{"backend":"vulkan","vendor":"ARM","device":"Mali-G925","driver":"52.0.0","active":false}"""
        )

        for (json in softwareCases) {
            val info = GpuDiagnostics.parse(json)
            assertFalse("Expected rejection for: $json", info.isHardwareAccelerated())
            assertTrue(
                "Expected validateHardwareGpu failure for: $json",
                GpuDiagnostics.validateHardwareGpu(info).isFailure
            )
        }

        val emptyInfo = GpuDiagnostics.parse("")
        assertEquals("none", emptyInfo.backend)
        assertFalse(emptyInfo.active)
        assertFalse(emptyInfo.isHardwareAccelerated())

        val badJson = GpuDiagnostics.parse("{invalid")
        assertEquals("none", badJson.backend)
        assertFalse(badJson.isHardwareAccelerated())
        assertTrue(badJson.error.isNotBlank())
    }
}
