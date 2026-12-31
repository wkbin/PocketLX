package io.github.wkbin.pocketlx

import android.content.Context
import android.view.View
import androidx.test.core.app.ApplicationProvider
import io.github.wkbin.pocketlx.ui.PocketLxSplashView
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PocketLxSplashViewTest {

    @Test
    fun splashLifecycleTogglesVisibilityAndStatusCleanly() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val splash = PocketLxSplashView(context)

        splash.showBooting("正在初始化显示引擎…")
        assertEquals(View.VISIBLE, splash.visibility)
        assertEquals("正在初始化显示引擎…", splash.statusText)

        splash.updateStatus("正在启动 Wayland / GPU…")
        assertEquals("正在启动 Wayland / GPU…", splash.statusText)

        splash.hideImmediate()
        assertEquals(View.GONE, splash.visibility)
    }
}
