package io.github.wkbin.pocketlx.clipboard

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import androidx.test.core.app.ApplicationProvider
import io.github.wkbin.pocketlx.display.PocketLxDisplayNative
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ClipboardLoopGuardTest {

    private class FakeClipboardSink : ClipboardSyncManager.ClipboardSink {
        val pushedToGuest = mutableListOf<String>()
        val pushedImagesToGuest = mutableListOf<Pair<ByteArray, Int>>()
        var registeredListener: PocketLxDisplayNative.ClipboardListener? = null
        var registeredImageListener: PocketLxDisplayNative.ClipboardImageListener? = null

        override fun setHostClipboard(text: String) {
            pushedToGuest.add(text)
        }

        override fun setClipboardCallback(listener: PocketLxDisplayNative.ClipboardListener) {
            registeredListener = listener
        }

        override fun setHostClipboardImage(data: ByteArray, mimeId: Int) {
            pushedImagesToGuest.add(data to mimeId)
        }

        override fun setClipboardImageCallback(listener: PocketLxDisplayNative.ClipboardImageListener) {
            registeredImageListener = listener
        }
    }

    @Test
    fun hostToGuestEchoDoesNotRetriggerSetPrimaryClipAndNewGuestTextUpdatesHost() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val sink = FakeClipboardSink()
        val manager = ClipboardSyncManager(ctx, sink, mainPoster = { it.run() }, ioPoster = { it.run() })

        manager.start()
        manager.onHostWindowFocusChanged(true)

        // 1. Host sets primary clip -> pushes once to guest
        cm.setPrimaryClip(ClipData.newPlainText("host", "HostText_ABC"))
        assertEquals(listOf("HostText_ABC"), sink.pushedToGuest)

        // 2. Guest echoes the exact same text back -> must NOT re-trigger setPrimaryClip or re-push
        var primaryClipNotifications = 0
        val countListener = ClipboardManager.OnPrimaryClipChangedListener { primaryClipNotifications++ }
        cm.addPrimaryClipChangedListener(countListener)

        sink.registeredListener?.onGuestClipboardChanged("HostText_ABC")
        assertEquals("Echoed host text must not call setPrimaryClip", 0, primaryClipNotifications)
        assertEquals(listOf("HostText_ABC"), sink.pushedToGuest)

        // 3. Genuine new guest text -> updates Android ClipboardManager once without echoing back to guest
        sink.registeredListener?.onGuestClipboardChanged("GuestNew_中文")
        assertEquals(1, primaryClipNotifications)
        assertEquals("GuestNew_中文", cm.primaryClip?.getItemAt(0)?.text?.toString())
        assertEquals("Guest text must not bounce back to guest", listOf("HostText_ABC"), sink.pushedToGuest)

        // 4. Duplicate guest notification for same text is also ignored
        sink.registeredListener?.onGuestClipboardChanged("GuestNew_中文")
        assertEquals(1, primaryClipNotifications)

        cm.removePrimaryClipChangedListener(countListener)
        manager.stop()
    }

    @Test
    fun rapidHostUpdateFollowedByDelayedGuestEchoDoesNotOverwriteNewHostClipboard() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val sink = FakeClipboardSink()
        val manager = ClipboardSyncManager(ctx, sink, mainPoster = { it.run() }, ioPoster = { it.run() })

        manager.start()
        manager.onHostWindowFocusChanged(true)

        // Rapid host clipboard sequence A -> B
        cm.setPrimaryClip(ClipData.newPlainText("host", "HostValue_A"))
        cm.setPrimaryClip(ClipData.newPlainText("host", "HostValue_B"))
        assertEquals(listOf("HostValue_A", "HostValue_B"), sink.pushedToGuest)

        var clipWrites = 0
        val listener = ClipboardManager.OnPrimaryClipChangedListener { clipWrites++ }
        cm.addPrimaryClipChangedListener(listener)

        // Delayed guest echo of older HostValue_A must be dropped and never overwrite HostValue_B
        sink.registeredListener?.onGuestClipboardChanged("HostValue_A")
        assertEquals(0, clipWrites)
        assertEquals("HostValue_B", cm.primaryClip?.getItemAt(0)?.text?.toString())

        cm.removePrimaryClipChangedListener(listener)
        manager.stop()
    }

    @Test
    fun guestImageUpdatesHostClipboardAndSuppressesDuplicateEcho() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val sink = FakeClipboardSink()
        val manager = ClipboardSyncManager(ctx, sink, mainPoster = { it.run() }, ioPoster = { it.run() })

        assertEquals("image/png", ClipboardSyncManager.mimeIdToMimeType(PocketLxDisplayNative.CLIP_MIME_PNG))
        assertEquals("png", ClipboardSyncManager.mimeIdToExtension(PocketLxDisplayNative.CLIP_MIME_PNG))
        assertEquals("image/jpeg", ClipboardSyncManager.mimeIdToMimeType(PocketLxDisplayNative.CLIP_MIME_JPEG))
        assertEquals("jpg", ClipboardSyncManager.mimeIdToExtension(PocketLxDisplayNative.CLIP_MIME_JPEG))
        assertEquals("image/webp", ClipboardSyncManager.mimeIdToMimeType(PocketLxDisplayNative.CLIP_MIME_WEBP))
        assertEquals("webp", ClipboardSyncManager.mimeIdToExtension(PocketLxDisplayNative.CLIP_MIME_WEBP))

        manager.start()
        var writes = 0
        val listener = ClipboardManager.OnPrimaryClipChangedListener { writes++ }
        cm.addPrimaryClipChangedListener(listener)

        val fakePng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3)
        sink.registeredImageListener?.onGuestClipboardImageChanged(fakePng, PocketLxDisplayNative.CLIP_MIME_PNG)
        assertEquals(1, writes)
        assertEquals(0, sink.pushedImagesToGuest.size)
        val uri = cm.primaryClip?.getItemAt(0)?.uri
        assertEquals(true, uri != null)

        // Duplicate notification must be suppressed
        sink.registeredImageListener?.onGuestClipboardImageChanged(fakePng, PocketLxDisplayNative.CLIP_MIME_PNG)
        assertEquals(1, writes)

        cm.removePrimaryClipChangedListener(listener)
        manager.stop()
    }

    @Test
    fun nonPngGuestImageDoesNotEchoBackToGuest() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val sink = FakeClipboardSink()
        val manager = ClipboardSyncManager(ctx, sink, mainPoster = { it.run() }, ioPoster = { it.run() })

        manager.start()
        manager.onHostWindowFocusChanged(true)

        val bmp = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
        val jpegOut = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 90, jpegOut)
        bmp.recycle()
        val jpegBytes = jpegOut.toByteArray()

        sink.registeredImageListener?.onGuestClipboardImageChanged(
            jpegBytes,
            PocketLxDisplayNative.CLIP_MIME_JPEG
        )
        manager.syncHostClipboardToGuest()

        assertEquals(
            "Non-PNG guest image must not bounce back to guest after host clipboard callback",
            0,
            sink.pushedImagesToGuest.size
        )

        manager.stop()
    }
}
