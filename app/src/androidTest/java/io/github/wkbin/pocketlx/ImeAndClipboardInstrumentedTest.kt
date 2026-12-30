package io.github.wkbin.pocketlx

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.text.InputType
import android.view.inputmethod.EditorInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.wkbin.pocketlx.display.DesktopSurfaceController
import io.github.wkbin.pocketlx.display.PocketLxDisplayNative
import io.github.wkbin.pocketlx.ime.LxImeInputView
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class ImeAndClipboardInstrumentedTest {

    private lateinit var testDir: File

    @Before
    fun setUp() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        testDir = File(ctx.cacheDir, "ime_clip_test_${System.nanoTime()}").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        testDir.deleteRecursively()
    }

    private fun readExact(input: InputStream, size: Int): ByteArray {
        val buf = ByteArray(size)
        var off = 0
        while (off < size) {
            val n = input.read(buf, off, size - off)
            assertTrue("Unexpected EOF reading $size bytes (got $off)", n > 0)
            off += n
        }
        return buf
    }

    private data class ImePacket(
        val magic: Int,
        val type: Int,
        val flags: Int,
        val cursorBegin: Int,
        val cursorEnd: Int,
        val payload: String
    )

    private fun readImePacket(input: InputStream): ImePacket {
        val hdr = readExact(input, 20)
        val bb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN)
        val magic = bb.int
        val type = bb.short.toInt() and 0xFFFF
        val flags = bb.short.toInt() and 0xFFFF
        val cursorBegin = bb.int
        val cursorEnd = bb.int
        val len = bb.int
        val payloadBytes = if (len > 0) readExact(input, len) else ByteArray(0)
        return ImePacket(magic, type, flags, cursorBegin, cursorEnd, String(payloadBytes, Charsets.UTF_8))
    }

    @Test
    fun lxImeInputViewAndNativeBridgesExchangeUtf8ImeAndClipboardPackets() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val waylandSock = File(testDir, "wayland-0")
        val gpuSock = File(testDir, ".pocketlx_gpu")
        val imeSock = File(testDir, ".pocketlx_ime")
        val clipSock = File(testDir, ".pocketlx_clip")

        val controller = DesktopSurfaceController(ctx)
        assertTrue(
            "DesktopSurfaceController.startSession should succeed",
            controller.startSession(waylandSock.absolutePath, gpuSock.absolutePath)
        )

        try {
            assertTrue(".pocketlx_ime socket should exist", imeSock.exists())
            assertTrue(".pocketlx_clip socket should exist", clipSock.exists())

            LocalSocket(LocalSocket.SOCKET_STREAM).use { imeClient ->
                imeClient.connect(LocalSocketAddress(imeSock.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
                imeClient.soTimeout = 3_000

                LocalSocket(LocalSocket.SOCKET_STREAM).use { clipClient ->
                    clipClient.connect(LocalSocketAddress(clipSock.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
                    clipClient.soTimeout = 3_000

                    // Give epoll thread a brief moment to accept both clients
                    Thread.sleep(50)

                    // 1. Verify LxImeInputView EditorInfo + setComposingText("ni") + commitText("你好世界")
                    val imeView = LxImeInputView(ctx)
                    imeView.setSurfaceController(controller)
                    val editorInfo = EditorInfo()
                    val ic = imeView.onCreateInputConnection(editorInfo)
                    assertNotNull(ic)
                    assertEquals(
                        InputType.TYPE_CLASS_TEXT,
                        editorInfo.inputType and InputType.TYPE_MASK_CLASS
                    )
                    assertEquals(
                        0,
                        editorInfo.inputType and InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                    )

                    assertTrue(ic.setComposingText("ni", 1))
                    val preeditPkt = readImePacket(imeClient.inputStream)
                    assertEquals(0x504C5849, preeditPkt.magic)
                    assertEquals(1, preeditPkt.type) // PREEDIT
                    assertEquals("ni", preeditPkt.payload)

                    assertTrue(ic.commitText("你好世界", 1))
                    val clearPkt = readImePacket(imeClient.inputStream)
                    assertEquals(0x504C5849, clearPkt.magic)
                    assertEquals(1, clearPkt.type) // PREEDIT clear
                    assertEquals("", clearPkt.payload)

                    val commitPkt = readImePacket(imeClient.inputStream)
                    assertEquals(0x504C5849, commitPkt.magic)
                    assertEquals(2, commitPkt.type) // COMMIT
                    assertEquals("你好世界", commitPkt.payload)

                    // 2. Verify host -> guest clipboard packet (PLXC origin=1)
                    controller.setHostClipboard("PocketLX测试")
                    val clipHdrBytes = readExact(clipClient.inputStream, 16)
                    val clipBb = ByteBuffer.wrap(clipHdrBytes).order(ByteOrder.LITTLE_ENDIAN)
                    assertEquals(0x504C5843, clipBb.int)
                    assertEquals(1, clipBb.int) // HOST_TO_GUEST
                    val clipLen = clipBb.int
                    assertEquals(0, clipBb.int)
                    val clipPayload = String(readExact(clipClient.inputStream, clipLen), Charsets.UTF_8)
                    assertEquals("PocketLX测试", clipPayload)

                    // 3. Verify guest -> host clipboard callback (PLXC origin=2)
                    val receivedLatch = CountDownLatch(1)
                    val receivedText = AtomicReference<String?>()
                    controller.setClipboardCallback(PocketLxDisplayNative.ClipboardListener { text ->
                        receivedText.set(text)
                        receivedLatch.countDown()
                    })

                    val guestBytes = "GuestClip中文".toByteArray(Charsets.UTF_8)
                    val outPkt = ByteBuffer.allocate(16 + guestBytes.size).order(ByteOrder.LITTLE_ENDIAN).apply {
                        putInt(0x504C5843)
                        putInt(2) // GUEST_TO_HOST
                        putInt(guestBytes.size)
                        putInt(0)
                        put(guestBytes)
                    }.array()
                    clipClient.outputStream.write(outPkt)
                    clipClient.outputStream.flush()

                    assertTrue(
                        "Timed out waiting for guest clipboard callback",
                        receivedLatch.await(3, TimeUnit.SECONDS)
                    )
                    assertEquals("GuestClip中文", receivedText.get())
                }
            }
        } finally {
            controller.destroy()
        }
    }
}
