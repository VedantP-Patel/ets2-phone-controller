package com.ets2controller.sensor

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sign
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure 3D quaternion and vector math for posture-invariant, drift-free steering.
 * Device coordinate frame (+X right, +Y top, +Z out of screen toward viewer):
 * Clockwise wheel rotation (steer right) is a negative rotation around +Z, yielding positive degrees.
 */
data class Quat(val x: Float, val y: Float, val z: Float, val w: Float) {
    fun normalized(): Quat {
        val len = sqrt(x * x + y * y + z * z + w * w)
        return if (len > 1e-6f) Quat(x / len, y / len, z / len, w / len) else IDENTITY
    }

    fun inv(): Quat = Quat(-x, -y, -z, w)

    fun mul(o: Quat): Quat = Quat(
        x = w * o.x + x * o.w + y * o.z - z * o.y,
        y = w * o.y - x * o.z + y * o.w + z * o.x,
        z = w * o.z + x * o.y - y * o.x + z * o.w,
        w = w * o.w - x * o.x - y * o.y - z * o.z
    )

    /**
     * World +Z (up / reaction to gravity) expressed in device coordinates.
     * Matches Row 2 (R[6], R[7], R[8]) of SensorManager.getRotationMatrixFromVector.
     */
    fun worldUpInDevice(): Triple<Float, Float, Float> {
        val ux = 2.0f * (x * z - w * y)
        val uy = 2.0f * (y * z + w * x)
        val uz = 1.0f - 2.0f * (x * x + y * y)
        return Triple(ux, uy, uz)
    }

    companion object {
        val IDENTITY = Quat(0f, 0f, 0f, 1f)

        fun fromRotationVector(values: FloatArray): Quat {
            if (values.size < 3) return IDENTITY
            val vx = values[0]
            val vy = values[1]
            val vz = values[2]
            val vw = if (values.size >= 4) {
                values[3]
            } else {
                val t = 1.0f - (vx * vx + vy * vy + vz * vz)
                if (t > 0.0f) sqrt(t) else 0.0f
            }
            return Quat(vx, vy, vz, vw).normalized()
        }

        fun fromAxisAngle(ax: Float, ay: Float, az: Float, angleRad: Float): Quat {
            val len = sqrt(ax * ax + ay * ay + az * az)
            if (len < 1e-6f || abs(angleRad) < 1e-8f) return IDENTITY
            val half = angleRad * 0.5f
            val s = sin(half) / len
            return Quat(ax * s, ay * s, az * s, cos(half)).normalized()
        }
    }
}

object QuaternionSteeringMath {

    fun wrapAngle180(angleDeg: Float): Float {
        var a = (angleDeg + 180.0f) % 360.0f
        if (a < 0.0f) a += 360.0f
        return a - 180.0f
    }

    /**
     * Extracts signed clockwise steering twist around device +Z from relative rotation qRel = qRef.inv().mul(qCurr).
     * Pitch (rotation about X/Y) cancels out algebraically in atan2(z, w) across upright, 45 deg lap, and flat grips.
     */
    fun extractClockwiseTwistZDeg(qRel: Quat): Float {
        val rawRad = -2.0 * atan2(qRel.z.toDouble(), qRel.w.toDouble())
        return wrapAngle180(Math.toDegrees(rawRad).toFloat())
    }

    fun relativeClockwiseTwistDeg(qRef: Quat, qCurr: Quat): Float {
        val qRel = qRef.inv().mul(qCurr)
        return extractClockwiseTwistZDeg(qRel)
    }

    /**
     * Frame-to-frame incremental clockwise twist around device +Z: qDelta = qPrev.inv().mul(qCurr).
     * Because frame-to-frame deltas are small (qDelta.w ~ 1.0), this is mathematically immune to
     * +/-180 deg pitch/roll singularities that can snap distant-reference atan2(z, w) to full lock.
     */
    fun incrementalClockwiseTwistDeg(qPrev: Quat, qCurr: Quat): Float {
        val qDelta = qPrev.inv().mul(qCurr)
        val twistNormSq = qDelta.z * qDelta.z + qDelta.w * qDelta.w
        if (twistNormSq < 0.01f) return 0.0f
        val rawRad = -2.0 * atan2(qDelta.z.toDouble(), qDelta.w.toDouble())
        return wrapAngle180(Math.toDegrees(rawRad).toFloat())
    }

    /**
     * Minimal angular distance in degrees between two unit quaternions, used for HAL glitch detection.
     */
    fun angularDistanceDeg(a: Quat, b: Quat): Float {
        val dot = abs(a.x * b.x + a.y * b.y + a.z * b.z + a.w * b.w).coerceIn(0.0f, 1.0f)
        return Math.toDegrees(2.0 * acos(dot.toDouble())).toFloat()
    }

