package com.ets2controller.haptics

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import com.ets2controller.config.ControllerSettings
import com.ets2controller.network.TruckTelemetryV2
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.roundToLong

enum class HapticCue(
    val priority: Int,
    val defaultCooldownMs: Long,
    val isDrivingFfb: Boolean,
    val isWarning: Boolean
) {
    UI_TICK(0, 20L, false, false),
    SWITCH_CLICK(1, 30L, false, false),
    HOLD_PROGRESS(0, 95L, false, false),
    HOLD_CONFIRM(2, 80L, false, false),
    ACTION_CANCEL(1, 60L, false, false),
    STEP_NOTCH(1, 35L, false, false),

    PEDAL_ENGAGE(0, 40L, false, false),
    PEDAL_NOTCH(0, 25L, false, false),
    PEDAL_MAX(1, 80L, false, false),
    PEDAL_ABS_HOT(1, 240L, false, false),

    STEER_NOTCH(0, 35L, false, false),
    STEER_CENTER(1, 180L, false, false),

    TRACKPAD_MOVE(0, 35L, false, false),
    TRACKPAD_LCLICK(1, 30L, false, false),
    TRACKPAD_RCLICK(1, 40L, false, false),
    TRACKPAD_SCROLL(0, 35L, false, false),

    BLINKER_RELAY(0, 320L, false, false),

    ROAD_SURFACE(0, 65L, true, false),
    SUSPENSION_THUD(1, 75L, true, false),
    COACH_JERK(1, 420L, true, false),
    GEAR_SHIFT(1, 120L, true, false),
    EV_MOTOR_READY(2, 400L, true, false),
    EV_REGEN_ENGAGE(1, 360L, true, false),
    EV_TORQUE_SURGE(0, 150L, true, false),
    EV_SMOOTH_STOP(1, 900L, true, false),
    PARK_BRAKE_SNAP(2, 180L, true, false),
    TRAILER_LATCH(2, 300L, true, false),
    BUS_STOP_ARRIVAL(2, 1500L, true, false),

    OVERSPEED_WARN(2, 3000L, true, true),
    LOW_AIR_WARN(2, 3000L, true, true),
    LOW_BATTERY_WARN(2, 3200L, true, true),
    REDLINE_PULSE(2, 2200L, true, true),

    COLLISION_IMPACT(3, 320L, true, false)
}

object HapticMath {
    fun scaleFraction(baseFraction: Float, hapticStrength: Float): Float {
        val factor = (hapticStrength.coerceIn(0.1f, 1.0f) / 0.8f).coerceIn(0.15f, 1.25f)
        return (baseFraction.coerceIn(0.05f, 1.0f) * factor).coerceIn(0.05f, 1.0f)
    }

    fun scaleAmplitude(baseAmp: Int, hapticStrength: Float): Int {
        val factor = (hapticStrength.coerceIn(0.1f, 1.0f) / 0.8f).coerceIn(0.15f, 1.25f)
        return (baseAmp.coerceIn(1, 255) * factor).roundToInt().coerceIn(1, 255)
    }

    /** Maps hapticStrength-scaled intensity continuously into crisp pulse durations for fixed-amplitude (!hasAmp) motors. */
    fun scalePulseMs(baseMs: Long, scale: Float, minMs: Long = 10L, maxMs: Long = 80L): Long {
        val factor = (0.55f + 0.65f * scale.coerceIn(0.05f, 1.0f)).coerceIn(0.55f, 1.25f)
        return (baseMs * factor).roundToLong().coerceIn(minMs, maxMs)
    }

    fun isCueAllowed(cue: HapticCue, settings: ControllerSettings): Boolean {
        if (cue == HapticCue.BLINKER_RELAY) {
            return settings.hapticFeedbackEnabled && settings.blinkerHapticEnabled
        }
        if (cue == HapticCue.STEER_NOTCH || cue == HapticCue.STEER_CENTER) {
            return settings.hapticFeedbackEnabled && settings.steeringHapticTension
        }
        if (cue.isWarning) {
            return settings.forceFeedbackEnabled && settings.warningHapticsEnabled
        }
        return if (cue.isDrivingFfb) settings.forceFeedbackEnabled else settings.hapticFeedbackEnabled
    }

