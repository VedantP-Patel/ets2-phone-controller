package com.ets2controller.ui

import com.ets2controller.network.TruckTelemetryV2
import kotlin.math.abs
import kotlin.math.roundToInt

private const val KMH_TO_MPH = 0.621371f

data class SpeedDisplayState(
    val useMph: Boolean,
    val unitLabel: String,          // "mph" or "km/h"
    val distUnitLabel: String,      // "mi" or "km"
    val factor: Float,              // 0.621371f or 1f
    val speed: Int,
    val limit: Int,                 // 0 if no limit
    val cruise: Int,                // converted cruise speed
    val overspeed: Boolean,
    val roadSignSubLabel: String?,  // e.g., "60 mph" when display is km/h on a UK road, or "80 km/h" when mph on EU road
    val isAutoMode: Boolean,
    val autoReason: String          // "ETS2 MPH", "UK AREA", "EU", "MANUAL"
)

fun nextSpeedUnitMode(current: String): String = when (current) {
    "AUTO" -> "KMH"
    "KMH" -> "MPH"
    else -> "AUTO"
}

fun formatSpeedValue(kmh: Float, useMph: Boolean): Int =
    if (kmh <= 0.1f) 0 else if (useMph) (kmh * KMH_TO_MPH).roundToInt() else kmh.roundToInt()

/** True if ETS2 coordinates fall inside Great Britain / Northern Ireland map bounds (excludes Calais & mainland). */
fun isInUkMapArea(worldX: Float, worldZ: Float): Boolean =
    (worldX != 0f || worldZ != 0f) && worldX < -31500f && worldZ < -3200f

/**
 * Checks whether a precise km/h road speed limit matches UK imperial road limits (20/30/40/60/70 mph,
 * or 50 mph when fractional tenths are closer to 80.5 km/h than 80.0 km/h).
 */
fun isUkImperialLimit(limitKmh: Float): Boolean {
    if (limitKmh <= 1f) return false
    val unambiguousUkLimits = floatArrayOf(32.19f, 48.28f, 64.37f, 96.56f, 112.65f)
    if (unambiguousUkLimits.any { abs(limitKmh - it) <= 0.35f }) return true
    if (abs(limitKmh - 80.47f) <= 0.15f) return true // exact 50 mph = 80.47 km/h vs 80.0 km/h
    return false
}

fun isContinentalMetricLimit(limitKmh: Float): Boolean {
    if (limitKmh <= 1f) return false
    // Common European km/h speed limits not close to UK imperial limits
    val nearest5 = (limitKmh / 5f).roundToInt() * 5f
    return abs(limitKmh - nearest5) <= 0.25f && abs(limitKmh - 80.47f) > 0.15f && !isUkImperialLimit(limitKmh)
}

fun resolveSpeedDisplay(
    speedUnitMode: String,
    t: TruckTelemetryV2,
    ukAreaLatched: Boolean = false
): SpeedDisplayState {
    val isAuto = (speedUnitMode == "AUTO")
    val inUk = isInUkMapArea(t.worldX, t.worldZ)
    val roadIsImperial = isUkImperialLimit(t.speedLimitKmh) || (inUk && !isContinentalMetricLimit(t.speedLimitKmh))
    val roadIsMetric = isContinentalMetricLimit(t.speedLimitKmh)

    val effectiveUkArea = when {
        roadIsImperial -> true
        roadIsMetric && !inUk -> false
        inUk -> true
        else -> ukAreaLatched
    }

    val useMph: Boolean
    val reason: String
    when (speedUnitMode) {
        "MPH" -> {
            useMph = true
            reason = "MANUAL"
        }
        "KMH" -> {
            useMph = false
            reason = "MANUAL"
        }
        else -> {
            when {
                t.isEts2UseMph -> {
                    useMph = true
                    reason = "ETS2 MPH"
                }
                effectiveUkArea -> {
                    useMph = true
                    reason = "UK AREA"
                }
                else -> {
                    useMph = false
                    reason = "EU"
                }
            }
        }
    }

    val factor = if (useMph) KMH_TO_MPH else 1f
    val speed = formatSpeedValue(t.speedKmh, useMph)
    val limit = formatSpeedValue(t.speedLimitKmh, useMph)
    val cruise = formatSpeedValue(t.cruiseSpeedKmh, useMph)
    val margin = if (useMph) 3 else 5
    val overspeed = limit > 0 && speed > limit + margin

    val roadSubLabel = when {
        t.speedLimitKmh <= 1f -> null
        !useMph && isUkImperialLimit(t.speedLimitKmh) -> "${formatSpeedValue(t.speedLimitKmh, true)} mph"
        useMph && isContinentalMetricLimit(t.speedLimitKmh) -> "${formatSpeedValue(t.speedLimitKmh, false)} km/h"
        else -> null
    }

    return SpeedDisplayState(
        useMph = useMph,
        unitLabel = if (useMph) "mph" else "km/h",
        distUnitLabel = if (useMph) "mi" else "km",
        factor = factor,
        speed = speed,
        limit = limit,
        cruise = cruise,
        overspeed = overspeed,
        roadSignSubLabel = roadSubLabel,
        isAutoMode = isAuto,
        autoReason = reason
    )
}