    /**
     * Classifies phone holding posture from the unit Up/Gravity vector in device coords.
     */
    fun classifyPosture(ux: Float, uy: Float, uz: Float): String {
        val mag = sqrt(ux * ux + uy * uy + uz * uz).coerceAtLeast(1e-4f)
        val screenFrac = sqrt(ux * ux + uy * uy) / mag
        return when {
            screenFrac < 0.34f -> "FLAT"
            screenFrac < 0.85f -> "ANGLED"
            else -> "UPRIGHT"
        }
    }

    /**
     * Fallback 3D XY-projected gravity angle for Gyro-less phones.
     * Right/CW wheel rotation yields positive degrees matching extractClockwiseTwistZDeg.
     */
    fun computeGravityOnlyAngleDeg(refGx: Float, refGy: Float, curGx: Float, curGy: Float): Float? {
        val refMag = sqrt(refGx * refGx + refGy * refGy)
        val curMag = sqrt(curGx * curGx + curGy * curGy)
        if (refMag < 1.8f || curMag < 1.8f) return null
        val rx = refGx / refMag
        val ry = refGy / refMag
        val gx = curGx / curMag
        val gy = curGy / curMag
        return Math.toDegrees(atan2((rx * gy - ry * gx).toDouble(), (rx * gx + ry * gy).toDouble())).toFloat()
    }

    /**
     * All-posture gravity steering for phones without a hardware gyroscope:
     * - When ref was captured angled/upright (refMag >= 2.2), OR when currently held clearly upright (|curGz| < 6.0 & XY >= 5.0):
     *   uses full 2D XY wheel rotation around +Z.
     * - When ref was captured flat/low-angle and phone stays near-flat: maps continuous lateral handlebar roll
     *   around the viewing axis with zero discontinuity up to +/-80 deg.
     */
    fun computeAccelOnlySteeringDeg(
        refGx: Float,
        refGy: Float,
        refGz: Float,
        curGx: Float,
        curGy: Float,
        curGz: Float,
        reverseLandscape: Boolean = false
    ): Float {
        val curMag = sqrt(curGx * curGx + curGy * curGy)
        val refMag = sqrt(refGx * refGx + refGy * refGy)

        val uprightDeg: Float? = if (curMag >= 1.8f) {
            val rx: Float
            val ry: Float
            if (refMag >= 2.2f) {
                rx = refGx / refMag
                ry = refGy / refMag
            } else {
                rx = if (reverseLandscape) 1f else -1f
                ry = 0f
            }
            val gx = curGx / curMag
            val gy = curGy / curMag
            Math.toDegrees(atan2((rx * gy - ry * gx).toDouble(), (rx * gx + ry * gy).toDouble())).toFloat()
        } else {
            null
        }

        val flatSign = if (reverseLandscape) -1f else 1f
        val dGy = (curGy - refGy) * flatSign
        val baseSpan = sqrt(curGx * curGx + curGz * curGz).coerceAtLeast(2.5f)
        val flatDeg = (Math.toDegrees(atan2(dGy.toDouble(), baseSpan.toDouble())).toFloat() * 1.45f).coerceIn(-80f, 80f)

        if (uprightDeg == null) return flatDeg
        if (refMag >= 2.2f) return uprightDeg

        // Smooth blend across |curGz| in [6.5..8.5] so tilting never causes a sudden snap
        val absGz = abs(curGz)
        val flatWeight = ((absGz - 6.5f) / 2.0f).coerceIn(0.0f, 1.0f)
        return uprightDeg * (1.0f - flatWeight) + flatDeg * flatWeight
    }
}

/**
 * Tracks continuous multi-turn twist angles across +-180 deg boundaries without clamping internal state
 * until output mapping. Ensures large parking rotations always unwind cleanly back to 0.0 deg.
 */
class MultiTurnTwistUnwrapper(private val maxInternalAbsDeg: Float = 1080.0f) {
    private var prevWrappedDeg: Float? = null
    var unwrappedDeg: Float = 0.0f
        private set

    fun reset(initialWrappedDeg: Float? = null, initialAccumDeg: Float = 0.0f) {
        prevWrappedDeg = initialWrappedDeg
        unwrappedDeg = initialAccumDeg.coerceIn(-maxInternalAbsDeg, maxInternalAbsDeg)
    }

    fun update(wrappedDeg: Float): Float {
        val prev = prevWrappedDeg
        if (prev == null) {
            prevWrappedDeg = wrappedDeg
            return unwrappedDeg
        }
        val delta = QuaternionSteeringMath.wrapAngle180(wrappedDeg - prev)
        prevWrappedDeg = wrappedDeg
        unwrappedDeg = (unwrappedDeg + delta).coerceIn(-maxInternalAbsDeg, maxInternalAbsDeg)
        return unwrappedDeg
    }
}

/**
 * Tier-2 Quaternion Complementary Filter (for devices lacking healthy TYPE_GAME_ROTATION_VECTOR).
 * Integrates bias-corrected gyroscope angular velocity and nudges swing/horizon smoothly toward gravity
 * without ever perturbing calibrated steering twist or leaking chair yaw.
 */
