package com.ets2controller.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import java.util.Random
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin

class CockpitAudioSynthesizer {
    var isEnabled: Boolean = true

    private val sampleRate = 44100
    private val executor = Executors.newSingleThreadExecutor()
    private val random = Random()
    @Volatile private var released = false

    // Pre-synthesized PCM 16-bit sound buffers
    private val relayTickBuffer: ShortArray by lazy { synthesizeRelayTick(isAlt = false) }
    private val relayTockBuffer: ShortArray by lazy { synthesizeRelayTick(isAlt = true) }
    private val airBrakeHissBuffer: ShortArray by lazy { synthesizeAirBrakeHiss() }
    private val shifterThunkBuffer: ShortArray by lazy { synthesizeShifterThunk() }
    private val airHornBuffer: ShortArray by lazy { synthesizeAirHornBlast() }
    private val evReadyChimeBuffer: ShortArray by lazy { synthesizeTwoTone(0.26, 659.25, 880.0, 15000.0, 14.0) }
    private val cruiseOnBuffer: ShortArray by lazy { synthesizeTwoTone(0.18, 660.0, 880.0, 13000.0, 20.0) }
    private val cruiseOffBuffer: ShortArray by lazy { synthesizeTwoTone(0.18, 660.0, 495.0, 12000.0, 20.0) }
    private val overspeedPingBuffer: ShortArray by lazy { synthesizeTwoTone(0.14, 1175.0, 1175.0, 12500.0, 26.0) }
    private val warningChirpBuffer: ShortArray by lazy { synthesizeTwoTone(0.24, 520.0, 780.0, 15500.0, 14.0) }
    private val shiftPipBuffer: ShortArray by lazy { synthesizeSingleTone(0.032, 988.0, 11000.0, 120.0) }

    private var relayTickTrack: AudioTrack? = null
    private var relayTockTrack: AudioTrack? = null
    private var airBrakeHissTrack: AudioTrack? = null
    private var shifterThunkTrack: AudioTrack? = null
    private var airHornTrack: AudioTrack? = null
    private var evReadyChimeTrack: AudioTrack? = null
    private var cruiseOnTrack: AudioTrack? = null
    private var cruiseOffTrack: AudioTrack? = null
    private var overspeedPingTrack: AudioTrack? = null
    private var warningChirpTrack: AudioTrack? = null
    private var shiftPipTrack: AudioTrack? = null

    private var tickToggle = false

    fun playIndicatorTick() {
        if (!isEnabled || released) return
        executor.execute {
            tickToggle = !tickToggle
            if (tickToggle) {
                relayTickTrack = replayStaticTrack(relayTickTrack, relayTickBuffer)
            } else {
                relayTockTrack = replayStaticTrack(relayTockTrack, relayTockBuffer)
            }
        }
    }

    fun playAirBrakeHiss() {
        if (!isEnabled || released) return
        executor.execute {
            airBrakeHissTrack = replayStaticTrack(airBrakeHissTrack, airBrakeHissBuffer)
        }
    }

    fun playShifterThunk() {
        if (!isEnabled || released) return
        executor.execute {
            shifterThunkTrack = replayStaticTrack(shifterThunkTrack, shifterThunkBuffer)
        }
    }

    fun playAirHornBlast() {
        if (!isEnabled || released) return
        executor.execute {
            airHornTrack = replayStaticTrack(airHornTrack, airHornBuffer)
        }
    }

    fun playEvReadyChime() {
        if (!isEnabled || released) return
        executor.execute {
            evReadyChimeTrack = replayStaticTrack(evReadyChimeTrack, evReadyChimeBuffer)
        }
    }

    fun playCruiseTone(engaged: Boolean) {
        if (!isEnabled || released) return
        executor.execute {
            if (engaged) {
                cruiseOnTrack = replayStaticTrack(cruiseOnTrack, cruiseOnBuffer)
            } else {
                cruiseOffTrack = replayStaticTrack(cruiseOffTrack, cruiseOffBuffer)
            }
        }
    }

    fun playOverspeedPing() {
        if (!isEnabled || released) return
        executor.execute {
            overspeedPingTrack = replayStaticTrack(overspeedPingTrack, overspeedPingBuffer)
        }
    }

    fun playWarningChirp() {
        if (!isEnabled || released) return
        executor.execute {
            warningChirpTrack = replayStaticTrack(warningChirpTrack, warningChirpBuffer)
        }
    }

    fun playShiftPip() {
        if (!isEnabled || released) return
        executor.execute {
            shiftPipTrack = replayStaticTrack(shiftPipTrack, shiftPipBuffer)
        }
    }

