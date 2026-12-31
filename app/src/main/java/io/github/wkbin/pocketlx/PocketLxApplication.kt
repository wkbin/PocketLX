package io.github.wkbin.pocketlx

import android.app.Application
import io.github.wkbin.pocketlx.settings.PocketLxSettings

class PocketLxApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        PocketLxSettings.applyAppLanguage(this)
    }
}
