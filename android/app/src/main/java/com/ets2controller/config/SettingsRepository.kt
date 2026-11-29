package com.ets2controller.config

import android.content.Context
import android.content.SharedPreferences

const val MAX_CONTROL_BIT = 83

val DEFAULT_QUICK_DOCK_BITS: List<Int> = listOf(1, 2, 22, 58, 54, 55, 32, 59)
val COACH_QUICK_DOCK_BITS: List<Int> = listOf(1, 30, 64, 65, 58, 66, 50, 53)

data class ControllerSettings(
    val serverIp: String = "",
    val serverPort: Int = 5005,
    val steeringDeadzoneDeg: Float = 0.5f,
    val steeringMaxAngleDeg: Float = 45.0f,
    val steeringCurvePower: Float = 1.0f,
    val filterMinCutoff: Float = 1.2f,
    val filterBeta: Float = 0.06f,
    val invertSteering: Boolean = false,
    val wheelMode1to1: Boolean = false,
    val wheelDegreesRange: Float = 900.0f,
    val casterSpringStrength: Float = 0.0f, // 0.0 to 1.0
    val clusterTheme: String = "SCANIA_AMBER", // SCANIA_AMBER, VOLVO_CYAN, MERCEDES_GREEN, DAF_WHITE
    val speedUnitMph: Boolean = false,
    val speedUnitMode: String = "AUTO", // AUTO, KMH, MPH
    val hapticFeedbackEnabled: Boolean = true,
    val forceFeedbackEnabled: Boolean = true,
    val soundEffectsEnabled: Boolean = true,
    val autoCancelBlinkers: Boolean = true,
    val steeringHapticTension: Boolean = true,
    val gravityAnchorEnabled: Boolean = true,
    val autoZeroRecenterSensitivity: Float = 1.0f,
    val centerSnapAssistance: Boolean = true,
    // Design v2 controls and safety
    val holdConfirmMs: Int = 400,
    val controlScale: Float = 1.0f,
    val leftHanded: Boolean = false,
    val hapticStrength: Float = 0.8f,
    val edgeGuardDp: Int = 14,
    val brakeWins: Boolean = true,
    val slideOffCancel: Boolean = true,
    val hazardNeedsHold: Boolean = true,
    val speedSensitivity: Float = 0.4f,
    val speedSensitiveDeadzone: Boolean = true,
    // Ergonomics & motion preferences
    val ergonomicLayout: Boolean = true,
    val relativePedalDrag: Boolean = false,
    val reduceMotion: Boolean = false,
    val orientationMode: String = "LANDSCAPE", // LANDSCAPE, REVERSE, SENSOR
    val quickDockBits: List<Int> = DEFAULT_QUICK_DOCK_BITS,
    val coachQuickDockBits: List<Int> = COACH_QUICK_DOCK_BITS,
    val coachMode: Boolean = false,
    val autoDetectCoachMode: Boolean = true,
    val radioUsePhoneStream: Boolean = false,
    val blinkerHapticEnabled: Boolean = false,
    val warningHapticsEnabled: Boolean = true,
    val gyroBiasX: Float = 0f,
    val gyroBiasY: Float = 0f,
    val gyroBiasZ: Float = 0f,
    val powertrainMode: String = "AUTO", // AUTO, DIESEL, ELECTRIC
    val hapticFollowSystemTouch: Boolean = false,
    val volumeKeyMode: String = "OFF", // OFF, ZERO_REGRIP, RETARDER
    val driveFocusLock: Boolean = false
) {
    val activeQuickDockBits: List<Int>
        get() = if (coachMode) coachQuickDockBits else quickDockBits
}

fun normalizeQuickDockBits(
    bits: List<Int>,
    defaults: List<Int> = DEFAULT_QUICK_DOCK_BITS
): List<Int> {
    val clean = bits.filter { it in 0..MAX_CONTROL_BIT }.distinct().toMutableList()
    for (fallback in defaults) {
        if (clean.size >= 8) break
        if (fallback !in clean) clean.add(fallback)
    }
    for (fallback in DEFAULT_QUICK_DOCK_BITS) {
        if (clean.size >= 8) break
        if (fallback !in clean) clean.add(fallback)
    }
    return clean.take(8)
}

