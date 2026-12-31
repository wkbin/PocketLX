package io.github.wkbin.pocketlx.display

import android.view.Surface

object PocketLxDisplayNative {
    init {
        System.loadLibrary("pocketlx_display")
    }

    fun ensureLoaded() {
        // Accessing PocketLxDisplayNative triggers the init block above.
    }

    const val CLIP_MIME_PNG = 1
    const val CLIP_MIME_JPEG = 2
    const val CLIP_MIME_WEBP = 3
    const val CLIP_MIME_GIF = 4
    const val CLIP_MIME_BMP = 5

    fun interface ClipboardListener {
        fun onGuestClipboardChanged(text: String)
    }

    fun interface ClipboardImageListener {
        fun onGuestClipboardImageChanged(data: ByteArray, mimeId: Int)
    }

    external fun nativeCreate(waylandSocketPath: String, gpuSocketPath: String): Long

    external fun nativeAttachSurface(
        handle: Long,
        displayId: Int,
        surface: Surface,
        width: Int,
        height: Int,
        dpi: Int,
        refreshHz: Float
    ): Boolean

    external fun nativeAttachSurfaceScaled(
        handle: Long,
        displayId: Int,
        surface: Surface,
        width: Int,
        height: Int,
        logicalWidth: Int,
        logicalHeight: Int,
        dpi: Int,
        refreshHz: Float
    ): Boolean

    external fun nativeResizeSurface(
        handle: Long,
        displayId: Int,
        width: Int,
        height: Int,
        dpi: Int,
        refreshHz: Float
    )

    external fun nativeResizeSurfaceScaled(
        handle: Long,
        displayId: Int,
        width: Int,
        height: Int,
        logicalWidth: Int,
        logicalHeight: Int,
        dpi: Int,
        refreshHz: Float
    )

    external fun nativeDetachSurface(handle: Long, displayId: Int)

    external fun nativeGetGpuInfoJson(handle: Long): String

    external fun nativeSetViewportTransform(
        handle: Long,
        displayId: Int,
        scale: Float,
        panX: Float,
        panY: Float
    )

    external fun nativeInjectPointer(
        handle: Long,
        displayId: Int,
        x: Float,
        y: Float,
        dx: Float,
        dy: Float,
        buttons: Int,
        vscroll: Float,
        hscroll: Float,
        isRelative: Boolean
    )

    external fun nativeInjectKey(
        handle: Long,
        linuxKeycode: Int,
        pressed: Boolean,
        modifiers: Int
    )

    external fun nativeInjectTextPreedit(
        handle: Long,
        text: String,
        cursorBegin: Int,
        cursorEnd: Int
    )

    external fun nativeInjectTextCommit(handle: Long, text: String)

    external fun nativeSetHostClipboard(handle: Long, text: String)

    external fun nativeSetHostClipboardImage(handle: Long, data: ByteArray, mimeId: Int)

    external fun nativeSetClipboardCallback(handle: Long, callback: ClipboardListener)

    external fun nativeSetClipboardImageCallback(handle: Long, callback: ClipboardImageListener)

    external fun nativeStartAudioServer(
        handle: Long,
        pulseSocketPath: String,
        playbackEnabled: Boolean,
        micEnabled: Boolean
    ): Boolean

    external fun nativeSetAudioConfig(
        handle: Long,
        playbackEnabled: Boolean,
        micEnabled: Boolean
    )

    external fun nativeStopAudioServer(handle: Long)

    external fun nativeDestroy(handle: Long)
}
