package io.github.wkbin.pocketlx.display

import android.graphics.SurfaceTexture
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.system.Os
import android.view.Surface
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

@RunWith(AndroidJUnit4::class)
class DisplayGpuInstrumentedTest {

    private lateinit var testDir: File

    @Before
    fun setUp() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        testDir = File(ctx.cacheDir, "display_gpu_test_${System.nanoTime()}").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        testDir.deleteRecursively()
    }

    @Test
    fun vulkanHardwarePresenterWaylandAndGpuSocketsWorkOnDevice() {
        PocketLxDisplayNative.ensureLoaded()
        val waylandSock = File(testDir, "wayland-0")
        val gpuSock = File(testDir, ".pocketlx_gpu")

        val handle = PocketLxDisplayNative.nativeCreate(
            waylandSocketPath = waylandSock.absolutePath,
            gpuSocketPath = gpuSock.absolutePath
        )
        assertNotEquals("nativeCreate should return valid handle", 0L, handle)

        val surfaceTexture = SurfaceTexture(0).apply {
            setDefaultBufferSize(1280, 720)
        }
        val surface = Surface(surfaceTexture)
        try {
            val attached = PocketLxDisplayNative.nativeAttachSurface(
                handle = handle,
                displayId = 0,
                surface = surface,
                width = 1280,
                height = 720,
                dpi = 320,
                refreshHz = 60f
            )
            assertTrue("nativeAttachSurface should succeed on V2419A", attached)

            val gpuJson = PocketLxDisplayNative.nativeGetGpuInfoJson(handle)
            val gpuInfo = GpuDiagnostics.parse(gpuJson)
            assertTrue("GPU must be hardware-accelerated: $gpuJson", gpuInfo.isHardwareAccelerated())
            assertFalse("GPU must not be software fallback: $gpuJson", gpuInfo.isSoftwareFallback())
            assertEquals("Expected Vulkan backend on V2419A: $gpuJson", "vulkan", gpuInfo.backend)
            assertTrue("Expected non-empty GPU device/vendor: $gpuJson", gpuInfo.device.isNotBlank())

            assertTrue("Wayland socket should exist", waylandSock.exists())
            assertTrue("GPU server socket should exist", gpuSock.exists())

            // Connect to Wayland compositor stream socket
            LocalSocket(LocalSocket.SOCKET_STREAM).use { wlClient ->
                wlClient.connect(LocalSocketAddress(waylandSock.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
                assertTrue("Wayland client socket should be connected", wlClient.isConnected)
            }

            // Connect to PocketLxGpuServer SOCK_SEQPACKET socket and verify 16-byte handshake + memfd FD
            LocalSocket(LocalSocket.SOCKET_SEQPACKET).use { gpuClient ->
                gpuClient.soTimeout = 3_000
                gpuClient.connect(LocalSocketAddress(gpuSock.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
                assertTrue("GPU client socket should be connected", gpuClient.isConnected)

                val handshakeBuf = ByteArray(16)
                val n = gpuClient.inputStream.read(handshakeBuf)
                assertEquals("Expected 16-byte PocketLxGpuHandshake", 16, n)

                val bb = ByteBuffer.wrap(handshakeBuf).order(ByteOrder.LITTLE_ENDIAN)
                val magic = bb.int
                val version = bb.int
                val ringBytes = bb.int
                val maxPayload = bb.int
                assertEquals(0x504C5847, magic) // "PLXG"
                assertEquals(1, version)
                assertEquals(4 * 1024 * 1024, ringBytes)
                assertEquals(1024 * 1024, maxPayload)

                val fds = gpuClient.ancillaryFileDescriptors
                assertTrue("Expected ring memfd ancillary FD", fds != null && fds.isNotEmpty())
                fds?.forEach {
                    try {
                        Os.close(it)
                    } catch (_: Throwable) {
                    }
                }
            }

            PocketLxDisplayNative.nativeResizeSurface(handle, 0, 1920, 1080, 320, 60f)
            PocketLxDisplayNative.nativeSetViewportTransform(handle, 0, 1.5f, 12f, -8f)
            PocketLxDisplayNative.nativeDetachSurface(handle, 0)
        } finally {
            surface.release()
            surfaceTexture.release()
            PocketLxDisplayNative.nativeDestroy(handle)
        }

        assertFalse("Wayland socket should be unlinked on destroy", waylandSock.exists())
        assertFalse("GPU socket should be unlinked on destroy", gpuSock.exists())
    }

    @Test
    fun rejectsReleasedSurfaceAndInvalidHandleGracefully() {
        PocketLxDisplayNative.ensureLoaded()
        val waylandSock = File(testDir, "wayland-invalid")
        val gpuSock = File(testDir, ".pocketlx_gpu_invalid")

        val handle = PocketLxDisplayNative.nativeCreate(
            waylandSocketPath = waylandSock.absolutePath,
            gpuSocketPath = gpuSock.absolutePath
        )
        assertNotEquals(0L, handle)

        val st = SurfaceTexture(0)
        val releasedSurface = Surface(st)
        releasedSurface.release()
        st.release()

        try {
            val attachedReleased = PocketLxDisplayNative.nativeAttachSurface(
                handle = handle,
                displayId = 0,
                surface = releasedSurface,
                width = 640,
                height = 480,
                dpi = 240,
                refreshHz = 60f
            )
            assertFalse("Released surface must be rejected", attachedReleased)

            val attachedBadHandle = PocketLxDisplayNative.nativeAttachSurface(
                handle = 0L,
                displayId = 0,
                surface = releasedSurface,
                width = 640,
                height = 480,
                dpi = 240,
                refreshHz = 60f
            )
            assertFalse("Zero handle must be rejected", attachedBadHandle)

            val badHandleInfo = GpuDiagnostics.parse(PocketLxDisplayNative.nativeGetGpuInfoJson(0L))
            assertFalse(badHandleInfo.isHardwareAccelerated())
        } finally {
            PocketLxDisplayNative.nativeDestroy(handle)
        }
    }
}
