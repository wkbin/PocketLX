package io.github.wkbin.pocketlx.clipboard

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.FileProvider
import io.github.wkbin.pocketlx.display.DesktopSurfaceController
import io.github.wkbin.pocketlx.display.PocketLxDisplayNative
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.Executors

/**
 * Bidirectional host <-> guest clipboard synchronizer for UTF-8 text and images
 * (PNG / JPEG / WEBP / GIF / BMP) with SHA-256 echo-loop prevention and
 * Android 10+ window-focus clipboard access handling.
 */
class ClipboardSyncManager(
    private val context: Context,
    private val sink: ClipboardSink,
    private val mainPoster: (Runnable) -> Unit = { runnable ->
        if (Looper.myLooper() == Looper.getMainLooper()) {
            runnable.run()
        } else {
            Handler(Looper.getMainLooper()).post(runnable)
        }
    },
    private val ioPoster: (Runnable) -> Unit = { runnable ->
        defaultImageExecutor.execute(runnable)
    }
) : PocketLxDisplayNative.ClipboardListener, PocketLxDisplayNative.ClipboardImageListener {

    interface ClipboardSink {
        fun setHostClipboard(text: String)
        fun setClipboardCallback(listener: PocketLxDisplayNative.ClipboardListener)
        fun setHostClipboardImage(data: ByteArray, mimeId: Int) {}
        fun setClipboardImageCallback(listener: PocketLxDisplayNative.ClipboardImageListener) {}
    }

    class DesktopSurfaceClipboardSink(
        private val controller: DesktopSurfaceController
    ) : ClipboardSink {
        override fun setHostClipboard(text: String) {
            controller.setHostClipboard(text)
        }

        override fun setClipboardCallback(listener: PocketLxDisplayNative.ClipboardListener) {
            controller.setClipboardCallback(listener)
        }

        override fun setHostClipboardImage(data: ByteArray, mimeId: Int) {
            controller.setHostClipboardImage(data, mimeId)
        }

        override fun setClipboardImageCallback(listener: PocketLxDisplayNative.ClipboardImageListener) {
            controller.setClipboardImageCallback(listener)
        }
    }

    constructor(
        context: Context,
        surfaceController: DesktopSurfaceController
    ) : this(context, DesktopSurfaceClipboardSink(surfaceController))

    companion object {
        private const val TAG = "PocketLX_Clipboard"
        private const val CLIP_LABEL = "PocketLX"
        const val MAX_IMAGE_BYTES = 16 * 1024 * 1024
        private val defaultImageExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "PocketLX-ClipIO").apply { isDaemon = true }
        }

        fun sha256(text: String): String = sha256(text.toByteArray(Charsets.UTF_8))

        fun sha256(bytes: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256")
            val hash = digest.digest(bytes)
            val hex = StringBuilder(hash.size * 2)
            for (b in hash) {
                val v = b.toInt() and 0xFF
                hex.append(Character.forDigit(v ushr 4, 16))
                hex.append(Character.forDigit(v and 0x0F, 16))
            }
            return hex.toString()
        }

        fun mimeIdToMimeType(mimeId: Int): String = when (mimeId) {
            PocketLxDisplayNative.CLIP_MIME_PNG -> "image/png"
            PocketLxDisplayNative.CLIP_MIME_JPEG -> "image/jpeg"
            PocketLxDisplayNative.CLIP_MIME_WEBP -> "image/webp"
            PocketLxDisplayNative.CLIP_MIME_GIF -> "image/gif"
            PocketLxDisplayNative.CLIP_MIME_BMP -> "image/bmp"
            else -> "image/png"
        }

        fun mimeIdToExtension(mimeId: Int): String = when (mimeId) {
            PocketLxDisplayNative.CLIP_MIME_PNG -> "png"
            PocketLxDisplayNative.CLIP_MIME_JPEG -> "jpg"
            PocketLxDisplayNative.CLIP_MIME_WEBP -> "webp"
            PocketLxDisplayNative.CLIP_MIME_GIF -> "gif"
            PocketLxDisplayNative.CLIP_MIME_BMP -> "bmp"
            else -> "png"
        }
    }

    private val lock = Any()
    private var clipboardManager: ClipboardManager? = null
    private var started = false
    private var enabled = true
    private var windowHasFocus = false

    private var lastHostHash: String? = null
    private var lastGuestHash: String? = null
    private var hostGen: Long = 0L
    private var guestGen: Long = 0L
    private val recentHostEchoes = LinkedHashMap<String, Long>()

    private val primaryClipListener = ClipboardManager.OnPrimaryClipChangedListener {
        syncHostClipboardToGuest()
    }

    fun start() {
        synchronized(lock) {
            if (started) return
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            clipboardManager = cm
            sink.setClipboardCallback(this)
            sink.setClipboardImageCallback(this)
            cm?.addPrimaryClipChangedListener(primaryClipListener)
            started = true
        }
        if (windowHasFocus) {
            syncHostClipboardToGuest()
        }
    }

    fun stop() {
        synchronized(lock) {
            if (!started) return
            clipboardManager?.removePrimaryClipChangedListener(primaryClipListener)
            started = false
        }
    }

    fun setEnabled(enable: Boolean) {
        synchronized(lock) {
            enabled = enable
        }
        if (enable && windowHasFocus) {
            syncHostClipboardToGuest()
        }
    }

    fun isEnabled(): Boolean = synchronized(lock) { enabled }

    /**
     * Must be called from Activity.onWindowFocusChanged(hasFocus).
     * Android 10+ denies background primaryClip reads; re-reading on focus gain
     * ensures text/images copied in another Android app sync immediately on return.
     */
    fun onHostWindowFocusChanged(hasFocus: Boolean) {
        val shouldSync: Boolean
        synchronized(lock) {
            windowHasFocus = hasFocus
            shouldSync = hasFocus && started && enabled
        }
        if (shouldSync) {
            syncHostClipboardToGuest()
        }
    }

    fun syncHostClipboardToGuest() {
        val cm: ClipboardManager?
        synchronized(lock) {
            if (!started || !enabled) return
            cm = clipboardManager
        }
        val clip = readPrimaryClip(cm) ?: return
        if (clip.itemCount <= 0) return
        val item = clip.getItemAt(0) ?: return

        val uri = item.uri
        if (uri != null) {
            val mime = runCatching { context.contentResolver.getType(uri) }.getOrNull()
                ?: if (clip.description?.hasMimeType("image/*") == true) "image/*" else null
            if (mime != null && mime.startsWith("image/")) {
                ioPoster.invoke(Runnable {
                    synchronized(lock) {
                        if (!started || !enabled) return@Runnable
                    }
                    val pngBytes = readImageAsPng(uri, mime) ?: return@Runnable
                    if (pngBytes.isEmpty() || pngBytes.size > MAX_IMAGE_BYTES) return@Runnable
                    val hash = "img:" + sha256(pngBytes)
                    if (recordHostHashIfNew(hash)) {
                        synchronized(lock) {
                            if (!started || !enabled) return@Runnable
                        }
                        try {
                            sink.setHostClipboardImage(pngBytes, PocketLxDisplayNative.CLIP_MIME_PNG)
                        } catch (t: Throwable) {
                            Log.w(TAG, "Failed pushing host clipboard image to guest", t)
                        }
                    }
                })
                return
            }
        }

        val text = runCatching { item.coerceToText(context)?.toString() }.getOrNull() ?: return
        if (text.isEmpty()) return

        val hash = sha256(text)
        if (!recordHostHashIfNew(hash)) {
            return
        }

        try {
            sink.setHostClipboard(text)
        } catch (t: Throwable) {
            Log.w(TAG, "Failed pushing host clipboard to guest", t)
        }
    }

    private fun recordHostHashIfNew(hash: String): Boolean {
        synchronized(lock) {
            if (!enabled) return false
            if (hash == lastHostHash || hash == lastGuestHash) {
                return false
            }
            hostGen++
            lastHostHash = hash
            recentHostEchoes[hash] = hostGen
            if (recentHostEchoes.size > 16) {
                val oldestKey = recentHostEchoes.keys.firstOrNull()
                if (oldestKey != null) {
                    recentHostEchoes.remove(oldestKey)
                }
            }
            return true
        }
    }

    private fun acceptGuestHash(hash: String): Pair<Long, Long>? {
        synchronized(lock) {
            if (!enabled) return null
            if (hash == lastHostHash) {
                recentHostEchoes.clear()
                return null
            }
            if (hash == lastGuestHash) {
                return null
            }
            val echoedHostGen = recentHostEchoes.remove(hash)
            if (echoedHostGen != null && echoedHostGen < hostGen) {
                Log.d(TAG, "Ignoring stale guest echo (echoedGen=$echoedHostGen < hostGen=$hostGen)")
                return null
            }
            recentHostEchoes.clear()
            lastGuestHash = hash
            return hostGen to (++guestGen)
        }
    }

    override fun onGuestClipboardChanged(text: String) {
        if (text.isEmpty()) return
        val hash = sha256(text)
        val (capturedHostGen, capturedGuestGen) = acceptGuestHash(hash) ?: return

        mainPoster.invoke(Runnable {
            val cm = prepareGuestWrite(hash, capturedHostGen, capturedGuestGen) ?: return@Runnable
            try {
                cm.setPrimaryClip(ClipData.newPlainText(CLIP_LABEL, text))
            } catch (t: Throwable) {
                Log.w(TAG, "Failed writing guest clipboard to Android ClipboardManager", t)
            }
        })
    }

    override fun onGuestClipboardImageChanged(data: ByteArray, mimeId: Int) {
        if (data.isEmpty() || data.size > MAX_IMAGE_BYTES) return
        val rawHash = "img:" + sha256(data)
        val (capturedHostGen, capturedGuestGen) = acceptGuestHash(rawHash) ?: return
        val payload = data.copyOf()
        val origMime = mimeIdToMimeType(mimeId)
        val origExt = mimeIdToExtension(mimeId)

        ioPoster.invoke(Runnable {
            synchronized(lock) {
                if (!started || !enabled || hostGen != capturedHostGen || guestGen != capturedGuestGen) {
                    return@Runnable
                }
            }
            var outBytes = payload
            var outMime = origMime
            var outExt = origExt
            var outHash = rawHash
            if (mimeId != PocketLxDisplayNative.CLIP_MIME_PNG) {
                val transcoded = transcodeToPng(payload)
                if (transcoded != null && transcoded.isNotEmpty() && transcoded.size <= MAX_IMAGE_BYTES) {
                    outBytes = transcoded
                    outMime = "image/png"
                    outExt = "png"
                    outHash = "img:" + sha256(transcoded)
                }
            }
            val uri = try {
                val clipDir = File(context.cacheDir, "clip").apply { mkdirs() }
                clipDir.listFiles()?.forEach { runCatching { it.delete() } }
                val outFile = File(clipDir, "clip_${System.currentTimeMillis()}.$outExt")
                outFile.writeBytes(outBytes)
                runCatching {
                    FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", outFile)
                }.getOrElse {
                    Uri.fromFile(outFile)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Failed staging guest clipboard image", t)
                return@Runnable
            }
            mainPoster.invoke(Runnable {
                val cm = prepareGuestWrite(rawHash, capturedHostGen, capturedGuestGen, outHash)
                    ?: return@Runnable
                try {
                    cm.setPrimaryClip(ClipData(CLIP_LABEL, arrayOf(outMime), ClipData.Item(uri)))
                } catch (t: Throwable) {
                    Log.w(TAG, "Failed writing guest clipboard image to Android ClipboardManager", t)
                }
            })
        })
    }

    private fun prepareGuestWrite(
        hash: String,
        capturedHostGen: Long,
        capturedGuestGen: Long,
        extraHostHash: String? = null
    ): ClipboardManager? {
        synchronized(lock) {
            if (!started || !enabled) return null
            if (hostGen != capturedHostGen || guestGen != capturedGuestGen) {
                Log.d(
                    TAG,
                    "Dropping stale guest clipboard write (hostGen=$hostGen/$capturedHostGen, guestGen=$guestGen/$capturedGuestGen)"
                )
                return null
            }
            if (lastHostHash == hash || (extraHostHash != null && lastHostHash == extraHostHash)) {
                return null
            }
            lastHostHash = extraHostHash ?: hash
            return clipboardManager
                ?: (context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager)
                    .also { clipboardManager = it }
        }
    }

    private fun transcodeToPng(raw: ByteArray): ByteArray? {
        return try {
            val bmp = BitmapFactory.decodeByteArray(raw, 0, raw.size) ?: return null
            val pngOut = ByteArrayOutputStream()
            val ok = bmp.compress(Bitmap.CompressFormat.PNG, 100, pngOut)
            bmp.recycle()
            if (ok) pngOut.toByteArray() else null
        } catch (t: Throwable) {
            Log.w(TAG, "Failed transcoding clipboard image to PNG: ${t.message}")
            null
        }
    }

    private fun readImageAsPng(uri: Uri, mime: String): ByteArray? {
        return try {
            val raw = context.contentResolver.openInputStream(uri)?.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(16 * 1024)
                var total = 0
                while (total < MAX_IMAGE_BYTES) {
                    val n = input.read(buf, 0, minOf(buf.size, MAX_IMAGE_BYTES - total))
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    total += n
                }
                if (total >= MAX_IMAGE_BYTES && input.read() != -1) {
                    return null
                }
                out.toByteArray()
            } ?: return null
            if (raw.isEmpty()) return null
            if (mime.equals("image/png", ignoreCase = true)) {
                raw
            } else {
                transcodeToPng(raw)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed reading clipboard image from URI: ${t.message}")
            null
        }
    }

    private fun readPrimaryClip(cm: ClipboardManager?): ClipData? {
        if (cm == null) return null
        return try {
            if (!cm.hasPrimaryClip()) return null
            cm.primaryClip
        } catch (se: SecurityException) {
            // Expected on Android 10+ if read occurs before window focus settles.
            Log.d(TAG, "Clipboard read deferred (no window focus): ${se.message}")
            null
        } catch (t: Throwable) {
            Log.w(TAG, "Unexpected clipboard read failure", t)
            null
        }
    }
}
