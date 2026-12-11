package com.kalaiselvan.ride

import android.app.Application
import com.kalaiselvan.ride.logs.CrashLogHandler
import com.kalaiselvan.ride.logs.LogBuildConfig
import com.kalaiselvan.ride.logs.LogLevel
import com.kalaiselvan.ride.logs.LogStore

/**
 * Process entry point of the internal test build: it makes the crash handler active
 * before any UI or service starts. The release build does nothing here.
 */
class MyRideApp : Application() {
    override fun onCreate() {
        super.onCreate()
        if (!LogBuildConfig.DETAIL_LOGS) return
        CrashLogHandler.install(this)
        LogStore.logEvent(
            "App process started (pid=${android.os.Process.myPid()})",
            LogLevel.INFO,
            "App"
        )
    }
}