    private fun replayStaticTrack(existing: AudioTrack?, buffer: ShortArray): AudioTrack? {
        if (released) return existing
        return try {
            val track = existing ?: AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_GAME)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(buffer.size * 2)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build().also {
                    it.write(buffer, 0, buffer.size)
                }

            if (existing != null) {
                if (track.playState != AudioTrack.PLAYSTATE_STOPPED) {
                    track.stop()
                }
                track.reloadStaticData()
            }
            track.play()
            track
        } catch (_: Exception) {
            existing?.let { try { it.release() } catch (_: Exception) {} }
            null
        }
    }

    fun release() {
        released = true
        executor.execute {
            listOf(
                relayTickTrack, relayTockTrack, airBrakeHissTrack, shifterThunkTrack,
                airHornTrack, evReadyChimeTrack, cruiseOnTrack, cruiseOffTrack,
                overspeedPingTrack, warningChirpTrack, shiftPipTrack
            ).forEach {
                try { it?.release() } catch (_: Exception) {}
            }
            relayTickTrack = null
            relayTockTrack = null
            airBrakeHissTrack = null
            shifterThunkTrack = null
            airHornTrack = null
            evReadyChimeTrack = null
            cruiseOnTrack = null
            cruiseOffTrack = null
            overspeedPingTrack = null
            warningChirpTrack = null
            shiftPipTrack = null
        }
        executor.shutdown()
    }

    // 1. Synthesize Relay Mechanical Tick / Tock (12ms resonant pulse)
    private fun synthesizeRelayTick(isAlt: Boolean): ShortArray {
        val numSamples = (sampleRate * 0.012).toInt() // 12ms
        val buffer = ShortArray(numSamples)
        val f1 = if (isAlt) 1100.0 else 1350.0
        val f2 = if (isAlt) 680.0 else 820.0

        for (i in 0 until numSamples) {
            val t = i.toDouble() / sampleRate
            val envelope = exp(-t * 400.0) // Fast exponential decay
            val wave = (sin(2.0 * PI * f1 * t) * 0.7 + sin(2.0 * PI * f2 * t) * 0.3) * envelope
            buffer[i] = (wave * 26000.0).toInt().coerceIn(-32768, 32767).toShort()
        }
        return buffer
    }

    // 2. Synthesize Pneumatic Air Brake Release Hiss (400ms shaped noise)
    private fun synthesizeAirBrakeHiss(): ShortArray {
        val numSamples = (sampleRate * 0.40).toInt() // 400ms
        val buffer = ShortArray(numSamples)

        var filterState = 0.0
        for (i in 0 until numSamples) {
            val t = i.toDouble() / sampleRate
            val whiteNoise = (random.nextDouble() * 2.0 - 1.0)

            // Resonant low-pass filter
            filterState = filterState * 0.85 + whiteNoise * 0.15

            // Initial puff punch + smooth exponential tail release
            val attack = (t / 0.015).coerceAtMost(1.0)
            val decay = exp(-t * 9.0)
            val envelope = attack * decay

            val sample = filterState * envelope * 28000.0
            buffer[i] = sample.toInt().coerceIn(-32768, 32767).toShort()
        }
        return buffer
    }

    // 3. Synthesize Transmission Shifter Knock / Gate Thunk (28ms low transient)
    private fun synthesizeShifterThunk(): ShortArray {
        val numSamples = (sampleRate * 0.028).toInt() // 28ms
        val buffer = ShortArray(numSamples)

        for (i in 0 until numSamples) {
            val t = i.toDouble() / sampleRate
            val envelope = exp(-t * 180.0)
            val wave = sin(2.0 * PI * 85.0 * t) * envelope
            buffer[i] = (wave * 30000.0).toInt().coerceIn(-32768, 32767).toShort()
        }
        return buffer
    }

    // 4. Synthesize Dual Roof Heavy Air Horn Blast (320ms twin-trumpet harmonic chord)
    private fun synthesizeAirHornBlast(): ShortArray {
        val numSamples = (sampleRate * 0.32).toInt() // 320ms
        val buffer = ShortArray(numSamples)
        val f1 = 310.0 // Low trumpet
        val f2 = 370.0 // High trumpet

        var airHissState = 0.0
        for (i in 0 until numSamples) {
            val t = i.toDouble() / sampleRate
            val attack = (t / 0.02).coerceAtMost(1.0)
            val release = ((0.32 - t) / 0.05).coerceIn(0.0, 1.0)
            val envelope = attack * release

            // Primary twin trumpet fundamentals + overtones
            val hornTone = 0.45 * sin(2.0 * PI * f1 * t) +
                           0.40 * sin(2.0 * PI * f2 * t) +
                           0.20 * sin(2.0 * PI * (f1 * 2) * t) +
                           0.15 * sin(2.0 * PI * (f2 * 2) * t)

            // Pneumatic air rush turbulence
            val noise = (random.nextDouble() * 2.0 - 1.0)
            airHissState = airHissState * 0.8 + noise * 0.2

            val combined = (hornTone * 0.9 + airHissState * 0.1) * envelope
            buffer[i] = (combined * 29000.0).toInt().coerceIn(-32768, 32767).toShort()
        }
        return buffer
    }

    // 5. Shared two-tone harmonic chime / alert synthesis helper
    private fun synthesizeTwoTone(durSec: Double, f1: Double, f2: Double, gain: Double, decayRate: Double): ShortArray {
        val numSamples = (sampleRate * durSec).toInt()
        val buffer = ShortArray(numSamples)
        val split = (numSamples * 0.45).toInt()
        for (i in 0 until numSamples) {
            val isSecond = i >= split
            val localT = (if (isSecond) i - split else i).toDouble() / sampleRate
            val freq = if (isSecond) f2 else f1
            val env = (localT / 0.010).coerceAtMost(1.0) * exp(-localT * decayRate)
            val wave = (sin(2.0 * PI * freq * localT) * 0.78 + sin(2.0 * PI * freq * 2.0 * localT) * 0.22) * env
            buffer[i] = (wave * gain).toInt().coerceIn(-32768, 32767).toShort()
        }
        return buffer
    }

    // 6. Crisp short notification pip
    private fun synthesizeSingleTone(durSec: Double, freq: Double, gain: Double, decayRate: Double): ShortArray {
        val numSamples = (sampleRate * durSec).toInt()
        val buffer = ShortArray(numSamples)
        for (i in 0 until numSamples) {
            val t = i.toDouble() / sampleRate
            val env = (t / 0.004).coerceAtMost(1.0) * exp(-t * decayRate)
            val wave = sin(2.0 * PI * freq * t) * env
            buffer[i] = (wave * gain).toInt().coerceIn(-32768, 32767).toShort()
        }
        return buffer
    }
}

