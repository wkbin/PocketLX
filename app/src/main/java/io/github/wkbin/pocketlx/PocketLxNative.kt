package io.github.wkbin.pocketlx

object PocketLxNative {
    init {
        System.loadLibrary("pocketlx_jni")
    }

    external fun nativeSpawn(
        loaderPath: String,
        rootfsPath: String,
        guestCmd: String,
        args: Array<String>,
        env: Array<String>,
        rows: Int,
        cols: Int,
        debugLog: Boolean
    ): IntArray?

    external fun nativeRead(fd: Int, buf: ByteArray): Int
    external fun nativeWrite(fd: Int, data: ByteArray): Int
    external fun nativeResize(fd: Int, rows: Int, cols: Int)
    external fun nativeWaitPid(pid: Int, noHang: Boolean): Int
    external fun nativeKill(pid: Int, sig: Int)
    external fun nativeClose(fd: Int)
}
