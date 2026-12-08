package com.whatsgo.app

import android.app.Application
import android.os.Build
import com.whatsgo.app.core.crash.CrashLog
import com.whatsgo.app.di.AppContainer
import java.util.Date

class WhatsGoApp : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        // arm32 diagnostic: capture Go runtime fatal errors in Downloads.
        CrashLog.redirectStderrToDownloads(this)
        // arm32 diagnostic: markers in Downloads show how far startup got.
        CrashLog.writeMarker(this, "whatsgo-marker-1-start.txt",
            "onCreate started, Android ${Build.VERSION.SDK_INT}, ${Date()}")
        CrashLog.install(this)
        // the engine is opened later, off the main thread: see MainActivity
        container = AppContainer(this)
        CrashLog.writeMarker(this, "whatsgo-marker-2-ready.txt",
            "onCreate done, container ready, ${Date()}")
    }
}
