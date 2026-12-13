package io.github.openpause

import android.app.Application
import dagger.hilt.android.HiltAndroidApp
import io.github.openpause.presentation.home.clearIconCache

@HiltAndroidApp
class OpenPauseApp : Application() {
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // A smaller background process is less likely to be stopped by the system.
        if (level >= TRIM_MEMORY_UI_HIDDEN) clearIconCache()
    }
}
