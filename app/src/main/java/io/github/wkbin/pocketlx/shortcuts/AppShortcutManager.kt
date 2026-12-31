package io.github.wkbin.pocketlx.shortcuts

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import io.github.wkbin.pocketlx.MainActivity
import io.github.wkbin.pocketlx.container.LinuxContainer
import java.io.File
import java.util.Locale

object AppShortcutManager {

    fun pinShortcut(
        context: Context,
        container: LinuxContainer,
        label: String,
        execCommand: String,
        iconFile: File? = null,
        terminalApp: Boolean = false
    ): Boolean {
        if (!ShortcutManagerCompat.isRequestPinShortcutSupported(context)) {
            return false
        }
        val cleanLabel = label.trim().ifEmpty { container.name }
        val idHash = (container.id + "|" + cleanLabel + "|" + execCommand).hashCode().toUInt().toString(16)
        val shortcutId = "plx_${container.id}_$idHash"

        val launchIntent = Intent(context, MainActivity::class.java).apply {
            action = MainActivity.ACTION_LAUNCH_SHORTCUT
            putExtra(MainActivity.EXTRA_CONTAINER_ID, container.id)
            putExtra(MainActivity.EXTRA_AUTO_LAUNCH_EXEC, execCommand)
            putExtra(MainActivity.EXTRA_AUTO_LAUNCH_LABEL, cleanLabel)
            putExtra(MainActivity.EXTRA_TERMINAL_APP, terminalApp)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }

        val bitmap = buildShortcutBitmap(iconFile, cleanLabel)
        val shortcut = ShortcutInfoCompat.Builder(context, shortcutId)
            .setShortLabel(cleanLabel.take(24))
            .setLongLabel("$cleanLabel (${container.name})".take(48))
            .setIcon(IconCompat.createWithBitmap(bitmap))
            .setIntent(launchIntent)
            .build()

        return ShortcutManagerCompat.requestPinShortcut(context, shortcut, null)
    }

    private fun buildShortcutBitmap(iconFile: File?, label: String): Bitmap {
        val size = 192
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)

        val decoded = if (iconFile != null && iconFile.exists() && iconFile.isFile) {
            runCatching { BitmapFactory.decodeFile(iconFile.absolutePath) }.getOrNull()
        } else null

        if (decoded != null) {
            val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#162032") }
            canvas.drawRoundRect(RectF(8f, 8f, size - 8f, size - 8f), 42f, 42f, bg)
            val pad = 26f
            val dst = RectF(pad, pad, size - pad, size - pad)
            canvas.drawBitmap(decoded, null, dst, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
            decoded.recycle()
            return bmp
        }

        val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#1D5FA7") }
        canvas.drawRoundRect(RectF(8f, 8f, size - 8f, size - 8f), 42f, 42f, bg)
        val ch = label.trim().firstOrNull()?.uppercase(Locale.getDefault()) ?: "L"
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 86f
            textAlign = Paint.Align.CENTER
            typeface = Typeface.DEFAULT_BOLD
        }
        val y = size / 2f - (textPaint.descent() + textPaint.ascent()) / 2f
        canvas.drawText(ch, size / 2f, y, textPaint)
        return bmp
    }
}
