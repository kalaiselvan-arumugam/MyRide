package com.kalaiselvan.ride.logs

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/** Severity of one log line. Same idea as Log4j levels in a Java backend. */
enum class LogLevel { DEBUG, INFO, WARN, ERROR }

data class HexFrameEntry(
    val timestamp: String,
    val direction: String, // "RX" or "TX"
    val frameId: String,
    val hex: String
)

/**
 * One log event: time, level, tag (the class that logged it), message and an optional stack trace.
 * [render] produces the line you see in the DEV screen and in the exported .txt file.
 */
data class LogEvent(
    val timestamp: String,
    val level: LogLevel,
    val tag: String,
    val message: String,
    val trace: String? = null
) {
    fun render(): String {
        val sb = StringBuilder()
        sb.append('[').append(timestamp).append("] [").append(level.name).append("] [")
            .append(tag).append("] ").append(message)
        if (!trace.isNullOrBlank()) {
            trace.lineSequence().forEach { line ->
                if (line.isNotBlank()) sb.append("\n    ").append(line.trimEnd())
            }
        }
        return sb.toString()
    }
}

object LogStore {
    private const val MAX_LOGS_DETAIL = 1500
    private const val MAX_LOGS_BASIC = 250
    private const val MAX_FRAMES = 500
    private const val MAX_TRACE_LINES = 40
    private const val MAX_LOGCAT_CHARS = 3500
    private const val DEFAULT_TAG = "App"

    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault())

    /**
     * Detail logging runs only in the internal test build. The production build keeps
     * INFO, WARN and ERROR with the old 250-line buffer.
     * This is a compile-time constant, so the production build drops the DEBUG path.
     */
    private val isDetailLoggingEnabled: Boolean
        get() = LogBuildConfig.DETAIL_LOGS

    private val maxEvents: Int
        get() = if (LogBuildConfig.DETAIL_LOGS) MAX_LOGS_DETAIL else MAX_LOGS_BASIC

    private val _systemLogs = MutableStateFlow<List<String>>(emptyList())
    val systemLogs: StateFlow<List<String>> = _systemLogs.asStateFlow()

    private val _hexFrames = MutableStateFlow<List<HexFrameEntry>>(emptyList())
    val hexFrames: StateFlow<List<HexFrameEntry>> = _hexFrames.asStateFlow()

    @Volatile
    var isHexInspectionEnabled: Boolean = false

    private val hexQueue = ArrayDeque<HexFrameEntry>(MAX_FRAMES + 10)

    /** Newest entries are at index 0, the same order the DEV screen shows. */
    private val events = ArrayDeque<LogEvent>(MAX_LOGS_DETAIL + 10)

    /** Rendered text of the same entries, so the UI only copies strings and never re-renders them. */
    private val renderedLines = ArrayDeque<String>(MAX_LOGS_DETAIL + 10)

    private val lastThrottleAtMs = ConcurrentHashMap<String, Long>()

    private val _dtcCodes = MutableStateFlow<List<String>>(emptyList())
    val dtcCodes: StateFlow<List<String>> = _dtcCodes.asStateFlow()

    private val MAC_REGEX = Regex("([0-9A-Fa-f]{2}[:-]){5}([0-9A-Fa-f]{2})")
    private val API_KEY_REGEX = Regex("(?i)(api[_-]?key|token|auth)=([a-zA-Z0-9_\\-]+)")

    internal fun sanitize(input: String): String {
        return input
            .replace(MAC_REGEX, "[REDACTED_MAC]")
            .replace(API_KEY_REGEX, "$1=[REDACTED]")
    }

    /**
     * Writes one log line. Kept with a single required argument so the existing call
     * sites keep working; the level defaults to INFO.
     */
    fun logEvent(
        message: String,
        level: LogLevel = LogLevel.INFO,
        tag: String = DEFAULT_TAG,
        throwable: Throwable? = null
    ) {
        append(message, level, tag, throwable)
    }

    fun logDebug(tag: String, message: String) = append(message, LogLevel.DEBUG, tag, null)

    fun logWarn(tag: String, message: String, throwable: Throwable? = null) =
        append(message, LogLevel.WARN, tag, throwable)

    fun logError(tag: String, message: String, throwable: Throwable? = null) =
        append(message, LogLevel.ERROR, tag, throwable)

    /**
     * DEBUG line that repeats no more than once per [minIntervalMs] for the same [key].
     * Use it in timers and per-frame paths so the buffer stays useful.
     */
    fun logDebugThrottled(
        key: String,
        tag: String,
        message: String,
        minIntervalMs: Long = 5000L
    ) {
        val now = System.currentTimeMillis()
        val last = lastThrottleAtMs[key]
        if (last != null && now - last < minIntervalMs) return
        lastThrottleAtMs[key] = now
        append(message, LogLevel.DEBUG, tag, null)
    }

    @Synchronized
    private fun append(message: String, level: LogLevel, tag: String, throwable: Throwable?) {
        // DEBUG flow traces are for the internal test build only.
        if (!LogBuildConfig.DETAIL_LOGS && level == LogLevel.DEBUG) return

        val time = timeFormat.format(Date())
        val entry = LogEvent(
            timestamp = time,
            level = level,
            tag = tag,
            message = sanitize(message),
            trace = throwable?.let { sanitize(buildTrace(it)) }
        )
        val rendered = entry.render()
        mirrorToLogcat(level, rendered)

        events.addFirst(entry)
        renderedLines.addFirst(rendered)
        while (events.size > maxEvents) {
            events.removeLast()
        }
        while (renderedLines.size > maxEvents) {
            renderedLines.removeLast()
        }
        _systemLogs.value = ArrayList(renderedLines)
    }

    private fun buildTrace(throwable: Throwable): String {
        val lines = throwable.stackTraceToString().lineSequence().take(MAX_TRACE_LINES).toList()
        return lines.joinToString("\n")
    }

    /** Keeps the old adb workflow alive: same tag "MyRide", now with a real level. */
    private fun mirrorToLogcat(level: LogLevel, rendered: String) {
        val text = if (rendered.length > MAX_LOGCAT_CHARS) rendered.take(MAX_LOGCAT_CHARS) + " ..." else rendered
        when (level) {
            LogLevel.DEBUG -> Log.d("MyRide", text)
            LogLevel.INFO -> Log.i("MyRide", text)
            LogLevel.WARN -> Log.w("MyRide", text)
            LogLevel.ERROR -> Log.e("MyRide", text)
        }
    }

    @Synchronized
    fun logFrame(direction: String, frameId: Int, hexString: String) {
        if (!isHexInspectionEnabled) return

        val time = timeFormat.format(Date())
        val frameStr = "%02X".format(frameId)
        Log.d("MyRideFrame", "[$time] $direction 0x$frameStr: $hexString")
        val entry = HexFrameEntry(
            timestamp = time,
            direction = direction,
            frameId = frameStr,
            hex = hexString
        )
        hexQueue.addFirst(entry)
        while (hexQueue.size > MAX_FRAMES) {
            hexQueue.removeLast()
        }
        _hexFrames.value = ArrayList(hexQueue)
    }

    @Synchronized
    fun setDtcCodes(codes: List<String>) {
        _dtcCodes.value = codes
    }

    fun clearHexFrames() {
        synchronized(this) {
            hexQueue.clear()
            _hexFrames.value = emptyList()
        }
    }

    fun clearSystemLogs() {
        synchronized(this) {
            events.clear()
            renderedLines.clear()
            _systemLogs.value = emptyList()
        }
    }

    fun getFormattedExportText(): String {
        val snapshot = synchronized(this) { events.toList() }
        val sb = StringBuilder()
        sb.append("=== MyRide Diagnostic Log Export ===\n")
        sb.append("Generated: ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())}\n")
        sb.append("Buffer: ${snapshot.size} of max $maxEvents events, newest first\n")
        sb.append("Detail logging: ${if (LogBuildConfig.DETAIL_LOGS) "on (internal build)" else "off (release build)"}\n")
        sb.append("Levels: DEBUG (flow trace) < INFO (state change) < WARN (recovered problem) < ERROR (failure)\n\n")

        sb.append("--- Event Summary ---\n")
        for (level in LogLevel.values()) {
            sb.append("${level.name}: ${snapshot.count { it.level == level }}\n")
        }
        sb.append("\n")

        sb.append("--- Fault Codes (DTC) ---\n")
        val codes = _dtcCodes.value
        if (codes.isEmpty()) {
            sb.append("None (ECU healthy)\n\n")
        } else {
            sb.append("DTCs: ${codes.joinToString(", ")}\n\n")
        }

        sb.append("--- Event Log (newest first) ---\n")
        if (snapshot.isEmpty()) {
            sb.append("No events captured\n")
        } else {
            snapshot.forEach { sb.append(it.render()).append("\n") }
        }
        sb.append("\n")

        sb.append("--- Hex Frame Buffer ---\n")
        val frames = _hexFrames.value
        if (frames.isEmpty()) {
            sb.append("Empty (hex capture is off)\n")
        } else {
            frames.forEach { f ->
                sb.append("[${f.timestamp}] ${f.direction} ${f.frameId}: ${f.hex}\n")
            }
        }

        return sb.toString()
    }
}