    fun shouldAcceptTrigger(
        cue: HapticCue,
        nowMs: Long,
        lastCueTimeMs: Long,
        lastGlobalTimeMs: Long,
        lastGlobalPriority: Int
    ): Boolean {
        if (lastCueTimeMs > 0L && (nowMs - lastCueTimeMs) < cue.defaultCooldownMs) {
            return false
        }
        // Protect higher-priority confirmation/warning/crash waveforms from being truncated immediately by low-priority ticks.
        if (cue.priority < lastGlobalPriority && (nowMs - lastGlobalTimeMs) < 95L) {
            return false
        }
        return true
    }
}

class CockpitHapticEngine(context: Context) {
    private val vibrator: Vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
    } else {
        @Suppress("DEPRECATION")
        context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
    }

    private val hasVib: Boolean = vibrator.hasVibrator()
    private val hasAmp: Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && vibrator.hasAmplitudeControl()

    private val hasTick: Boolean
    private val hasLowTick: Boolean
    private val hasClick: Boolean
    private val hasThud: Boolean
    private val hasSpin: Boolean

    private val lock = Any()
    private val hapticExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "CockpitHapticThread").apply { priority = Thread.NORM_PRIORITY + 1 }
    }
    @Volatile private var released = false
    private val lastPerCueMs = LongArray(HapticCue.entries.size)
    private var lastGlobalMs = 0L
    private var lastGlobalPriority = 0

    // Telemetry state edge trackers
    private var hasFirstTelem = false
    private var prevGear = 0
    private var prevParkBrake = false
    private var prevTrailerConn = false
    private var prevBusStage = 0
    private var prevDamagePct = 0
    private var prevOverspeed = false
    private var prevBlinkActive = false
    private var prevMotorActive = false
    private var prevRegenActive = false
    private var prevSpeedKmh = 0f

    @Volatile
    var settings: ControllerSettings = ControllerSettings()

    private val hasAnyPrimitive: Boolean
        get() = hasTick || hasLowTick || hasClick || hasThud || hasSpin

    init {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && hasVib) {
            val s = vibrator.arePrimitivesSupported(
                VibrationEffect.Composition.PRIMITIVE_TICK,
                VibrationEffect.Composition.PRIMITIVE_LOW_TICK,
                VibrationEffect.Composition.PRIMITIVE_CLICK,
                VibrationEffect.Composition.PRIMITIVE_THUD,
                VibrationEffect.Composition.PRIMITIVE_SPIN
            )
            hasTick = s[0]
            hasLowTick = s[1]
            hasClick = s[2]
            hasThud = s[3]
            hasSpin = s[4]
        } else {
            hasTick = false
            hasLowTick = false
            hasClick = false
            hasThud = false
            hasSpin = false
        }
    }

    fun play(cue: HapticCue, intensity: Float = 1.0f) {
        if (!hasVib) return
        val cfg = settings
        if (!HapticMath.isCueAllowed(cue, cfg)) return

        val now = SystemClock.elapsedRealtime()
        synchronized(lock) {
            if (!HapticMath.shouldAcceptTrigger(
                    cue = cue,
                    nowMs = now,
                    lastCueTimeMs = lastPerCueMs[cue.ordinal],
                    lastGlobalTimeMs = lastGlobalMs,
                    lastGlobalPriority = lastGlobalPriority
                )
            ) {
                return
            }
            lastPerCueMs[cue.ordinal] = now
            lastGlobalMs = now
            lastGlobalPriority = cue.priority
        }

        val scale = HapticMath.scaleFraction(intensity, cfg.hapticStrength)
        val effect = buildEffect(cue, scale, cfg.hapticStrength)
        dispatchEffect(effect, cue.isDrivingFfb)
    }

    /** Instant preview cue for Tuning -> Test Haptic Feel (bypasses cooldowns & priority blocking). */
    fun playTestCue(cue: HapticCue, intensity: Float = 1.0f) {
        if (!hasVib || released) return
        val cfg = settings
        if (!HapticMath.isCueAllowed(cue, cfg)) return
        val now = SystemClock.elapsedRealtime()
        synchronized(lock) {
            lastPerCueMs[cue.ordinal] = now
            lastGlobalMs = now
            lastGlobalPriority = cue.priority
        }
        val scale = HapticMath.scaleFraction(intensity, cfg.hapticStrength)
        val effect = buildEffect(cue, scale, cfg.hapticStrength)
        dispatchEffect(effect, cue.isDrivingFfb)
    }

    fun release() {
        released = true
        hapticExecutor.shutdown()
    }

    /** Legacy duration/amplitude compatibility bridge (for sliders/generic pulses). */
    fun playOneShot(durationMs: Long, amplitude: Int, isDrivingFfb: Boolean = false) {
        if (!hasVib) return
        val cfg = settings
        val enabled = if (isDrivingFfb) cfg.forceFeedbackEnabled else cfg.hapticFeedbackEnabled
        if (!enabled) return
        val scaledAmp = HapticMath.scaleAmplitude(amplitude, cfg.hapticStrength)
        val effect = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            VibrationEffect.createOneShot(durationMs.coerceIn(5L, 250L), if (hasAmp) scaledAmp else VibrationEffect.DEFAULT_AMPLITUDE)
        } else {
            null
        }
        if (effect != null) {
            dispatchEffect(effect, isDrivingFfb)
        } else {
            @Suppress("DEPRECATION")
            vibrator.vibrate(durationMs.coerceIn(5L, 250L))
        }
    }

    fun isRecentlyVibrating(windowMs: Long = 75L): Boolean {
        val last = synchronized(lock) { lastGlobalMs }
        return last > 0L && (SystemClock.elapsedRealtime() - last) < windowMs
    }

    fun onTelemetryFrame(
        telem: TruckTelemetryV2,
        rumbleLarge: Int,
        rumbleSmall: Int,
        isOverspeed: Boolean,
        coachMode: Boolean,
        isEv: Boolean = false
    ): Boolean {
        val peak = max(rumbleLarge, rumbleSmall)
        if (!hasFirstTelem) {
            hasFirstTelem = true
            prevGear = telem.gear
            prevParkBrake = telem.isParkBrake
            prevTrailerConn = telem.isTrailerConnected
            prevBusStage = telem.busStageCurrent
            prevDamagePct = telem.truckDamagePct
            prevOverspeed = isOverspeed
            prevBlinkActive = telem.isLeftBlinker || telem.isRightBlinker || telem.isHazard
            prevMotorActive = telem.isTractionMotorActive
            prevRegenActive = telem.isRegenActive
            prevSpeedKmh = telem.speedKmh
            return peak > 15
        }

        // 1. Critical collision / damage shock
        if (telem.truckDamagePct > prevDamagePct || rumbleLarge >= 230) {
            play(HapticCue.COLLISION_IMPACT, 1.0f)
        }
        prevDamagePct = telem.truckDamagePct

        // 2. EV traction ready, regen catch, smooth stop, and torque launch
        val motorOn = telem.isTractionMotorActive
        if (isEv && motorOn && !prevMotorActive) {
            play(HapticCue.EV_MOTOR_READY, 0.88f)
        }
        prevMotorActive = motorOn

        val regenNow = telem.isRegenActive
        if (isEv && regenNow && !prevRegenActive) {
            play(HapticCue.EV_REGEN_ENGAGE, 0.72f)
        }
        prevRegenActive = regenNow

        if (isEv && telem.motorPowerKw >= 310 && telem.speedKmh in 1.5f..38f) {
            val torqueNorm = (telem.motorPowerKw / 540f).coerceIn(0.45f, 0.95f)
            play(HapticCue.EV_TORQUE_SURGE, torqueNorm)
        }

        if (isEv && prevSpeedKmh > 2.5f && telem.speedKmh <= 0.6f && abs(telem.longitudinalG) < 0.22f) {
            play(HapticCue.EV_SMOOTH_STOP, 0.70f)
        }
        prevSpeedKmh = telem.speedKmh

        // 3. Transmission & mechanical discrete transitions (softened for EV drives)
        if (telem.gear != prevGear) {
            val selectorCross = (prevGear == 0 || telem.gear == 0 || (prevGear * telem.gear < 0))
            if (!isEv) {
                play(HapticCue.GEAR_SHIFT, 0.85f)
            } else if (selectorCross) {
                play(HapticCue.SWITCH_CLICK, 0.72f)
            } else if (telem.forwardGears in 3..6) {
                play(HapticCue.SWITCH_CLICK, 0.45f)
            }
            prevGear = telem.gear
        }
        if (telem.isParkBrake != prevParkBrake) {
            prevParkBrake = telem.isParkBrake
            play(HapticCue.PARK_BRAKE_SNAP, 0.9f)
        }
        if (telem.isTrailerConnected != prevTrailerConn) {
            prevTrailerConn = telem.isTrailerConnected
            play(HapticCue.TRAILER_LATCH, 0.95f)
        }
        if (telem.busStageCount > 0 && telem.busStageCurrent != prevBusStage && telem.busStageCurrent > 0) {
            play(HapticCue.BUS_STOP_ARRIVAL, 0.9f)
        }
        prevBusStage = telem.busStageCurrent

        // 4. Turn signal relay tick (continuous flash cadence when opt-in enabled)
        val blinkNow = telem.isLeftBlinker || telem.isRightBlinker || telem.isHazard
        if (blinkNow) {
            play(HapticCue.BLINKER_RELAY, if (!prevBlinkActive) 0.7f else 0.52f)
        }
        prevBlinkActive = blinkNow

        // 5. Driving safety warnings (rate-limited by cooldown)
        if (isOverspeed && (!prevOverspeed || telem.speedKmh > 10f)) {
            play(HapticCue.OVERSPEED_WARN, 0.85f)
        }
        prevOverspeed = isOverspeed

        if (telem.isLowAir || (telem.airPressureBar < 4.5f && motorOn)) {
            play(HapticCue.LOW_AIR_WARN, 0.9f)
        }
        if (isEv && telem.isScsLowEnergyWarn) {
            play(HapticCue.LOW_BATTERY_WARN, if (telem.fuelPercent <= 7) 1.0f else 0.78f)
        }
        val rpmRatio = if (telem.maxRpm > 100f) telem.engineRpm / telem.maxRpm else 0f
        if (!isEv && rpmRatio >= 0.92f && telem.isEngineRunning) {
            play(HapticCue.REDLINE_PULSE, 0.75f)
        }

        // 6. Coach harsh G-force alert vs Suspension bumps vs Surface grit
        val harshCoach = coachMode && (abs(telem.lateralG) > 0.25f || abs(telem.longitudinalG) > 0.30f)
        if (harshCoach) {
            val jerkNorm = (max(abs(telem.lateralG) / 0.45f, abs(telem.longitudinalG) / 0.50f)).coerceIn(0.45f, 1.0f)
            play(HapticCue.COACH_JERK, jerkNorm)
        } else if (rumbleLarge in 35..229) {
            play(HapticCue.SUSPENSION_THUD, (rumbleLarge / 225f).coerceIn(0.28f, 1.0f))
        } else if (rumbleSmall > 28) {
            play(HapticCue.ROAD_SURFACE, (rumbleSmall / 220f).coerceIn(0.22f, 0.9f))
        }

        return peak > 15 || harshCoach
    }

    private fun dispatchEffect(effect: VibrationEffect?, isDrivingFfb: Boolean) {
        if (effect == null || released) return
        val cfg = settings
        hapticExecutor.execute {
            if (released) return@execute
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    val usage = when {
                        isDrivingFfb -> VibrationAttributes.USAGE_MEDIA
                        cfg.hapticFollowSystemTouch -> VibrationAttributes.USAGE_TOUCH
                        else -> VibrationAttributes.USAGE_HARDWARE_FEEDBACK
                    }
                    val attrs = VibrationAttributes.Builder().setUsage(usage).build()
                    vibrator.vibrate(effect, attrs)
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    vibrator.vibrate(effect)
                }
            } catch (_: Exception) {}
        }
    }

    private fun buildEffect(cue: HapticCue, scale: Float, strength: Float): VibrationEffect? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            @Suppress("DEPRECATION")
            vibrator.vibrate(when (cue) {
                HapticCue.COLLISION_IMPACT -> 55L
                HapticCue.HOLD_CONFIRM, HapticCue.PARK_BRAKE_SNAP, HapticCue.TRAILER_LATCH,
                HapticCue.EV_MOTOR_READY -> 30L
                else -> 16L
            })
            return null
        }

        // Tier 1: Hardware LRA composition primitives
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && hasAnyPrimitive) {
            val comp = buildCompositionEffect(cue, scale)
            if (comp != null) return comp
        }

        // Tier 3: Fixed-amplitude motor (!hasAmp, e.g. Z-axis/ERM with ON_CALLBACK only):
        // Avoid blurry ~150ms OEM createPredefined fallbacks by using crisp spin-up pulse-width & multi-tap waveforms.
        if (!hasAmp) {
            return buildFixedAmplitudeWaveform(cue, scale)
        }

        // Tier 2: Variable-amplitude motor
        // Use predefined OEM effects only when near nominal strength (0.8) so Haptic strength slider meaningfully scales amplitude.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && abs(strength - 0.8f) <= 0.08f) {
            val predefined = when (cue) {
                HapticCue.UI_TICK, HapticCue.HOLD_PROGRESS, HapticCue.PEDAL_ENGAGE,
                HapticCue.PEDAL_NOTCH, HapticCue.STEER_NOTCH, HapticCue.TRACKPAD_MOVE,
                HapticCue.TRACKPAD_SCROLL, HapticCue.BLINKER_RELAY, HapticCue.EV_SMOOTH_STOP ->
                    VibrationEffect.EFFECT_TICK
                HapticCue.SWITCH_CLICK, HapticCue.STEP_NOTCH, HapticCue.TRACKPAD_LCLICK,
                HapticCue.STEER_CENTER ->
                    VibrationEffect.EFFECT_CLICK
                HapticCue.TRACKPAD_RCLICK, HapticCue.ACTION_CANCEL, HapticCue.OVERSPEED_WARN,
                HapticCue.LOW_AIR_WARN, HapticCue.LOW_BATTERY_WARN, HapticCue.BUS_STOP_ARRIVAL,
                HapticCue.EV_MOTOR_READY ->
                    VibrationEffect.EFFECT_DOUBLE_CLICK
                HapticCue.HOLD_CONFIRM, HapticCue.PEDAL_MAX, HapticCue.GEAR_SHIFT,
                HapticCue.PARK_BRAKE_SNAP, HapticCue.TRAILER_LATCH ->
                    VibrationEffect.EFFECT_HEAVY_CLICK
                else -> null
            }
            if (predefined != null) {
                return VibrationEffect.createPredefined(predefined)
            }
        }

        val amp: (Int) -> Int = { base ->
            HapticMath.scaleAmplitude((base * scale).roundToInt(), strength)
        }

        return when (cue) {
            HapticCue.COLLISION_IMPACT -> VibrationEffect.createWaveform(
                longArrayOf(0L, 42L, 28L, 34L, 24L, 22L),
                intArrayOf(0, amp(255), 0, amp(220), 0, amp(150)),
                -1
            )
            HapticCue.EV_REGEN_ENGAGE -> VibrationEffect.createWaveform(
                longArrayOf(0L, 14L, 22L, 18L, 20L, 14L),
                intArrayOf(0, amp(115), 0, amp(165), 0, amp(105)),
                -1
            )
            HapticCue.EV_TORQUE_SURGE -> VibrationEffect.createWaveform(
                longArrayOf(0L, 20L, 20L, 24L),
                intArrayOf(0, amp(175), 0, amp(220)),
                -1
            )
            HapticCue.SUSPENSION_THUD, HapticCue.COACH_JERK ->
                VibrationEffect.createOneShot(26L, amp((195 * scale).roundToInt().coerceIn(70, 240)))
            HapticCue.ROAD_SURFACE ->
                VibrationEffect.createOneShot(16L, amp((135 * scale).roundToInt().coerceIn(35, 175)))
            HapticCue.REDLINE_PULSE -> VibrationEffect.createWaveform(
                longArrayOf(0L, 18L, 55L, 22L),
                intArrayOf(0, amp(165), 0, amp(205)),
                -1
            )
            else -> VibrationEffect.createOneShot(14L, amp(135))
        }
    }

    private fun buildFixedAmplitudeWaveform(cue: HapticCue, scale: Float): VibrationEffect {
        val def = VibrationEffect.DEFAULT_AMPLITUDE
        val ms: (Long, Long, Long) -> Long = { base, min, max -> HapticMath.scalePulseMs(base, scale, min, max) }
        return when (cue) {
            HapticCue.COLLISION_IMPACT -> VibrationEffect.createWaveform(
                longArrayOf(0L, ms(48L, 28L, 62L), 26L, ms(38L, 22L, 50L), 22L, ms(26L, 14L, 36L)), -1
            )
            HapticCue.EV_MOTOR_READY -> VibrationEffect.createWaveform(
                longArrayOf(0L, ms(14L, 10L, 22L), 34L, ms(24L, 14L, 34L)), -1
            )
            HapticCue.EV_REGEN_ENGAGE -> VibrationEffect.createWaveform(
                longArrayOf(0L, ms(14L, 9L, 20L), 24L, ms(18L, 12L, 26L), 24L, ms(14L, 9L, 20L)), -1
            )
            HapticCue.EV_TORQUE_SURGE -> VibrationEffect.createWaveform(
                longArrayOf(0L, ms(20L, 12L, 28L), 22L, ms(26L, 16L, 36L)), -1
            )
            HapticCue.OVERSPEED_WARN, HapticCue.LOW_AIR_WARN, HapticCue.LOW_BATTERY_WARN, HapticCue.REDLINE_PULSE ->
                VibrationEffect.createWaveform(
                    longArrayOf(0L, ms(18L, 11L, 26L), 52L, ms(22L, 13L, 30L), 52L, ms(18L, 11L, 26L)), -1
                )
            HapticCue.HOLD_CONFIRM, HapticCue.TRAILER_LATCH, HapticCue.BUS_STOP_ARRIVAL, HapticCue.PARK_BRAKE_SNAP ->
                VibrationEffect.createWaveform(
                    longArrayOf(0L, ms(22L, 13L, 32L), 30L, ms(16L, 10L, 24L)), -1
                )
            HapticCue.TRACKPAD_RCLICK, HapticCue.ACTION_CANCEL, HapticCue.PEDAL_ABS_HOT ->
                VibrationEffect.createWaveform(
                    longArrayOf(0L, ms(15L, 10L, 22L), 30L, ms(15L, 10L, 22L)), -1
                )
            HapticCue.SUSPENSION_THUD, HapticCue.COACH_JERK ->
                VibrationEffect.createOneShot(ms(30L, 16L, 48L), def)
            HapticCue.ROAD_SURFACE ->
                VibrationEffect.createOneShot(ms(16L, 10L, 26L), def)
            HapticCue.SWITCH_CLICK, HapticCue.STEP_NOTCH, HapticCue.TRACKPAD_LCLICK,
            HapticCue.STEER_CENTER, HapticCue.GEAR_SHIFT, HapticCue.PEDAL_MAX ->
                VibrationEffect.createOneShot(ms(21L, 11L, 32L), def)
            else ->
                VibrationEffect.createOneShot(ms(14L, 9L, 22L), def)
        }
    }

    private fun buildCompositionEffect(cue: HapticCue, scale: Float): VibrationEffect? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
        fun pTick(s: Float) = if (hasTick) VibrationEffect.Composition.PRIMITIVE_TICK else if (hasClick) VibrationEffect.Composition.PRIMITIVE_CLICK else -1
        fun pLow(s: Float) = if (hasLowTick) VibrationEffect.Composition.PRIMITIVE_LOW_TICK else pTick(s)
        fun pClick(s: Float) = if (hasClick) VibrationEffect.Composition.PRIMITIVE_CLICK else pTick(s)
        fun pThud(s: Float) = if (hasThud) VibrationEffect.Composition.PRIMITIVE_THUD else pClick(s)
        fun pSpin(s: Float) = if (hasSpin) VibrationEffect.Composition.PRIMITIVE_SPIN else pThud(s)

        val comp = VibrationEffect.startComposition()
        var added = 0
        fun add(prim: Int, frac: Float, delayMs: Int = 0) {
            if (prim < 0) return
            val s = (frac * scale).coerceIn(0.08f, 1.0f)
            if (delayMs > 0) comp.addPrimitive(prim, s, delayMs) else comp.addPrimitive(prim, s)
            added++
        }

        when (cue) {
            HapticCue.UI_TICK, HapticCue.PEDAL_NOTCH -> add(pTick(scale), 0.48f)
            HapticCue.SWITCH_CLICK, HapticCue.STEP_NOTCH, HapticCue.TRACKPAD_LCLICK, HapticCue.STEER_CENTER ->
                add(pClick(scale), 0.72f)
            HapticCue.HOLD_PROGRESS, HapticCue.PEDAL_ENGAGE, HapticCue.STEER_NOTCH,
            HapticCue.TRACKPAD_MOVE, HapticCue.TRACKPAD_SCROLL, HapticCue.BLINKER_RELAY ->
                add(pLow(scale), 0.34f)
            HapticCue.HOLD_CONFIRM, HapticCue.TRAILER_LATCH -> {
                add(pThud(scale), 0.88f)
                add(pClick(scale), 0.68f, 36)
            }
            HapticCue.ACTION_CANCEL -> {
                add(pLow(scale), 0.45f)
                add(pLow(scale), 0.30f, 44)
            }
            HapticCue.PEDAL_MAX -> add(pThud(scale), 0.78f)
            HapticCue.PEDAL_ABS_HOT -> {
                add(pLow(scale), 0.42f)
                add(pLow(scale), 0.42f, 35)
            }
            HapticCue.TRACKPAD_RCLICK -> {
                add(pClick(scale), 0.60f)
                add(pTick(scale), 0.45f, 40)
            }
            HapticCue.GEAR_SHIFT -> {
                add(pThud(scale), 0.65f)
                add(pTick(scale), 0.38f, 24)
            }
            HapticCue.EV_MOTOR_READY -> {
                add(pLow(scale), 0.55f)
                add(pTick(scale), 0.78f, 38)
            }
            HapticCue.EV_REGEN_ENGAGE -> {
                add(pSpin(scale), 0.42f)
                add(pLow(scale), 0.36f, 28)
            }
            HapticCue.EV_TORQUE_SURGE -> {
                add(pLow(scale), 0.68f)
                add(pThud(scale), 0.50f, 24)
            }
            HapticCue.EV_SMOOTH_STOP -> add(pTick(scale), 0.42f)
            HapticCue.PARK_BRAKE_SNAP -> {
                add(pThud(scale), 0.85f)
                add(pThud(scale), 0.55f, 45)
            }
            HapticCue.BUS_STOP_ARRIVAL -> {
                add(pTick(scale), 0.55f)
                add(pClick(scale), 0.82f, 65)
            }
            HapticCue.ROAD_SURFACE -> add(pSpin(scale), 0.42f)
            HapticCue.SUSPENSION_THUD, HapticCue.COACH_JERK -> add(pThud(scale), 0.82f)
            HapticCue.OVERSPEED_WARN -> {
                add(pClick(scale), 0.72f)
                add(pClick(scale), 0.72f, 65)
                add(pClick(scale), 0.65f, 65)
            }
            HapticCue.LOW_BATTERY_WARN -> {
                add(pTick(scale), 0.78f)
                add(pLow(scale), 0.68f, 95)
            }
            HapticCue.LOW_AIR_WARN, HapticCue.REDLINE_PULSE -> {
                add(pThud(scale), 0.80f)
                add(pThud(scale), 0.72f, 70)
            }
            HapticCue.COLLISION_IMPACT -> {
                add(pThud(scale), 1.0f)
                add(pThud(scale), 0.85f, 32)
                add(pSpin(scale), 0.70f, 36)
            }
        }
        return if (added > 0) comp.compose() else null
    }
}
