package io.github.wkbin.pocketlx

object PocketLxNative {
    init {
        System.loadLibrary("pocketlx_jni")
    }

    fun ensureLoaded() {
        // Accessing PocketLxNative triggers the init block above.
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

    external fun nativeSpawnRoot(
        suPath: String,
        rootHelperPath: String,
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

    external fun nativeExtractTarZst(
        archivePath: String,
        destDir: String,
        progressCallback: PocketLxZstdNative.ProgressListener?
    ): Int
}

object PocketLxZstdNative {
    init {
        PocketLxNative.ensureLoaded()
    }

    fun interface ProgressListener {
        fun onProgress(bytesRead: Long, totalBytes: Long)
    }

    external fun nativeExtractTarZst(
        archivePath: String,
        destDir: String,
        progressCallback: ProgressListener?
    ): Int
}