fun swapQuickDockSlots(
    bits: List<Int>,
    fromIdx: Int,
    toIdx: Int,
    defaults: List<Int> = DEFAULT_QUICK_DOCK_BITS
): List<Int> {
    val list = normalizeQuickDockBits(bits, defaults).toMutableList()
    if (fromIdx !in list.indices || toIdx !in list.indices || fromIdx == toIdx) return list
    val tmp = list[fromIdx]
    list[fromIdx] = list[toIdx]
    list[toIdx] = tmp
    return list
}

fun placeInQuickDockSlot(
    bits: List<Int>,
    slotIdx: Int,
    newBit: Int,
    defaults: List<Int> = DEFAULT_QUICK_DOCK_BITS
): List<Int> {
    val list = normalizeQuickDockBits(bits, defaults).toMutableList()
    if (slotIdx !in list.indices || newBit !in 0..MAX_CONTROL_BIT) return list
    val existingIdx = list.indexOf(newBit)
    if (existingIdx >= 0) {
        val old = list[slotIdx]
        list[slotIdx] = newBit
        list[existingIdx] = old
    } else {
        list[slotIdx] = newBit
    }
    return list
}

fun resolveCoachAutoDetect(
    prevBusDetected: Boolean?,
    currentBusDetected: Boolean,
    currentCoachMode: Boolean,
    autoDetectEnabled: Boolean
): Pair<Boolean, Boolean> {
    if (!autoDetectEnabled) return currentCoachMode to currentBusDetected
    val nextCoach = when {
        prevBusDetected == null -> if (currentBusDetected) true else currentCoachMode
        !prevBusDetected && currentBusDetected -> true
        prevBusDetected && !currentBusDetected -> false
        else -> currentCoachMode
    }
    return nextCoach to currentBusDetected
}

fun resolveIsElectricVehicle(
    powertrainMode: String,
    telemetry: com.ets2controller.network.TruckTelemetryV2,
    schedule: com.ets2controller.network.TripSchedule = com.ets2controller.network.TripSchedule()
): Boolean = when (powertrainMode) {
    "ELECTRIC" -> true
    "DIESEL" -> false
    else -> telemetry.isEvPowertrainDetected || schedule.isEvPowertrain
}

