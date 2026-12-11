package com.kalaiselvan.ride.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.kalaiselvan.ride.bluetooth.BikeGattManager
import com.kalaiselvan.ride.logs.LogStore
import com.kalaiselvan.ride.navigation.ActiveCurveAlert
import com.kalaiselvan.ride.navigation.CurveAlertLevel
import com.kalaiselvan.ride.navigation.CurveDirection
import com.kalaiselvan.ride.navigation.CurveSeverity
import com.kalaiselvan.ride.preferences.AppPreferences
import com.kalaiselvan.ride.preferences.SpeedUnit
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Low-latency, zero-asset audio alert synthesizer for motorcycle cockpit & helmet audio.
 * Synthesizes pure PCM sine waves in real-time or from pre-allocated buffers.
 * Zero external audio files required, ensuring zero APK bloat and instantaneous audio delivery.
 */
object AudioAlertManager {

    private const val SAMPLE_RATE = 44100
    private val audioExecutor = Executors.newSingleThreadExecutor()

    // ── Pre-synthesized Mono Buffers (Rev limit & Speed Pulses) ──────

    // Rev Limit: 3 sharp 2200 Hz beeps (60ms on, 35ms off)
    private val revLimitPcm: ShortArray by lazy {
        synthesizeMonoSequence(
            freq = 2200.0,
            pulseCount = 3,
            pulseMs = 60,
            gapMs = 35,
            volume = 0.85
        )
    }

    // 80 km/h: 2 pulse chimes (880 Hz, 100ms on, 80ms off)
    private val speed80Pcm: ShortArray by lazy {
        synthesizeMonoSequence(
            freq = 880.0,
            pulseCount = 2,
            pulseMs = 100,
            gapMs = 80,
            volume = 0.75
        )
    }

    // 150 km/h: 3 pulse alerts (1175 Hz, 90ms on, 70ms off)
    private val speed150Pcm: ShortArray by lazy {
        synthesizeMonoSequence(
            freq = 1175.0,
            pulseCount = 3,
            pulseMs = 90,
            gapMs = 70,
            volume = 0.80
        )
    }

    // 200 km/h: 4 pulse rapid tones (1480 Hz, 80ms on, 60ms off)
    private val speed200Pcm: ShortArray by lazy {
        synthesizeMonoSequence(
            freq = 1480.0,
            pulseCount = 4,
            pulseMs = 80,
            gapMs = 60,
            volume = 0.85
        )
    }

    // Lean Angle: 680 Hz gentle acoustic blip (85ms)
    private val leanBlipPcm: ShortArray by lazy {
        synthesizeMonoTone(freq = 680.0, durationMs = 85, volume = 0.70)
    }

    // Curve Ahead (Standard): 2 crisp 960 Hz chimes (90ms on, 70ms off)
    private val curveStandardPcm: ShortArray by lazy {
        synthesizeMonoSequence(
            freq = 960.0,
            pulseCount = 2,
            pulseMs = 90,
            gapMs = 70,
            volume = 0.80
        )
    }

    // Curve Ahead (Urgent / Hairpin): 3 rapid 1380 Hz tones (80ms on, 55ms off)
    private val curveUrgentPcm: ShortArray by lazy {
        synthesizeMonoSequence(
            freq = 1380.0,
            pulseCount = 3,
            pulseMs = 80,
            gapMs = 55,
            volume = 0.88
        )
    }

    // ── Audio Generation Helpers ─────────────────────────────────────

    private fun synthesizeMonoTone(freq: Double, durationMs: Int, volume: Double): ShortArray {
        val totalSamples = (SAMPLE_RATE * durationMs) / 1000
        val buffer = ShortArray(totalSamples)
        val envLen = (SAMPLE_RATE * 0.006).toInt() // 6ms fade in/out to eliminate speaker clicks
        for (i in 0 until totalSamples) {
            val t = i.toDouble() / SAMPLE_RATE
            var amp = sin(2.0 * PI * freq * t)
            if (i < envLen) {
                amp *= (i.toDouble() / envLen)
            } else if (i > totalSamples - envLen) {
                amp *= ((totalSamples - i).toDouble() / envLen)
            }
            buffer[i] = (amp * 32767.0 * volume).toInt().coerceIn(-32768, 32767).toShort()
        }
        return buffer
    }

