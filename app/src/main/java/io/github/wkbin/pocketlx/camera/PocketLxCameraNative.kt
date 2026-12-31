package io.github.wkbin.pocketlx.camera

import io.github.wkbin.pocketlx.PocketLxNative
import java.nio.ByteBuffer

object PocketLxCameraNative {
    init {
        PocketLxNative.ensureLoaded()
    }

    external fun nativeCreateServer(socketPath: String): Long
    external fun nativeAcceptSession(serverHandle: Long): Long
    external fun nativeSignalStop(serverHandle: Long)
    external fun nativeCloseServer(serverHandle: Long)
    external fun nativeSessionInfo(sessionHandle: Long, what: Int): Int
    external fun nativeSessionLive(sessionHandle: Long): Boolean
    external fun nativeEndSession(sessionHandle: Long)
    external fun nativeSubmitFrame(
        sessionHandle: Long,
        yBuffer: ByteBuffer,
        uBuffer: ByteBuffer,
        vBuffer: ByteBuffer,
        yRowStride: Int,
        uvRowStride: Int,
        uvPixelStride: Int,
        vRowStride: Int,
        vPixelStride: Int,
        srcWidth: Int,
        srcHeight: Int,
        rotationDeg: Int
    ): Boolean
}
