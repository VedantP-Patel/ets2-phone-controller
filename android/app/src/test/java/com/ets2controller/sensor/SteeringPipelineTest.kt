package com.ets2controller.sensor

import com.ets2controller.config.ControllerSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SteeringPipelineTest {

    @Test
    fun oneEuroFilterSmoothsStaticJitterAndTracksFastTurns() {
        val filter = OneEuroFilter(freq = 100f, mincutoff = 0.4f, beta = 0.06f)
        // Small tremor around 0 deg should stay attenuated
        var out = 0f
        for (i in 1..20) {
            val tremor = if (i % 2 == 0) 0.3f else -0.3f
            out = filter.filter(tremor, i * 0.01)
        }
        assertTrue("Static tremor should remain well damped: $out", kotlin.math.abs(out) < 0.25f)

        // Rapid turn to 35 deg should track responsively
        for (i in 21..45) {
            out = filter.filter(35.0f, i * 0.01)
        }
        assertTrue("Fast turn should converge toward target: $out", out > 30.0f)
    }

    @Test
    fun steeringMathAppliesSingleSpeedAttenuationAndSpeedSensitiveDeadzone() {
        val settings = ControllerSettings(
            steeringDeadzoneDeg = 2.0f,
            steeringCurvePower = 1.0f,
            speedSensitivity = 0.4f,
            speedSensitiveDeadzone = true,
            centerSnapAssistance = false
        )

        // At 0 km/h, effective deadzone is 0.45 * 2.0 = 0.9 deg, so 1.2 deg produces output
        val lowSpeedSmallAngle = SteeringMath.shapeAngle(1.2f, 45f, 0f, settings, coachSmoothMode = false)
        assertTrue("Low-speed small angle should pass reduced deadzone", lowSpeedSmallAngle > 0f)

        // At 120 km/h, effective deadzone is 2.0 deg, so 1.2 deg is suppressed
        val highSpeedSmallAngle = SteeringMath.shapeAngle(1.2f, 45f, 120f, settings, coachSmoothMode = false)
        assertEquals(0f, highSpeedSmallAngle, 1e-5f)

        // Full lock at 120 km/h uses single speedScale = 1 - 0.4 * 0.45 = 0.82
        val fullLockHighSpeed = SteeringMath.shapeAngle(45f, 45f, 120f, settings, coachSmoothMode = false)
        assertEquals(0.82f, fullLockHighSpeed, 1e-3f)
    }

    @Test
    fun parkingOverRotationUnwrapsAndReturnsToZeroWithoutClampDrift() {
        val unwrapper = MultiTurnTwistUnwrapper(maxInternalAbsDeg = 1080f)
        unwrapper.reset(0f, 0f)
        // Rotate clockwise right up to +135 deg while parking (well past 45 deg lock limit)
        var angle = 0f
        for (step in 15..135 step 15) {
            angle = unwrapper.update(QuaternionSteeringMath.wrapAngle180(step.toFloat()))
        }
        assertEquals(135f, angle, 0.05f)
        // Unwind back to 0 deg
        for (step in 120 downTo 0 step 15) {
            angle = unwrapper.update(QuaternionSteeringMath.wrapAngle180(step.toFloat()))
        }
        assertEquals(0f, angle, 0.05f)

        // Multi-turn 1:1 lock crossing +-180 deg and +-360 deg up to +450 deg and back
        unwrapper.reset(0f, 0f)
        for (step in 30..450 step 30) {
            angle = unwrapper.update(QuaternionSteeringMath.wrapAngle180(step.toFloat()))
        }
        assertEquals(450f, angle, 0.05f)
        for (step in 420 downTo 0 step 30) {
            angle = unwrapper.update(QuaternionSteeringMath.wrapAngle180(step.toFloat()))
        }
        assertEquals(0f, angle, 0.05f)
    }

    @Test
    fun posturePitchAndSlouchProduceZeroTwistCrossTalkAcrossHoldingStyles() {
        // Test across Flat (0 deg), Lap Angled (45 deg), and Upright (85 deg) holding bases
        listOf(0f, 45f, 85f).forEach { basePitchDeg ->
            val qRef = Quat.fromAxisAngle(1f, 0f, 0f, Math.toRadians(basePitchDeg.toDouble()).toFloat())
            // User pitches wrist +35 deg while rolling wheel +32 deg clockwise (around -Z)
            val qPitch = Quat.fromAxisAngle(1f, 0f, 0f, Math.toRadians(35.0).toFloat())
            val qRollRight32 = Quat.fromAxisAngle(0f, 0f, 1f, Math.toRadians(-32.0).toFloat())
            val qCurr = qRef.mul(qPitch).mul(qRollRight32)
            val twist = QuaternionSteeringMath.relativeClockwiseTwistDeg(qRef, qCurr)
            assertEquals("Pitch cross-talk check at base=$basePitchDeg", 32.0f, twist, 0.2f)
        }
    }

    @Test
    fun gravityOnlyFallbackAndStationaryBiasTrackerWorkCleanly() {
        // Stationary bias tracker converges only during calm frames, never during turns
        val tracker = StationaryGyroBiasTracker()
        val trueBiasZ = 0.015f
        for (i in 1..20) {
            // Fast turn should never update bias
            tracker.update(0.0f, 0.0f, 0.45f, 0.1f, 0.02f)
        }
        assertEquals(0f, tracker.biasZ, 1e-5f)

        for (i in 1..150) {
            // Calm stationary reading for 3.0s at 50Hz
            tracker.update(0.0f, 0.0f, trueBiasZ, 0.05f, 0.02f)
        }
        assertTrue("Stationary bias should converge toward trueBiasZ", tracker.biasZ > 0.010f)

        // Tier-3 3D gravity vector projection handles Landscape +90 deg right turn cleanly
        val deg = QuaternionSteeringMath.computeGravityOnlyAngleDeg(9.81f, 0f, 0f, 9.81f)!!
        assertEquals(90.0f, deg, 0.1f)
    }

    @Test
    fun gainScaleControlsStationaryBiasConvergenceRate() {
        val slow = StationaryGyroBiasTracker()
        val fast = StationaryGyroBiasTracker()
        repeat(80) {
            slow.update(0.0f, 0.0f, 0.02f, 0.05f, 0.02f, gainScale = 0.5f)
            fast.update(0.0f, 0.0f, 0.02f, 0.05f, 0.02f, gainScale = 2.0f)
        }
        assertTrue("Higher gainScale should converge faster (${fast.biasZ} vs ${slow.biasZ})", fast.biasZ > slow.biasZ * 1.5f)
    }

    @Test
    fun accelOnlySteeringWorksBothFlatAndUprightWithoutFlatDeadlock() {
        // Flat resting ref -> tilting right edge down (+Y increases) steers right (> 0 deg) instead of returning null
        val flatSteerRight = QuaternionSteeringMath.computeAccelOnlySteeringDeg(
            refGx = 0.05f, refGy = 0.02f, refGz = 9.81f,
            curGx = 0.05f, curGy = 3.2f, curGz = 9.27f,
            reverseLandscape = false
        )
        assertTrue("Flat accel roll right should yield positive steering, got $flatSteerRight", flatSteerRight > 15.0f)

        // Calibrated flat, lifted upright & turned right -> auto-anchors to upright ref (-X) and steers right
        val liftedSteer = QuaternionSteeringMath.computeAccelOnlySteeringDeg(
            refGx = 0f, refGy = 0f, refGz = 9.81f,
            curGx = -6.9f, curGy = -6.9f, curGz = 0f,
            reverseLandscape = false
        )
        assertEquals(45.0f, liftedSteer, 2.0f)
    }

    @Test
    fun incrementalTwistHandlesLargePitchAndMultiTurnWithoutSingularitySnap() {
        var q = Quat.IDENTITY
        var total = 0f
        // Turn right 270 deg in 5 deg steps while simultaneously pitching +/-80 deg
        for (i in 1..54) {
            val dYaw = Quat.fromAxisAngle(0f, 0f, -1f, Math.toRadians(5.0).toFloat())
            val dPitch = Quat.fromAxisAngle(1f, 0f, 0f, Math.toRadians(if (i <= 27) 3.0 else -3.0).toFloat())
            val next = q.mul(dYaw).mul(dPitch).normalized()
            total += QuaternionSteeringMath.incrementalClockwiseTwistDeg(q, next)
            q = next
        }
        assertEquals(270.0f, total, 1.5f)
    }
}
