package com.kalaiselvan.ride.logs

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Saves the in-memory log to a file when the app crashes, then lets Android show its
 * normal crash dialog. The next log export adds these reports, so a crash trace is
 * never lost with the process.
 */
object CrashLogHandler {
    private const val MAX_CRASH_FILES = 3
    private const val CRASH_DIR = "crash"

    @Volatile
    private var installed = false

    fun install(context: Context) {
        // Crash reports are a test-build feature: the release build keeps Android's default handler.
        if (!LogBuildConfig.DETAIL_LOGS) return
        if (installed) return
        synchronized(this) {
            if (installed) return
            installed = true
        }
        val appContext = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                LogStore.logError(
                    "Crash",
                    "FATAL: uncaught ${throwable.javaClass.name} in thread '${thread.name}'",
                    throwable
                )
                saveCrashReport(appContext)
            } catch (_: Throwable) {
                // Never let the crash handler hide the original crash.
            }
            if (previous != null) {
                previous.uncaughtException(thread, throwable)
            } else {
                android.os.Process.killProcess(android.os.Process.myPid())
                kotlin.system.exitProcess(10)
            }
        }
    }

    private fun crashDir(context: Context) = File(context.filesDir, CRASH_DIR)

    private fun saveCrashReport(context: Context) {
        val dir = crashDir(context)
        if (!dir.exists()) dir.mkdirs()
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val file = File(dir, "MyRide_Crash_$stamp.txt")
        file.writeText(LogStore.getFormattedExportText(), Charsets.UTF_8)
        dir.listFiles()
            ?.sortedByDescending { it.lastModified() }
            ?.drop(MAX_CRASH_FILES)
            ?.forEach { it.delete() }
    }

    /** Oldest report first, so the export reads in time order. Empty text when none exist. */
    fun getRecentCrashReports(context: Context): String {
        val files = try {
            crashDir(context).listFiles()?.sortedBy { it.lastModified() }.orEmpty()
        } catch (_: Exception) {
            return ""
        }
        if (files.isEmpty()) return ""
        val sb = StringBuilder()
        for (file in files) {
            sb.append("\n=== Saved crash report: ${file.name} ===\n")
            try {
                sb.append(file.readText(Charsets.UTF_8)).append('\n')
            } catch (e: Exception) {
                sb.append("Could not read report: ${e.message}\n")
            }
        }
        return sb.toString()
    }
}