class SettingsRepository(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("ets2_controller_prefs", Context.MODE_PRIVATE)

    fun loadSettings(): ControllerSettings {
        val effectiveIp = prefs.getString("server_ip", "") ?: ""

        val savedBeta = prefs.getFloat("beta", 0.06f)
        val effectiveBeta = savedBeta.coerceIn(0.02f, 0.25f)

        val savedMinCutoff = prefs.getFloat("min_cutoff", 1.2f)
        val effectiveMinCutoff = savedMinCutoff.coerceIn(0.4f, 2.5f)

        val savedDz = prefs.getFloat("deadzone", 0.5f)
        val effectiveDz = if (savedDz >= 2.9f && savedDz <= 3.1f) 0.5f else savedDz

        val savedCurve = prefs.getFloat("curve_power", 1.0f)
        val effectiveCurve = if (savedCurve >= 1.35f && savedCurve <= 1.45f) 1.0f else savedCurve

        val legacyMph = prefs.getBoolean("speed_unit_mph", false)
        val unitMode = prefs.getString("speed_unit_mode", null) ?: if (legacyMph) "MPH" else "AUTO"

        return ControllerSettings(
            serverIp = effectiveIp,
            serverPort = prefs.getInt("server_port", 5005),
            steeringDeadzoneDeg = effectiveDz,
            steeringMaxAngleDeg = prefs.getFloat("max_angle", 45.0f),
            steeringCurvePower = effectiveCurve,
            filterMinCutoff = effectiveMinCutoff,
            filterBeta = effectiveBeta,
            invertSteering = prefs.getBoolean("invert_steering", false),
            wheelMode1to1 = prefs.getBoolean("wheel_mode_1to1", false),
            wheelDegreesRange = prefs.getFloat("wheel_degrees_range", 900.0f),
            casterSpringStrength = prefs.getFloat("caster_spring", 0.0f),
            clusterTheme = prefs.getString("cluster_theme", "SCANIA_AMBER") ?: "SCANIA_AMBER",
            speedUnitMph = (unitMode == "MPH"),
            speedUnitMode = unitMode,
            hapticFeedbackEnabled = prefs.getBoolean("haptics", true),
            forceFeedbackEnabled = prefs.getBoolean("ffb", true),
            soundEffectsEnabled = prefs.getBoolean("sound_effects", true),
            autoCancelBlinkers = prefs.getBoolean("auto_cancel_blinkers", true),
            steeringHapticTension = prefs.getBoolean("steering_haptic_tension", true),
            gravityAnchorEnabled = prefs.getBoolean("gravity_anchor_enabled", true),
            autoZeroRecenterSensitivity = prefs.getFloat("auto_zero_sensitivity", 1.0f),
            centerSnapAssistance = prefs.getBoolean("center_snap_assistance", true),
            holdConfirmMs = prefs.getInt("hold_confirm_ms", 400),
            controlScale = prefs.getFloat("control_scale", 1.0f),
            leftHanded = prefs.getBoolean("left_handed", false),
            hapticStrength = prefs.getFloat("haptic_strength", 0.8f),
            edgeGuardDp = prefs.getInt("edge_guard_dp", 14),
            brakeWins = prefs.getBoolean("brake_wins", true),
            slideOffCancel = prefs.getBoolean("slide_off_cancel", true),
            hazardNeedsHold = prefs.getBoolean("hazard_needs_hold", true),
            speedSensitivity = prefs.getFloat("speed_sensitivity", 0.4f),
            speedSensitiveDeadzone = prefs.getBoolean("speed_sensitive_deadzone", true),
            ergonomicLayout = prefs.getBoolean("ergonomic_layout", true),
            relativePedalDrag = prefs.getBoolean("relative_pedal_drag", false),
            reduceMotion = prefs.getBoolean("reduce_motion", false),
            orientationMode = prefs.getString("orientation_mode", "LANDSCAPE") ?: "LANDSCAPE",
            quickDockBits = parseQuickDockBits(prefs.getString("quick_dock_bits", null), DEFAULT_QUICK_DOCK_BITS),
            coachQuickDockBits = parseQuickDockBits(prefs.getString("coach_quick_dock_bits", null), COACH_QUICK_DOCK_BITS),
            coachMode = prefs.getBoolean("coach_mode", false),
            autoDetectCoachMode = prefs.getBoolean("auto_detect_coach_mode", true),
            radioUsePhoneStream = prefs.getBoolean("radio_use_phone_stream", false),
            blinkerHapticEnabled = prefs.getBoolean("blinker_haptic_enabled", false),
            warningHapticsEnabled = prefs.getBoolean("warning_haptics_enabled", true),
            gyroBiasX = prefs.getFloat("gyro_bias_x", 0f),
            gyroBiasY = prefs.getFloat("gyro_bias_y", 0f),
            gyroBiasZ = prefs.getFloat("gyro_bias_z", 0f),
            powertrainMode = prefs.getString("powertrain_mode", "AUTO") ?: "AUTO",
            hapticFollowSystemTouch = prefs.getBoolean("haptic_follow_system_touch", false),
            volumeKeyMode = prefs.getString("volume_key_mode", "OFF") ?: "OFF",
            driveFocusLock = prefs.getBoolean("drive_focus_lock", false)
        )
    }

    private fun parseQuickDockBits(raw: String?, defaults: List<Int>): List<Int> {
        if (raw.isNullOrBlank()) return defaults
        val parsed = raw.split(',').mapNotNull { it.trim().toIntOrNull() }
        return if (parsed.isEmpty()) defaults else normalizeQuickDockBits(parsed, defaults)
    }

    fun saveSettings(settings: ControllerSettings) {
        prefs.edit()
            .putString("server_ip", settings.serverIp)
            .putInt("server_port", settings.serverPort)
            .putFloat("deadzone", settings.steeringDeadzoneDeg)
            .putFloat("max_angle", settings.steeringMaxAngleDeg)
            .putFloat("curve_power", settings.steeringCurvePower)
            .putFloat("min_cutoff", settings.filterMinCutoff)
            .putFloat("beta", settings.filterBeta)
            .putBoolean("invert_steering", settings.invertSteering)
            .putBoolean("wheel_mode_1to1", settings.wheelMode1to1)
            .putFloat("wheel_degrees_range", settings.wheelDegreesRange)
            .putFloat("caster_spring", settings.casterSpringStrength)
            .putString("cluster_theme", settings.clusterTheme)
            .putBoolean("speed_unit_mph", settings.speedUnitMode == "MPH" || settings.speedUnitMph)
            .putString("speed_unit_mode", settings.speedUnitMode)
            .putBoolean("haptics", settings.hapticFeedbackEnabled)
            .putBoolean("ffb", settings.forceFeedbackEnabled)
            .putBoolean("sound_effects", settings.soundEffectsEnabled)
            .putBoolean("auto_cancel_blinkers", settings.autoCancelBlinkers)
            .putBoolean("steering_haptic_tension", settings.steeringHapticTension)
            .putBoolean("gravity_anchor_enabled", settings.gravityAnchorEnabled)
            .putFloat("auto_zero_sensitivity", settings.autoZeroRecenterSensitivity)
            .putBoolean("center_snap_assistance", settings.centerSnapAssistance)
            .putInt("hold_confirm_ms", settings.holdConfirmMs)
            .putFloat("control_scale", settings.controlScale)
            .putBoolean("left_handed", settings.leftHanded)
            .putFloat("haptic_strength", settings.hapticStrength)
            .putInt("edge_guard_dp", settings.edgeGuardDp)
            .putBoolean("brake_wins", settings.brakeWins)
            .putBoolean("slide_off_cancel", settings.slideOffCancel)
            .putBoolean("hazard_needs_hold", settings.hazardNeedsHold)
            .putFloat("speed_sensitivity", settings.speedSensitivity)
            .putBoolean("speed_sensitive_deadzone", settings.speedSensitiveDeadzone)
            .putBoolean("ergonomic_layout", settings.ergonomicLayout)
            .putBoolean("relative_pedal_drag", settings.relativePedalDrag)
            .putBoolean("reduce_motion", settings.reduceMotion)
            .putString("orientation_mode", settings.orientationMode)
            .putString("quick_dock_bits", normalizeQuickDockBits(settings.quickDockBits, DEFAULT_QUICK_DOCK_BITS).joinToString(","))
            .putString("coach_quick_dock_bits", normalizeQuickDockBits(settings.coachQuickDockBits, COACH_QUICK_DOCK_BITS).joinToString(","))
            .putBoolean("coach_mode", settings.coachMode)
            .putBoolean("auto_detect_coach_mode", settings.autoDetectCoachMode)
            .putBoolean("radio_use_phone_stream", settings.radioUsePhoneStream)
            .putBoolean("blinker_haptic_enabled", settings.blinkerHapticEnabled)
            .putBoolean("warning_haptics_enabled", settings.warningHapticsEnabled)
            .putFloat("gyro_bias_x", settings.gyroBiasX)
            .putFloat("gyro_bias_y", settings.gyroBiasY)
            .putFloat("gyro_bias_z", settings.gyroBiasZ)
            .putString("powertrain_mode", settings.powertrainMode)
            .putBoolean("haptic_follow_system_touch", settings.hapticFollowSystemTouch)
            .putString("volume_key_mode", settings.volumeKeyMode)
            .putBoolean("drive_focus_lock", settings.driveFocusLock)
            .apply()
    }
}
