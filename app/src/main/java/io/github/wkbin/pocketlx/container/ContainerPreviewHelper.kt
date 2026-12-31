package io.github.wkbin.pocketlx.container

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import io.github.wkbin.pocketlx.rootfs.DesktopEnvironment

object ContainerPreviewHelper {
    @Volatile
    private var cachedThumb: Bitmap? = null

    private fun getWallpaperThumb(context: Context): Bitmap? {
        cachedThumb?.let { return it }
        synchronized(this) {
            cachedThumb?.let { return it }
            val loaded = runCatching {
                val opts = BitmapFactory.Options().apply { inSampleSize = 8 }
                context.assets.open("wallpapers/pocketlx_wallpaper.jpg").use { stream ->
                    BitmapFactory.decodeStream(stream, null, opts)
                }
            }.getOrNull()
            cachedThumb = loaded
            return loaded
        }
    }

    fun bindPreview(
        context: Context,
        container: LinuxContainer,
        imageView: ImageView,
        badgeView: TextView,
        dockView: View? = null
    ) {
        badgeView.text = container.desktopBadgeText()
        val accent = container.distro.accentColorHex.toInt()
        badgeView.setTextColor(accent)

        if (container.desktop == DesktopEnvironment.NONE) {
            imageView.setImageDrawable(
                GradientDrawable(
                    GradientDrawable.Orientation.TL_BR,
                    intArrayOf(0xFF0A1422.toInt(), 0xFF06090F.toInt())
                )
            )
            dockView?.visibility = View.GONE
        } else {
            val bmp = getWallpaperThumb(context)
            if (bmp != null) {
                imageView.setImageBitmap(bmp)
            } else {
                imageView.setImageDrawable(
                    GradientDrawable(
                        GradientDrawable.Orientation.TL_BR,
                        intArrayOf(accent and 0x55FFFFFF, Color.parseColor("#080C14"))
                    )
                )
            }
            dockView?.visibility = View.VISIBLE
        }
    }
}
