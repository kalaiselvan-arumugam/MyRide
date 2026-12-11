package com.kalaiselvan.ride.logs

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.core.content.FileProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object ExportManager {

    fun exportLogsAndShare(context: Context) {
        val appContext = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val content = buildExportText(appContext)
                val exportDir = File(appContext.cacheDir, "export")
                if (!exportDir.exists()) exportDir.mkdirs()

                val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
                val file = File(exportDir, "MyRide_Logs_$timestamp.txt")

                FileOutputStream(file).use { fos ->
                    fos.write(content.toByteArray(Charsets.UTF_8))
                }
                LogStore.logDebug("Export", "Log file written: ${file.name} (${content.length} chars)")

                val uri: Uri = FileProvider.getUriForFile(
                    appContext,
                    "com.kalaiselvan.ride.fileprovider",
                    file
                )

                val shareIntent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_SUBJECT, "MyRide Diagnostic & Hex Stream Export")
                    putExtra(Intent.EXTRA_STREAM, uri)
                    putExtra(Intent.EXTRA_TEXT, "Exported MyRide telemetry & hex trace logs.")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }

                val chooser = Intent.createChooser(shareIntent, "Export MyRide Logs").apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                withContext(Dispatchers.Main) {
                    appContext.startActivity(chooser)
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(appContext, "Export error: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    /** Build info first, then the event log, then any crash report saved by [CrashLogHandler]. */
    private fun buildExportText(context: Context): String {
        val sb = StringBuilder()
        sb.append("=== MyRide Device & Build Info ===\n")
        sb.append("Model: ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}\n")
        sb.append("Android: ${android.os.Build.VERSION.RELEASE} (SDK ${android.os.Build.VERSION.SDK_INT})\n")
        try {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            val code = androidx.core.content.pm.PackageInfoCompat.getLongVersionCode(info)
            sb.append("App: ${context.packageName} ${info.versionName} (code $code)\n")
        } catch (e: Exception) {
            sb.append("App: ${context.packageName} (version unknown: ${e.message})\n")
        }
        sb.append("\n")

        sb.append(LogStore.getFormattedExportText())
        sb.append("\n")

        if (LogBuildConfig.DETAIL_LOGS) {
            sb.append("--- Saved Crash Reports ---\n")
            val crashes = CrashLogHandler.getRecentCrashReports(context)
            if (crashes.isBlank()) {
                sb.append("None (the app saved no crash report)\n")
            } else {
                sb.append(crashes)
            }
        }
        return sb.toString()
    }

    internal fun formatSessionSummary(
        session: RideSession,
        speedUnit: com.kalaiselvan.ride.preferences.SpeedUnit
    ): String {
        val isMph = speedUnit == com.kalaiselvan.ride.preferences.SpeedUnit.MPH
        val distVal = if (isMph) com.kalaiselvan.ride.utils.UnitConversions.kmToMiles(session.distanceKm) else session.distanceKm
        val topSpeedVal = if (isMph) com.kalaiselvan.ride.utils.UnitConversions.kmhToMph(session.topSpeedKmh) else session.topSpeedKmh
        val avgSpeedVal = if (isMph) com.kalaiselvan.ride.utils.UnitConversions.kmhToMph(session.avgSpeedKmh) else session.avgSpeedKmh
        val fuelVal = if (isMph) com.kalaiselvan.ride.utils.UnitConversions.kmPerLitreToMpg(session.avgFuelMileage) else session.avgFuelMileage
        val distUnit = if (isMph) "MI" else "KM"
        val speedUnitStr = if (isMph) "MPH" else "KM/H"
        val fuelUnit = if (isMph) "MPG" else "KM/L"
        return """
            === MyRide Session: ${session.displayTitle} ===
            Date: ${session.formattedDate}
            Duration: ${session.formattedDuration}
            Distance: ${String.format(Locale.US, "%.1f", distVal)} $distUnit
            Top Speed: ${topSpeedVal.toInt()} $speedUnitStr
            Avg Speed: ${avgSpeedVal.toInt()} $speedUnitStr
            Max Lean Left: ${session.maxLeanLeft.toInt()}°
            Max Lean Right: ${session.maxLeanRight.toInt()}°
            Avg Fuel: ${String.format(Locale.US, "%.1f", fuelVal)} $fuelUnit
        """.trimIndent()
    }

    internal fun formatGpxShareText(
        session: RideSession,
        speedUnit: com.kalaiselvan.ride.preferences.SpeedUnit
    ): String {
        val isMph = speedUnit == com.kalaiselvan.ride.preferences.SpeedUnit.MPH
        val shareDist = if (isMph) com.kalaiselvan.ride.utils.UnitConversions.kmToMiles(session.distanceKm) else session.distanceKm
        val shareDistUnit = if (isMph) "MI" else "KM"
        return "GPX route recorded with MyRide (${String.format(Locale.US, "%.1f", shareDist)} $shareDistUnit)."
    }

    fun exportRideSession(context: Context, session: RideSession) {
        val appContext = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val speedUnit = com.kalaiselvan.ride.preferences.AppPreferences.getInstance(appContext).userPreferences.value.speedUnit
                val text = formatSessionSummary(session, speedUnit)

                val exportDir = File(appContext.cacheDir, "export")
                if (!exportDir.exists()) exportDir.mkdirs()

                val file = File(exportDir, "MyRide_Session_${session.id}.txt")
                FileOutputStream(file).use { it.write(text.toByteArray(Charsets.UTF_8)) }

                val uri: Uri = FileProvider.getUriForFile(
                    appContext,
                    "com.kalaiselvan.ride.fileprovider",
                    file
                )

                val shareIntent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_SUBJECT, "MyRide Session: ${session.displayTitle}")
                    putExtra(Intent.EXTRA_STREAM, uri)
                    putExtra(Intent.EXTRA_TEXT, text)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }

                val chooser = Intent.createChooser(shareIntent, "Share Ride Summary").apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                withContext(Dispatchers.Main) {
                    appContext.startActivity(chooser)
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(appContext, "Share error: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    /**
     * Exports a RideSession to an industry-standard GPX 1.1 XML track.
     * Fully compatible with Strava, Garmin Connect, Google Earth, Calimoto, and GPX viewers.
     */
    fun exportRideAsGpx(context: Context, session: RideSession) {
        if (session.breadcrumbs.isEmpty()) {
            Toast.makeText(context, "No GPS route data recorded for this ride", Toast.LENGTH_SHORT).show()
            return
        }
        val appContext = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val exportDir = File(appContext.cacheDir, "export")
                if (!exportDir.exists()) exportDir.mkdirs()

                val isoDateFmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
                    timeZone = java.util.TimeZone.getTimeZone("UTC")
                }

                val startTimeIso = isoDateFmt.format(Date(session.startTime))
                val escapedTitle = escapeXml(session.displayTitle)
                val speedUnit = com.kalaiselvan.ride.preferences.AppPreferences.getInstance(appContext).userPreferences.value.speedUnit
                val isMph = speedUnit == com.kalaiselvan.ride.preferences.SpeedUnit.MPH
                val descDist = if (isMph) com.kalaiselvan.ride.utils.UnitConversions.kmToMiles(session.distanceKm) else session.distanceKm
                val descDistUnit = if (isMph) "mi" else "km"
                val descSpeed = if (isMph) com.kalaiselvan.ride.utils.UnitConversions.kmhToMph(session.topSpeedKmh) else session.topSpeedKmh
                val descSpeedUnit = if (isMph) "mph" else "km/h"

                val sb = java.lang.StringBuilder()
                sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
                sb.append("<gpx version=\"1.1\" creator=\"MyRide Motorcycle Companion App\"\n")
                sb.append("     xmlns=\"http://www.topografix.com/GPX/1/1\"\n")
                sb.append("     xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\"\n")
                sb.append("     xsi:schemaLocation=\"http://www.topografix.com/GPX/1/1 http://www.topografix.com/GPX/1/1/gpx.xsd\">\n")
                sb.append("  <metadata>\n")
                sb.append("    <name>$escapedTitle</name>\n")
                sb.append("    <time>$startTimeIso</time>\n")
                sb.append("  </metadata>\n")
                sb.append("  <trk>\n")
                sb.append("    <name>$escapedTitle</name>\n")
                sb.append("    <desc>Distance: ${String.format(Locale.US, "%.1f", descDist)} $descDistUnit, Top Speed: ${descSpeed.toInt()} $descSpeedUnit, Max Lean: L ${session.maxLeanLeft.toInt()}° / R ${session.maxLeanRight.toInt()}°</desc>\n")
                sb.append("    <trkseg>\n")

                for (pt in session.breadcrumbs) {
                    val timeIso = isoDateFmt.format(Date(pt.timestamp))
                    sb.append("      <trkpt lat=\"${pt.lat}\" lon=\"${pt.lon}\">\n")
                    sb.append("        <time>$timeIso</time>\n")
                    sb.append("        <extensions>\n")
                    sb.append("          <speed>${String.format(Locale.US, "%.2f", pt.speedKmh / 3.6f)}</speed>\n") // m/s in GPX standard
                    sb.append("          <lean>${String.format(Locale.US, "%.1f", pt.leanAngle)}</lean>\n")
                    sb.append("        </extensions>\n")
                    sb.append("      </trkpt>\n")
                }

                sb.append("    </trkseg>\n")
                sb.append("  </trk>\n")
                sb.append("</gpx>\n")

                val file = File(exportDir, "Ride_${session.id}.gpx")
                FileOutputStream(file).use { it.write(sb.toString().toByteArray(Charsets.UTF_8)) }

                val uri: Uri = FileProvider.getUriForFile(
                    appContext,
                    "com.kalaiselvan.ride.fileprovider",
                    file
                )

                val shareIntent = Intent(Intent.ACTION_SEND).apply {
                    type = "application/gpx+xml"
                    putExtra(Intent.EXTRA_SUBJECT, "MyRide GPX Route: ${session.formattedDate}")
                    putExtra(Intent.EXTRA_STREAM, uri)
                    putExtra(Intent.EXTRA_TEXT, formatGpxShareText(session, speedUnit))
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }

                val chooser = Intent.createChooser(shareIntent, "Share GPX Track").apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                withContext(Dispatchers.Main) {
                    appContext.startActivity(chooser)
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(appContext, "GPX export error: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    internal fun escapeXml(input: String): String = buildString(input.length) {
        for (ch in input) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&apos;")
                else -> append(ch)
            }
        }
    }
}