class QuatComplementaryFilter {
    var orientation: Quat = Quat.IDENTITY
        private set

    fun initFromGravity(gx: Float, gy: Float, gz: Float) {
        val norm = sqrt(gx * gx + gy * gy + gz * gz)
        if (norm < 1.0f) {
            orientation = Quat.IDENTITY
            return
        }
        // Shortest-arc quaternion mapping device vector gHat -> world Up (0, 0, 1), then invert to get world_from_device.
        val ux = gx / norm
        val uy = gy / norm
        val uz = gz / norm
        val dot = uz.coerceIn(-1f, 1f)
        val qDevFromWorldUp = if (dot < -0.9999f) {
            Quat(1f, 0f, 0f, 0f)
        } else {
            // cross((0,0,1), u) = (-uy, ux, 0)
            Quat(-uy, ux, 0f, 1f + dot).normalized()
        }
        orientation = qDevFromWorldUp.inv().normalized()
    }

    fun integrateGyro(wxRad: Float, wyRad: Float, wzRad: Float, dtSec: Float): Quat {
        val mag = sqrt(wxRad * wxRad + wyRad * wyRad + wzRad * wzRad)
        if (mag > 1e-6f && dtSec > 0f) {
            val dq = Quat.fromAxisAngle(wxRad / mag, wyRad / mag, wzRad / mag, mag * dtSec)
            orientation = orientation.mul(dq).normalized()
        }
        return orientation
    }

    fun applyGravityCorrection(gx: Float, gy: Float, gz: Float, gain: Float) {
        val norm = sqrt(gx * gx + gy * gy + gz * gz)
        if (norm < 1.0f || gain <= 0f) return
        val mx = gx / norm
        val my = gy / norm
        val mz = gz / norm

        val (ex, ey, ez) = orientation.worldUpInDevice()
        // Rotation axis aligning expectedUp (e) -> measuredUp (m) in device frame: c = e x m
        val cx = ey * mz - ez * my
        val cy = ez * mx - ex * mz
        val cz = ex * my - ey * mx
        val sinA = sqrt(cx * cx + cy * cy + cz * cz)
        val cosA = (ex * mx + ey * my + ez * mz).coerceIn(-1f, 1f)
        if (sinA > 1e-4f) {
            val angle = atan2(sinA, cosA) * gain.coerceIn(0f, 0.25f)
            // Inverse tilt correction rotates orientation frame to align worldUpInDevice with m
            val corr = Quat.fromAxisAngle(-cx / sinA, -cy / sinA, -cz / sinA, angle)
            orientation = orientation.mul(corr).normalized()
        }
    }

    fun reset() {
        orientation = Quat.IDENTITY
    }
}

/**
 * Tracks 3-axis gyroscope bias (rad/s) strictly when stationary (low gyro variance + ~1g accel),
 * eliminating slow yaw drift on warm or budget sensors without corrupting active steering curves.
 */
class StationaryGyroBiasTracker(
    initialBiasX: Float = 0f,
    initialBiasY: Float = 0f,
    initialBiasZ: Float = 0f
) {
    var biasX: Float = initialBiasX
        private set
    var biasY: Float = initialBiasY
        private set
    var biasZ: Float = initialBiasZ
        private set

    private var stillDurationSec: Float = 0f

    fun setBias(bx: Float, by: Float, bz: Float) {
        biasX = bx.coerceIn(-0.08f, 0.08f)
        biasY = by.coerceIn(-0.08f, 0.08f)
        biasZ = bz.coerceIn(-0.08f, 0.08f)
        stillDurationSec = 0f
    }

    /**
     * Updates bias estimate if the phone has remained genuinely still for >= 1.2 s.
     * Returns true if bias was updated.
     */
    fun update(wx: Float, wy: Float, wz: Float, accelErrorMps2: Float, dtSec: Float, gainScale: Float = 1.0f): Boolean {
        val dx = wx - biasX
        val dy = wy - biasY
        val dz = wz - biasZ
        val residualMag = sqrt(dx * dx + dy * dy + dz * dz)
        // 0.025 rad/s ~ 1.4 deg/s raw spread threshold
        val isStill = residualMag < 0.025f && accelErrorMps2 < 0.35f &&
            abs(wx) < 0.09f && abs(wy) < 0.09f && abs(wz) < 0.09f

        if (!isStill) {
            stillDurationSec = 0f
            return false
        }
        stillDurationSec += dtSec
        val requiredStillSec = (1.2f / gainScale.coerceIn(0.4f, 2.0f)).coerceIn(0.6f, 2.5f)
        if (stillDurationSec < requiredStillSec) return false

        val alpha = (dtSec * 1.2f * gainScale.coerceIn(0.4f, 2.0f)).coerceIn(0.002f, 0.09f)
        biasX += alpha * dx
        biasY += alpha * dy
        biasZ += alpha * dz
        return true
    }

    val biasZDegPerSec: Float
        get() = Math.toDegrees(biasZ.toDouble()).toFloat()
}