    private fun synthesizeMonoSequence(
        freq: Double,
        pulseCount: Int,
        pulseMs: Int,
        gapMs: Int,
        volume: Double
    ): ShortArray {
        val pulse = synthesizeMonoTone(freq, pulseMs, volume)
        val gap = ShortArray((SAMPLE_RATE * gapMs) / 1000)
        val totalLen = (pulse.size * pulseCount) + (gap.size * (pulseCount - 1))
        val result = ShortArray(totalLen)
        var offset = 0
        for (p in 0 until pulseCount) {
            System.arraycopy(pulse, 0, result, offset, pulse.size)
            offset += pulse.size
            if (p < pulseCount - 1) {
                System.arraycopy(gap, 0, result, offset, gap.size)
                offset += gap.size
            }
        }
        return result
    }

    // ── Audio Track Playback ─────────────────────────────────────────

    @Volatile
    private var lastAudioActiveMs: Long = 0L

    @Volatile
    private var isWarmingUp: Boolean = false

    // Short 60ms silent lead-in only when cold; 0ms when already warm so redline/shift alerts are instant
    private val COLD_LEAD_IN_SAMPLES = (SAMPLE_RATE * 0.060).toInt()
    private val WARMUP_SILENCE_SAMPLES = (SAMPLE_RATE * 0.140).toInt()
    private val TAIL_SAMPLES = (SAMPLE_RATE * 0.030).toInt()

    /**
     * Silently wakes a cold Audio HAL / Bluetooth sink before an imminent alert (e.g. at 85% shift RPM)
     * so the actual alert plays with zero clipping and zero delay.
     */
    fun warmUpIfIdle() {
        val now = System.currentTimeMillis()
        if (isWarmingUp || (now - lastAudioActiveMs) < 2500L) return
        isWarmingUp = true
        audioExecutor.execute {
            try {
                if (System.currentTimeMillis() - lastAudioActiveMs < 2500L) return@execute
                val silence = ShortArray(WARMUP_SILENCE_SAMPLES)
                val audioTrack = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(silence.size * 2)
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build()
                audioTrack.write(silence, 0, silence.size)
                audioTrack.play()
                Thread.sleep(150L)
                audioTrack.stop()
                audioTrack.release()
                lastAudioActiveMs = System.currentTimeMillis()
            } catch (_: Exception) {
            } finally {
                isWarmingUp = false
            }
        }
    }

    private fun playMono(pcmData: ShortArray) {
        audioExecutor.execute {
            try {
                val isCold = (System.currentTimeMillis() - lastAudioActiveMs) > 2500L
                val leadIn = if (isCold) COLD_LEAD_IN_SAMPLES else 0
                val padded = ShortArray(leadIn + pcmData.size + TAIL_SAMPLES)
                System.arraycopy(pcmData, 0, padded, leadIn, pcmData.size)

                val audioTrack = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(padded.size * 2)
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build()

                audioTrack.write(padded, 0, padded.size)
                audioTrack.play()

                val durationMs = (padded.size.toDouble() / SAMPLE_RATE * 1000.0).toLong() + 30L
                Thread.sleep(durationMs)
                audioTrack.stop()
                audioTrack.release()
                lastAudioActiveMs = System.currentTimeMillis()
            } catch (e: Exception) {
                LogStore.logEvent("AudioAlertManager: Mono playback error: ${e.message}")
            }
        }
    }

