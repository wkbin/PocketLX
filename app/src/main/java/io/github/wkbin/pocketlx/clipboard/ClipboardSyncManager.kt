package io.github.wkbin.pocketlx.clipboard

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import io.github.wkbin.pocketlx.display.DesktopSurfaceController
import io.github.wkbin.pocketlx.display.PocketLxDisplayNative
import java.security.MessageDigest

/**
 * Bidirectional host <-> guest clipboard synchronizer with SHA-256 echo-loop
 * prevention and Android 10+ window-focus clipboard access handling.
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
    }
) : PocketLxDisplayNative.ClipboardListener {

    interface ClipboardSink {
        fun setHostClipboard(text: String)
        fun setClipboardCallback(listener: PocketLxDisplayNative.ClipboardListener)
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
    }

    constructor(
        context: Context,
        surfaceController: DesktopSurfaceController
    ) : this(context, DesktopSurfaceClipboardSink(surfaceController))

    companion object {
        private const val TAG = "PocketLX_Clipboard"
        private const val CLIP_LABEL = "PocketLX"

        fun sha256(text: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
            val bytes = digest.digest(text.toByteArray(Charsets.UTF_8))
            val hex = StringBuilder(bytes.size * 2)
            for (b in bytes) {
                val v = b.toInt() and 0xFF
                hex.append(Character.forDigit(v ushr 4, 16))
                hex.append(Character.forDigit(v and 0x0F, 16))
            }
            return hex.toString()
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
     * ensures text copied in another Android app syncs immediately on return.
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
        val text = readPrimaryClipText(cm) ?: return
        if (text.isEmpty()) return

        val hash = sha256(text)
        synchronized(lock) {
            if (!enabled) return
            if (hash == lastHostHash || hash == lastGuestHash) {
                return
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
        }

        try {
            sink.setHostClipboard(text)
        } catch (t: Throwable) {
            Log.w(TAG, "Failed pushing host clipboard to guest", t)
        }
    }

    override fun onGuestClipboardChanged(text: String) {
        if (text.isEmpty()) return
        val hash = sha256(text)
        val capturedHostGen: Long
        val capturedGuestGen: Long
        synchronized(lock) {
            if (!enabled) return
            if (hash == lastHostHash) {
                recentHostEchoes.clear()
                return
            }
            if (hash == lastGuestHash) {
                return
            }
            val echoedHostGen = recentHostEchoes.remove(hash)
            if (echoedHostGen != null && echoedHostGen < hostGen) {
                Log.d(TAG, "Ignoring stale guest echo (echoedGen=$echoedHostGen < hostGen=$hostGen)")
                return
            }
            recentHostEchoes.clear()
            lastGuestHash = hash
            capturedHostGen = hostGen
            capturedGuestGen = ++guestGen
        }

        mainPoster.invoke(Runnable {
            val cm: ClipboardManager?
            synchronized(lock) {
                if (!started || !enabled) return@Runnable
                if (hostGen != capturedHostGen || guestGen != capturedGuestGen) {
                    Log.d(
                        TAG,
                        "Dropping stale guest clipboard write (hostGen=$hostGen/$capturedHostGen, guestGen=$guestGen/$capturedGuestGen)"
                    )
                    return@Runnable
                }
                if (lastHostHash == hash) {
                    return@Runnable
                }
                lastHostHash = hash
                cm = clipboardManager
                    ?: (context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager)
                        .also { clipboardManager = it }
            }
            if (cm == null) return@Runnable
            try {
                cm.setPrimaryClip(ClipData.newPlainText(CLIP_LABEL, text))
            } catch (t: Throwable) {
                Log.w(TAG, "Failed writing guest clipboard to Android ClipboardManager", t)
            }
        })
    }

    private fun readPrimaryClipText(cm: ClipboardManager?): String? {
        if (cm == null) return null
        return try {
            if (!cm.hasPrimaryClip()) return null
            val clip = cm.primaryClip ?: return null
            if (clip.itemCount <= 0) return null
            clip.getItemAt(0)?.coerceToText(context)?.toString()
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
