package io.github.wkbin.pocketlx

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.test.core.app.ApplicationProvider
import io.github.wkbin.pocketlx.ui.WavyCircularProgressView
import io.github.wkbin.pocketlx.ui.WavyLinearProgressView
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WavyProgressViewTest {

    private fun renderView(view: View, width: Int, height: Int) {
        val wSpec = View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY)
        val hSpec = View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
        view.measure(wSpec, hSpec)
        view.layout(0, 0, view.measuredWidth, view.measuredHeight)
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bmp))
        bmp.recycle()
    }

    @Test
    fun wavyLinearDrawsAllStatesSafely() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val view = WavyLinearProgressView(context)
        view.isIndeterminate = true
        renderView(view, 400, 48)

        view.isIndeterminate = false
        for (pct in listOf(0, 50, 100)) {
            view.setProgressCompat(pct, animate = false)
            renderView(view, 400, 48)
        }
        assertTrue(view.measuredWidth == 400)
    }

    @Test
    fun wavyCircularDrawsAllStatesSafely() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val view = WavyCircularProgressView(context)
        view.resetIndeterminate()
        renderView(view, 180, 180)

        view.isIndeterminate = false
        for (pct in listOf(0, 50, 100)) {
            view.progress = pct
            renderView(view, 180, 180)
        }
        view.setCompleted()
        renderView(view, 180, 180)

        view.setFailed()
        renderView(view, 180, 180)
        assertTrue(view.measuredWidth == 180)
    }
}