    private fun playStereo(monoPcm: ShortArray, isLeftChannel: Boolean, isRightChannel: Boolean) {
        audioExecutor.execute {
            try {
                val isCold = (System.currentTimeMillis() - lastAudioActiveMs) > 2500L
                val leadIn = if (isCold) COLD_LEAD_IN_SAMPLES else 0
                val totalMonoFrames = leadIn + monoPcm.size + TAIL_SAMPLES
                val stereoPcm = ShortArray(totalMonoFrames * 2)
                for (i in monoPcm.indices) {
                    val sample = monoPcm[i]
                    val outIdx = (leadIn + i) * 2
                    stereoPcm[outIdx] = if (isLeftChannel) sample else 0
                    stereoPcm[outIdx + 1] = if (isRightChannel) sample else 0
                }

                val audioTrack = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                            .build()
                    )
                    .setBufferSizeInBytes(stereoPcm.size * 2)
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build()

                audioTrack.write(stereoPcm, 0, stereoPcm.size)
                audioTrack.play()

                val durationMs = (totalMonoFrames.toDouble() / SAMPLE_RATE * 1000.0).toLong() + 30L
                Thread.sleep(durationMs)
                audioTrack.stop()
                audioTrack.release()
                lastAudioActiveMs = System.currentTimeMillis()
            } catch (e: Exception) {
                LogStore.logEvent("AudioAlertManager: Stereo playback error: ${e.message}")
            }
        }
    }

    // ── Public Trigger APIs ──────────────────────────────────────────

    fun playRevLimitAlert() {
        playMono(revLimitPcm)
    }

    fun playSpeed80Alert() {
        playMono(speed80Pcm)
    }

    fun playSpeed150Alert() {
        playMono(speed150Pcm)
    }

    fun playSpeed200Alert() {
        playMono(speed200Pcm)
    }

    fun playLeanAlert(isLeft: Boolean) {
        // Plays directional chime: left ear on left lean, right ear on right lean
        playStereo(leanBlipPcm, isLeftChannel = isLeft, isRightChannel = !isLeft)
    }

    fun playCurveAlert(isLeft: Boolean, isUrgent: Boolean) {
        val pcm = if (isUrgent) curveUrgentPcm else curveStandardPcm
        playStereo(pcm, isLeftChannel = isLeft, isRightChannel = !isLeft)
    }

    fun playNavChime(isArrival: Boolean = false) {
        val pcm = if (isArrival) curveUrgentPcm else curveStandardPcm
        playStereo(pcm, isLeftChannel = true, isRightChannel = true)
    }

    enum class SpeechPriority {
        CURVE,
        NAVIGATION
    }

    internal enum class TtsState {
        Idle,
        Initializing,
        Ready,
        Unavailable
    }

    private const val MAX_QUEUED_CURVES = 2
    private const val SPEECH_WATCHDOG_MS = 12_000L

    private val ttsLock = Any()
    private val utteranceSeq = AtomicLong(0L)
    private val utterancePriorities = ConcurrentHashMap<String, SpeechPriority>()
    private val queuedNavCount = AtomicInteger(0)
    private val queuedCurveCount = AtomicInteger(0)
    private val pendingSpeak = ArrayDeque<Pair<(TextToSpeech) -> Unit, () -> Unit>>()

    @Volatile
    private var tts: TextToSpeech? = null

    @Volatile
    private var ttsState: TtsState = TtsState.Idle

    @Volatile
    private var isSpeaking: Boolean = false

    @Volatile
    private var lastUtteranceStartMs: Long = 0L

    @Volatile
    private var focusStarved: Boolean = false

    private var audioFocusRequest: AudioFocusRequest? = null
    private var appContextRef: Context? = null

    internal fun shouldSpeakCurve(queuedCurves: Int): Boolean {
        return queuedCurves < MAX_QUEUED_CURVES
    }

    internal fun isAudioSafeToSpeak(): Boolean {
        if (focusStarved) return false
        return BikeGattManager.instance?.isSystemCallOngoing() != true
    }

    private fun requestTransientDuckFocus(context: Context) {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val req = audioFocusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setOnAudioFocusChangeListener { change ->
                    if (change == AudioManager.AUDIOFOCUS_LOSS) {
                        focusStarved = true
                        clearSpeechQueue()
                    } else if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
                        clearSpeechQueue()
                    }
                }
                .build()
                .also { audioFocusRequest = it }
            am.requestAudioFocus(req)
        }
    }

    private fun abandonAudioFocusIfIdle() {
        if (queuedNavCount.get() <= 0 && queuedCurveCount.get() <= 0 && !isSpeaking) {
            val ctx = appContextRef ?: return
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                audioFocusRequest?.let { am.abandonAudioFocusRequest(it) }
            }
        }
    }

    private fun clearSpeechQueue() {
        try {
            tts?.stop()
        } catch (_: Exception) {
        }
        utterancePriorities.clear()
        queuedNavCount.set(0)
        queuedCurveCount.set(0)
        isSpeaking = false
        abandonAudioFocusIfIdle()
    }

    private fun resetWatchdogIfStale() {
        if (isSpeaking && lastUtteranceStartMs > 0L && (System.currentTimeMillis() - lastUtteranceStartMs) > SPEECH_WATCHDOG_MS) {
            LogStore.logEvent("AudioAlertManager: Speech watchdog reset")
            isSpeaking = false
            queuedNavCount.set(0)
            queuedCurveCount.set(0)
            utterancePriorities.clear()
            abandonAudioFocusIfIdle()
        }
    }

    private fun onUtteranceTerminal(utteranceId: String?) {
        isSpeaking = false
        if (utteranceId != null) {
            when (utterancePriorities.remove(utteranceId)) {
                SpeechPriority.NAVIGATION -> queuedNavCount.updateAndGet { (it - 1).coerceAtLeast(0) }
                SpeechPriority.CURVE -> queuedCurveCount.updateAndGet { (it - 1).coerceAtLeast(0) }
                null -> Unit
            }
        }
        abandonAudioFocusIfIdle()
    }

    fun formatCurveTtsPhrase(alert: ActiveCurveAlert, speedUnit: SpeedUnit = SpeedUnit.KMH): String {
        val dir = if (alert.direction == CurveDirection.LEFT) "left" else "right"
        val roundedDist = ((alert.distanceMeters + 5) / 10) * 10
        val distPart = if (roundedDist <= 15) {
            "ahead"
        } else if (speedUnit == SpeedUnit.MPH) {
            val roundedFeet = (((alert.distanceMeters / 0.3048).roundToInt() + 25) / 50) * 50
            if (roundedFeet >= 1320) {
                val miles = (alert.distanceMeters / 1609.344).coerceAtLeast(0.25)
                val roundedMiles = (miles * 10.0).roundToInt() / 10.0
                if (roundedMiles == 1.0) "in 1 mile" else "in $roundedMiles miles"
            } else {
                "in ${roundedFeet.coerceAtLeast(50)} feet"
            }
        } else {
            "in $roundedDist meters"
        }
        val base = when (alert.severity) {
            CurveSeverity.HAIRPIN -> "Hairpin $dir $distPart"
            CurveSeverity.SHARP -> "Sharp $dir curve $distPart"
            CurveSeverity.MODERATE -> "Curve $dir $distPart"
        }
        return if (alert.alertLevel == CurveAlertLevel.URGENT) "$base, slow down" else base
    }

    /**
     * Pre-warms the Android TTS engine when navigation starts so the first spoken cue has no cold-start delay.
     * No-op if audio alerts are disabled, Chimes mode is selected, or no external audio output is connected.
     */
    fun warmUpTts(context: Context) {
        val prefs = com.kalaiselvan.ride.preferences.AppPreferences.getInstance(context).userPreferences.value
        if (!prefs.audioAlertsEnabled || !prefs.curveAlertUseTts) return
        if (!hasExternalAudioOutput(context)) return
        ensureTts(context, onReady = {})
    }

    private fun ensureTts(
        context: Context,
        onReady: (TextToSpeech) -> Unit,
        onFailure: () -> Unit = {}
    ) {
        val appCtx = context.applicationContext
        appContextRef = appCtx
        val immediateEngine: TextToSpeech?
        val shouldFailImmediately: Boolean
        val shouldConstruct: Boolean

        synchronized(ttsLock) {
            when (ttsState) {
                TtsState.Ready -> {
                    immediateEngine = tts
                    shouldFailImmediately = immediateEngine == null
                    shouldConstruct = false
                }
                TtsState.Initializing -> {
                    pendingSpeak.addLast(onReady to onFailure)
                    immediateEngine = null
                    shouldFailImmediately = false
                    shouldConstruct = false
                }
                TtsState.Unavailable -> {
                    immediateEngine = null
                    shouldFailImmediately = true
                    shouldConstruct = false
                }
                TtsState.Idle -> {
                    ttsState = TtsState.Initializing
                    pendingSpeak.addLast(onReady to onFailure)
                    immediateEngine = null
                    shouldFailImmediately = false
                    shouldConstruct = true
                }
            }
        }

        if (immediateEngine != null) {
            onReady(immediateEngine)
            return
        }
        if (shouldFailImmediately) {
            LogStore.logEvent("AudioAlertManager: unavailable=no-engine")
            onFailure()
            return
        }
        if (!shouldConstruct) return

        tts = TextToSpeech(appCtx) { status ->
            val drained: List<Pair<(TextToSpeech) -> Unit, () -> Unit>>
            var readyEngine: TextToSpeech? = null
            synchronized(ttsLock) {
                if (status == TextToSpeech.SUCCESS) {
                    val engine = tts
                    val langResult = engine?.setLanguage(Locale.US) ?: TextToSpeech.LANG_NOT_SUPPORTED
                    if (engine == null || langResult == TextToSpeech.LANG_MISSING_DATA || langResult == TextToSpeech.LANG_NOT_SUPPORTED) {
                        LogStore.logEvent("AudioAlertManager: unavailable=locale-unsupported ($langResult)")
                        ttsState = TtsState.Unavailable
                    } else {
                        engine.setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build()
                        )
                        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                            override fun onStart(utteranceId: String?) {
                                isSpeaking = true
                                lastUtteranceStartMs = System.currentTimeMillis()
                            }

                            override fun onDone(utteranceId: String?) {
                                onUtteranceTerminal(utteranceId)
                            }

                            @Deprecated("Deprecated in Java")
                            override fun onError(utteranceId: String?) {
                                onUtteranceTerminal(utteranceId)
                            }

                            override fun onStop(utteranceId: String?, interrupted: Boolean) {
                                onUtteranceTerminal(utteranceId)
                            }
                        })
                        ttsState = TtsState.Ready
                        readyEngine = engine
                    }
                } else {
                    LogStore.logEvent("AudioAlertManager: unavailable=init-failed ($status)")
                    ttsState = TtsState.Unavailable
                }
                drained = pendingSpeak.toList()
                pendingSpeak.clear()
            }

            val engine = readyEngine
            if (engine != null) {
                drained.forEach { (readyCb, _) -> readyCb(engine) }
            } else {
                drained.forEach { (_, failCb) -> failCb() }
            }
        }
    }

    fun shutdownTts() {
        synchronized(ttsLock) {
            try {
                tts?.stop()
                tts?.shutdown()
            } catch (_: Exception) {
            } finally {
                tts = null
                ttsState = TtsState.Idle
                pendingSpeak.clear()
                utterancePriorities.clear()
                queuedNavCount.set(0)
                queuedCurveCount.set(0)
                isSpeaking = false
                lastUtteranceStartMs = 0L
                focusStarved = false
                abandonAudioFocusIfIdle()
            }
        }
    }

    private fun enqueueSpeech(
        context: Context,
        engine: TextToSpeech,
        phrase: String,
        priority: SpeechPriority,
        flush: Boolean = false
    ) {
        val prefix = if (priority == SpeechPriority.NAVIGATION) "nav" else "curve"
        val id = "${prefix}_${utteranceSeq.incrementAndGet()}"
        if (flush) {
            utterancePriorities.clear()
            queuedNavCount.set(0)
            queuedCurveCount.set(0)
        }
        utterancePriorities[id] = priority
        if (priority == SpeechPriority.NAVIGATION) {
            queuedNavCount.incrementAndGet()
        } else {
            queuedCurveCount.incrementAndGet()
        }
        requestTransientDuckFocus(context)
        val mode = if (flush) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
        engine.speak(phrase, mode, null, id)
    }

    private fun speakCurveAlert(context: Context, alert: ActiveCurveAlert) {
        resetWatchdogIfStale()
        if (!shouldSpeakCurve(queuedCurveCount.get())) {
            LogStore.logEvent("AudioAlertManager: dropped=queue-full curveId=${alert.curveId}")
            return
        }
        val speedUnit = AppPreferences.getInstance(context).userPreferences.value.speedUnit
        val phrase = formatCurveTtsPhrase(alert, speedUnit)
        ensureTts(
            context = context,
            onReady = { engine ->
                if (shouldSpeakCurve(queuedCurveCount.get())) {
                    LogStore.logEvent("AudioAlertManager: spoken=curve curveId=${alert.curveId}")
                    enqueueSpeech(context, engine, phrase, SpeechPriority.CURVE, flush = false)
                } else {
                    LogStore.logEvent("AudioAlertManager: dropped=queue-full curveId=${alert.curveId}")
                }
            },
            onFailure = {
                LogStore.logEvent("AudioAlertManager: fallback=chime curveId=${alert.curveId}")
                playCurveAlert(
                    isLeft = alert.direction == CurveDirection.LEFT,
                    isUrgent = alert.alertLevel == CurveAlertLevel.URGENT
                )
            }
        )
    }

    fun speakNavigationInstruction(context: Context, phrase: String, useTts: Boolean = true) {
        if (!com.kalaiselvan.ride.preferences.AppPreferences.getInstance(context).userPreferences.value.audioAlertsEnabled) return
        if (phrase.isBlank() || !hasExternalAudioOutput(context)) return
        if (!isAudioSafeToSpeak()) {
            LogStore.logEvent("AudioAlertManager: suppressed=call-or-focus nav")
            return
        }
        if (!useTts) {
            LogStore.logEvent("AudioAlertManager: chime=nav")
            playNavChime(isArrival = phrase.contains("arrived", ignoreCase = true))
            return
        }
        resetWatchdogIfStale()
        ensureTts(
            context = context,
            onReady = { engine ->
                LogStore.logEvent("AudioAlertManager: spoken=nav")
                enqueueSpeech(context, engine, phrase, SpeechPriority.NAVIGATION, flush = false)
            }
        )
    }

    /**
     * Dispatches a curve-ahead alert adapted to the rider's setup:
     * - If Bluetooth/wired helmet audio is connected and safe to speak -> spoken TTS (if [useTts]) or directional stereo chime.
     * - If in a call or no headset is connected -> heavy pocket vibration only.
     */
    fun dispatchCurveAheadAlert(context: Context, alert: ActiveCurveAlert, useTts: Boolean) {
        val isLeft = alert.direction == CurveDirection.LEFT
        val isUrgent = alert.alertLevel == CurveAlertLevel.URGENT
        val audioEnabled = com.kalaiselvan.ride.preferences.AppPreferences.getInstance(context).userPreferences.value.audioAlertsEnabled
        if (audioEnabled && hasExternalAudioOutput(context) && isAudioSafeToSpeak()) {
            if (useTts) {
                speakCurveAlert(context, alert)
            } else {
                LogStore.logEvent("AudioAlertManager: spoken=chime curveId=${alert.curveId}")
                playCurveAlert(isLeft = isLeft, isUrgent = isUrgent)
            }
        } else {
            if (hasExternalAudioOutput(context) && !isAudioSafeToSpeak()) {
                LogStore.logEvent("AudioAlertManager: suppressed=call-or-focus curveId=${alert.curveId}")
            }
            triggerPocketCurveVibration(context, isUrgent = isUrgent)
        }
    }

    fun hasExternalAudioOutput(context: Context): Boolean {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        val outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        return outputs.any { dev ->
            when (dev.type) {
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                AudioDeviceInfo.TYPE_USB_HEADSET -> true
                else -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    dev.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                        dev.type == AudioDeviceInfo.TYPE_BLE_SPEAKER
                } else {
                    false
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun triggerPocketCurveVibration(context: Context, isUrgent: Boolean) {
        val pattern = if (isUrgent) {
            longArrayOf(0, 220, 80, 220, 80, 220)
        } else {
            longArrayOf(0, 250, 100, 250)
        }
        try {
            val effect = VibrationEffect.createWaveform(pattern, -1)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator?.vibrate(effect)
            } else {
                val v = context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                v?.vibrate(effect)
            }
        } catch (e: Exception) {
            LogStore.logEvent("AudioAlertManager: Curve vibration error: ${e.message}")
        }
    }
}
