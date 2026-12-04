package com.kalaiselvan.ride.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import com.kalaiselvan.ride.logs.LogStore
import java.util.concurrent.Executors
import kotlin.math.PI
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

    /**
     * Dispatches a curve-ahead alert adapted to the rider's setup:
     * - If Bluetooth/wired helmet audio is connected -> directional stereo chime (L/R).
     * - If no headset is connected (phone in pocket / bar-mounted) -> heavy pocket vibration only.
     */
    fun dispatchCurveAheadAlert(context: Context, isLeft: Boolean, isUrgent: Boolean) {
        if (hasExternalAudioOutput(context)) {
            playCurveAlert(isLeft = isLeft, isUrgent = isUrgent)
        } else {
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
