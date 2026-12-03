package com.ets2controller.sensor

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.ets2controller.config.ControllerSettings
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sign
import kotlin.math.sqrt

object SteeringMath {
    /**
     * Maps a filtered steering angle (degrees) to normalized [-1, 1] output using
     * a single consolidated speed-sensitivity and deadzone model.
     */
    fun shapeAngle(
        totalAngleDeg: Float,
        halfLockDeg: Float,
        speedKmh: Float,
        settings: ControllerSettings,
        coachSmoothMode: Boolean
    ): Float {
        val baseDz = settings.steeringDeadzoneDeg.coerceIn(0.0f, 10.0f)
        val absSpeed = abs(speedKmh)
        val effectiveDz = if (settings.speedSensitiveDeadzone) {
            val speedRatio = (absSpeed / 60.0f).coerceIn(0.0f, 1.0f)
            baseDz * (0.45f + 0.55f * speedRatio)
        } else {
            baseDz
        }

        val absAngle = abs(totalAngleDeg)
        if (absAngle <= effectiveDz) return 0.0f

        val rawNorm = ((absAngle - effectiveDz) / (halfLockDeg - effectiveDz).coerceAtLeast(1.0f)).coerceIn(0.0f, 1.0f)
        val normalized = if (settings.centerSnapAssistance && absAngle < effectiveDz + 2.5f) {
            val pocket = ((absAngle - effectiveDz) / 2.5f).coerceIn(0.0f, 1.0f)
            rawNorm * (pocket * pocket * (3.0f - 2.0f * pocket))
        } else {
            rawNorm
        }

        val speedFactor = (absSpeed / 120.0f).coerceIn(0.0f, 1.0f)
        val speedScale = 1.0f - settings.speedSensitivity.coerceIn(0.0f, 1.0f) * 0.45f * speedFactor

        val shaped = if (settings.wheelMode1to1 || coachSmoothMode) {
            val cubicWeight = if (coachSmoothMode) 0.30f else (0.15f + (absSpeed / 110.0f).coerceIn(0.0f, 0.15f))
            (1.0f - cubicWeight) * normalized + cubicWeight * (normalized * normalized * normalized)
        } else {
            val curve = settings.steeringCurvePower.coerceIn(1.0f, 2.5f)
            normalized.pow(curve)
        }

        return (sign(totalAngleDeg) * shaped * speedScale).coerceIn(-1.0f, 1.0f)
    }
}

class SteeringManager(context: Context) : SensorEventListener {
    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager

    private var sensorThread: HandlerThread? = null
    private var sensorHandler: Handler? = null

    private val gyroSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private val uncalibGyroSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE_UNCALIBRATED)
    private val hasHardwareGyro: Boolean = gyroSensor != null &&
        !gyroSensor.name.contains("Virtual", ignoreCase = true) &&
        !gyroSensor.name.contains("Fake", ignoreCase = true) &&
        !gyroSensor.name.contains("Simulated", ignoreCase = true)

    private val rotationSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
    private val gravitySensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_GRAVITY)
    private val accelSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private val hasDedicatedGravity: Boolean = gravitySensor != null

    @Volatile private var gameRotHealthy: Boolean = (rotationSensor != null && hasHardwareGyro)
    private var gameRotSpikeCount: Int = 0
    private var prevGameQuat: Quat? = null
    private var latestGameQuat: Quat? = null
    private var latestGameTimestampNs: Long = 0L

    private val compFilter = QuatComplementaryFilter()
    private var compFilterInitialized: Boolean = false
    private val biasTracker = StationaryGyroBiasTracker()

    private val filteredGravity = FloatArray(3) { if (it == 0) 9.81f else 0f }
    private val refGravity = FloatArray(3) { if (it == 0) 9.81f else 0f }
    private var hasGravitySample: Boolean = false
    private var lastAccelTimestampNs: Long = 0L
    private var lastLinearAccelError: Float = 0f

    private var prevActiveQuat: Quat? = null
    private var isCalibrated: Boolean = false
    private val accelUnwrapper = MultiTurnTwistUnwrapper(maxInternalAbsDeg = 1080f)
    private var angleBaseOffsetDeg: Float = 0f
    private var unclampedAngleDeg: Float = 0f

    private var lastGyroTimestampNs: Long = 0L
    private var latestGyroMagDegPerSec: Float = 0f
    private var latestOmegaZDegPerSec: Float = 0f
    private var seededVendorBias: Boolean = false

    // Manual stationary bias sampling state
    private var samplingBias: Boolean = false
    private var biasSampleEndNs: Long = 0L
    private var biasSumX = 0.0
    private var biasSumY = 0.0
    private var biasSumZ = 0.0
    private var biasSampleCount = 0

    private var anchoredAngleDeg: Float = 0f
    private val filter = OneEuroFilter(120f, 1.3f, 0.06f, 2.5f)

    @Volatile var normalizedSteering: Float = 0.0f
        private set

    @Volatile var rawAngleDeg: Float = 0.0f
        private set

    @Volatile var physicalAngleDeg: Float = 0.0f
        private set

    var sensorTierLabel by mutableStateOf(
        when {
            hasHardwareGyro && rotationSensor != null -> "GAME ROT + GYRO"
            hasHardwareGyro -> "GYRO + ACCEL QUAT"
            else -> "ACCEL ONLY (NO GYRO)"
        }
    )
        private set

    @Volatile var postureLabel: String = "UPRIGHT"
        private set

    var isClutchEngaged by mutableStateOf(false)
        private set

    @Volatile var estimatedBiasDegPerSec: Float = 0f
        private set

    var isBiasSampling by mutableStateOf(false)
        private set

    val sensorModeLabel: String
        get() = when {
            gameRotHealthy && hasHardwareGyro -> "ROT+GYRO"
            hasHardwareGyro -> "GYRO+Q"
            else -> "ACCEL"
        }

    @Volatile var currentSpeedKmh: Float = 0.0f
    @Volatile var isLeftBlinkerActive: Boolean = false
    @Volatile var isRightBlinkerActive: Boolean = false
    @Volatile var isHapticVibrating: Boolean = false
    @Volatile var coachSmoothMode: Boolean = false

    var onAutoCancelBlinker: ((isLeft: Boolean) -> Unit)? = null
    var onMicroHapticFeedback: (() -> Unit)? = null
    var onCenterCrossHaptic: (() -> Unit)? = null
    var onBiasCalibrated: ((bx: Float, by: Float, bz: Float) -> Unit)? = null

    private var leftBlinkerArmed = false
    private var rightBlinkerArmed = false
    private var lastHapticNotch = 0
    private var centerArmed = false

    var settings: ControllerSettings = ControllerSettings()
        set(value) {
            field = value
            filter.updateParameters(
                value.filterMinCutoff.coerceIn(0.4f, 2.5f),
                value.filterBeta.coerceIn(0.02f, 0.25f)
            )
            if (!seededVendorBias && (value.gyroBiasX != 0f || value.gyroBiasY != 0f || value.gyroBiasZ != 0f)) {
                biasTracker.setBias(value.gyroBiasX, value.gyroBiasY, value.gyroBiasZ)
                estimatedBiasDegPerSec = biasTracker.biasZDegPerSec
            }
        }

    fun start() {
        if (sensorThread != null) return
        val thread = HandlerThread("SteeringSensorThread", Process.THREAD_PRIORITY_URGENT_DISPLAY).apply { start() }
        sensorThread = thread
        val handler = Handler(thread.looper)
        sensorHandler = handler

        if (hasHardwareGyro) {
            rotationSensor?.let { registerSafe(it, handler) }
            gyroSensor?.let { registerSafe(it, handler) }
            uncalibGyroSensor?.let { registerSafe(it, handler) }
            gravitySensor?.let { registerSafe(it, handler) }
            if (!hasDedicatedGravity) {
                accelSensor?.let { registerSafe(it, handler) }
            }
        } else {
            // Gyro-less devices use hardware accelerometer directly (~100 Hz) to avoid AOSP virtual fusion stall.
            (accelSensor ?: gravitySensor)?.let { registerSafe(it, handler) }
        }
        updateTierLabel()
    }

    private fun registerSafe(sensor: Sensor, handler: Handler) {
        try {
            // 10_000 us (100 Hz) matches 100 Hz uplink & prevents 500 Hz HAL overload on budget accel chips.
            sensorManager.registerListener(this, sensor, 10_000, 0, handler)
        } catch (_: SecurityException) {
            sensorManager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME, handler)
        }
    }

    fun stop() {
        sensorManager.unregisterListener(this)
        sensorThread?.quitSafely()
        sensorThread = null
        sensorHandler = null
        filter.reset()
    }

    private fun updateTierLabel() {
        sensorTierLabel = when {
            gameRotHealthy && hasHardwareGyro -> "GAME ROT + GYRO"
            hasHardwareGyro -> "GYRO + ACCEL QUAT"
            else -> "ACCEL ONLY (NO GYRO)"
        }
    }

    private fun activeQuaternion(): Quat? = when {
        gameRotHealthy && latestGameQuat != null -> latestGameQuat
        hasHardwareGyro && compFilterInitialized -> compFilter.orientation
        else -> null
    }

    /**
     * Instant zero recalibration (< 1 ms): locks current posture (flat, 45 deg lap, or upright) as 0.0 deg.
     */
    fun calibrateCenter() {
        prevActiveQuat = activeQuaternion()
        if (hasGravitySample) {
            refGravity[0] = filteredGravity[0]
            refGravity[1] = filteredGravity[1]
            refGravity[2] = filteredGravity[2]
        }
        angleBaseOffsetDeg = 0f
        unclampedAngleDeg = 0f
        anchoredAngleDeg = 0f
        accelUnwrapper.reset(0f, 0f)
        rawAngleDeg = 0f
        physicalAngleDeg = 0f
        normalizedSteering = 0f
        leftBlinkerArmed = false
        rightBlinkerArmed = false
        lastHapticNotch = 0
        centerArmed = false
        isClutchEngaged = false
        isCalibrated = true
        filter.reset()
    }

    /**
     * Regrip Clutch: while engaged, freezes the steering output at the current angle so drivers can
     * comfortably reposition hands on long highways or unwind after tight parking turns.
     * Releasing re-anchors the new posture seamlessly with zero jump.
     */
    fun setRegripClutch(engaged: Boolean) {
        if (engaged == isClutchEngaged) return
        if (engaged) {
            isClutchEngaged = true
        } else {
            prevActiveQuat = activeQuaternion()
            if (hasGravitySample) {
                refGravity[0] = filteredGravity[0]
                refGravity[1] = filteredGravity[1]
                refGravity[2] = filteredGravity[2]
            }
            angleBaseOffsetDeg = unclampedAngleDeg
            accelUnwrapper.reset(0f, 0f)
            isClutchEngaged = false
        }
    }

    /**
     * Explicitly measures stationary gyro bias for 1.2 s (hold phone flat/still) and saves it.
     */
    fun startStationaryBiasCalibration() {
        samplingBias = true
        isBiasSampling = true
        biasSampleEndNs = System.nanoTime() + 1_200_000_000L
        biasSumX = 0.0
        biasSumY = 0.0
        biasSumZ = 0.0
        biasSampleCount = 0
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (event == null) return

        when (event.sensor.type) {
            Sensor.TYPE_GYROSCOPE_UNCALIBRATED -> {
                if (!seededVendorBias && event.values.size >= 6) {
                    seededVendorBias = true
                    biasTracker.setBias(event.values[3], event.values[4], event.values[5])
                    estimatedBiasDegPerSec = biasTracker.biasZDegPerSec
                }
            }

            Sensor.TYPE_ACCELEROMETER -> {
                val ax = event.values[0]
                val ay = event.values[1]
                val az = event.values[2]
                val totalMag = sqrt(ax * ax + ay * ay + az * az)
                lastLinearAccelError = abs(totalMag - 9.81f)

                if (!hasHardwareGyro || (!gameRotHealthy && !hasDedicatedGravity)) {
                    updateGravityVector(ax, ay, az, isCleanGravity = false, timestampNs = event.timestamp)
                }
            }

            Sensor.TYPE_GRAVITY -> {
                if (!gameRotHealthy || !hasHardwareGyro) {
                    updateGravityVector(event.values[0], event.values[1], event.values[2], isCleanGravity = true, timestampNs = event.timestamp)
                }
            }

            Sensor.TYPE_GAME_ROTATION_VECTOR -> {
                if (!hasHardwareGyro) return
                val qCurr = Quat.fromRotationVector(event.values)
                val nowNs = event.timestamp
                val dt = if (latestGameTimestampNs > 0L) (nowNs - latestGameTimestampNs) * 1e-9f else 0.02f
                latestGameTimestampNs = nowNs

                val prev = prevGameQuat
                if (prev != null && dt in 0.0001f..0.06f) {
                    val jumpDeg = QuaternionSteeringMath.angularDistanceDeg(prev, qCurr)
                    if (jumpDeg > 35.0f && latestGyroMagDegPerSec < 80.0f) {
                        gameRotSpikeCount++
                        if (gameRotSpikeCount >= 5 && gameRotHealthy) {
                            gameRotHealthy = false
                            prevActiveQuat = if (compFilterInitialized) compFilter.orientation else null
                            updateTierLabel()
                        }
                        return
                    }
                }
                gameRotSpikeCount = 0
                prevGameQuat = qCurr
                latestGameQuat = qCurr

                val (ux, uy, uz) = qCurr.worldUpInDevice()
                filteredGravity[0] = ux * 9.81f
                filteredGravity[1] = uy * 9.81f
                filteredGravity[2] = uz * 9.81f
                hasGravitySample = true
                postureLabel = QuaternionSteeringMath.classifyPosture(ux, uy, uz)

                if (!isCalibrated) {
                    calibrateCenter()
                    return
                }

                if (gameRotHealthy) {
                    if (isClutchEngaged) return
                    val prevQ = prevActiveQuat
                    if (prevQ == null) {
                        prevActiveQuat = qCurr
                        return
                    }
                    val dTheta = QuaternionSteeringMath.incrementalClockwiseTwistDeg(prevQ, qCurr)
                    prevActiveQuat = qCurr
                    if (abs(dTheta) > 25.0f && latestGyroMagDegPerSec < 120.0f) return
                    unclampedAngleDeg = (unclampedAngleDeg + dTheta).coerceIn(-1080f, 1080f)
                    processFinalSteeringAngle(unclampedAngleDeg, nowNs)
                }
            }

            Sensor.TYPE_GYROSCOPE -> {
                if (!hasHardwareGyro) return
                val nowNs = event.timestamp
                val dt = if (lastGyroTimestampNs > 0L) {
                    ((nowNs - lastGyroTimestampNs) * 1e-9f).coerceIn(0.0005f, 0.05f)
                } else 0.008f
                lastGyroTimestampNs = nowNs

                val wx = event.values[0]
                val wy = event.values[1]
                val wz = event.values[2]
                latestGyroMagDegPerSec = Math.toDegrees(sqrt((wx * wx + wy * wy + wz * wz).toDouble())).toFloat()

                if (samplingBias) {
                    biasSumX += wx
                    biasSumY += wy
                    biasSumZ += wz
                    biasSampleCount++
                    if (System.nanoTime() >= biasSampleEndNs && biasSampleCount > 0) {
                        val bx = (biasSumX / biasSampleCount).toFloat()
                        val by = (biasSumY / biasSampleCount).toFloat()
                        val bz = (biasSumZ / biasSampleCount).toFloat()
                        biasTracker.setBias(bx, by, bz)
                        estimatedBiasDegPerSec = biasTracker.biasZDegPerSec
                        samplingBias = false
                        isBiasSampling = false
                        onBiasCalibrated?.invoke(bx, by, bz)
                    }
                } else if (biasTracker.update(
                        wx, wy, wz, lastLinearAccelError, dt,
                        gainScale = settings.autoZeroRecenterSensitivity
                    )
                ) {
                    estimatedBiasDegPerSec = biasTracker.biasZDegPerSec
                }

                val cx = wx - biasTracker.biasX
                val cy = wy - biasTracker.biasY
                val cz = wz - biasTracker.biasZ
                latestOmegaZDegPerSec = Math.toDegrees((-cz).toDouble()).toFloat()

                if (!compFilterInitialized && hasGravitySample) {
                    compFilter.initFromGravity(filteredGravity[0], filteredGravity[1], filteredGravity[2])
                    compFilterInitialized = true
                    if (!gameRotHealthy && !isCalibrated) calibrateCenter()
                }
                if (compFilterInitialized) {
                    compFilter.integrateGyro(cx, cy, cz, dt)
                    if (!gameRotHealthy) {
                        if (!isCalibrated) {
                            calibrateCenter()
                            return
                        }
                        val (ux, uy, uz) = compFilter.orientation.worldUpInDevice()
                        postureLabel = QuaternionSteeringMath.classifyPosture(ux, uy, uz)
                        if (isClutchEngaged) return
                        val prevQ = prevActiveQuat
                        if (prevQ == null) {
                            prevActiveQuat = compFilter.orientation
                            return
                        }
                        val dTheta = QuaternionSteeringMath.incrementalClockwiseTwistDeg(prevQ, compFilter.orientation)
                        prevActiveQuat = compFilter.orientation
                        if (abs(dTheta) <= 25.0f || latestGyroMagDegPerSec >= 120.0f) {
                            unclampedAngleDeg = (unclampedAngleDeg + dTheta).coerceIn(-1080f, 1080f)
                        }
                        processFinalSteeringAngle(unclampedAngleDeg, nowNs)
                    }
                }
            }
        }
    }

    private fun updateGravityVector(gxIn: Float, gyIn: Float, gzIn: Float, isCleanGravity: Boolean, timestampNs: Long) {
        if (!hasGravitySample) {
            filteredGravity[0] = gxIn
            filteredGravity[1] = gyIn
            filteredGravity[2] = gzIn
            hasGravitySample = true
        } else if (isCleanGravity) {
            filteredGravity[0] = gxIn
            filteredGravity[1] = gyIn
            filteredGravity[2] = gzIn
        } else {
            val dt = if (lastAccelTimestampNs > 0L) {
                ((timestampNs - lastAccelTimestampNs) * 1e-9f).coerceIn(0.002f, 0.05f)
            } else 0.015f
            val whipGate = (1.0f - (lastLinearAccelError / 3.5f)).coerceIn(0.05f, 1.0f)
            val tau = if (isHapticVibrating) 0.45f else (0.045f / whipGate)
            val alpha = (1.0f - exp((-dt / tau).toDouble()).toFloat()).coerceIn(0.01f, 0.45f)
            filteredGravity[0] += alpha * (gxIn - filteredGravity[0])
            filteredGravity[1] += alpha * (gyIn - filteredGravity[1])
            filteredGravity[2] += alpha * (gzIn - filteredGravity[2])
        }
        lastAccelTimestampNs = timestampNs

        val gx = filteredGravity[0]
        val gy = filteredGravity[1]
        val gz = filteredGravity[2]
        postureLabel = QuaternionSteeringMath.classifyPosture(gx, gy, gz)

        if (settings.gravityAnchorEnabled && hasHardwareGyro && compFilterInitialized && !isHapticVibrating && lastLinearAccelError < 1.0f) {
            val gain = if (gameRotHealthy) 0.008f else 0.022f
            compFilter.applyGravityCorrection(gx, gy, gz, gain)
        }

        if (!hasHardwareGyro) {
            if (!isCalibrated) {
                calibrateCenter()
                return
            }
            if (isClutchEngaged) return
            val refXyMag = sqrt(refGravity[0] * refGravity[0] + refGravity[1] * refGravity[1])
            // If user first calibrated flat on desk and later picks phone up centered & upright, seamlessly anchor XY ref.
            if (refXyMag < 2.2f && abs(gx) >= 5.5f && abs(gy) < 3.5f) {
                refGravity[0] = gx
                refGravity[1] = gy
                refGravity[2] = gz
                accelUnwrapper.reset(0f, unclampedAngleDeg)
            }
            val relDeg = QuaternionSteeringMath.computeAccelOnlySteeringDeg(
                refGx = refGravity[0],
                refGy = refGravity[1],
                refGz = refGravity[2],
                curGx = gx,
                curGy = gy,
                curGz = gz,
                reverseLandscape = (settings.orientationMode == "REVERSE")
            )
            unclampedAngleDeg = angleBaseOffsetDeg + accelUnwrapper.update(relDeg)
            processFinalSteeringAngle(unclampedAngleDeg, timestampNs)
        }
    }

    private fun processFinalSteeringAngle(unclampedInputDeg: Float, timestampNs: Long) {
        val baseHalfLockDeg = if (settings.wheelMode1to1) {
            (settings.wheelDegreesRange / 2.0f).coerceAtLeast(30.0f)
        } else {
            settings.steeringMaxAngleDeg.coerceAtLeast(15.0f)
        }

        val cityBlend = ((50.0f - abs(currentSpeedKmh)) / 25.0f).coerceIn(0.0f, 1.0f)
        val halfLockDeg = baseHalfLockDeg * (1.0f - 0.22f * cityBlend)

        physicalAngleDeg = if (settings.invertSteering) -unclampedInputDeg else unclampedInputDeg

        // Caster self-center assist: only active when user raises casterSpringStrength > 0% and truck rolls forward.
        val caster = settings.casterSpringStrength.coerceIn(0f, 1f)
        if (caster > 0.01f && currentSpeedKmh > 12f && abs(latestOmegaZDegPerSec) < 28f && abs(unclampedInputDeg) > 1.5f) {
            val speedNorm = (currentSpeedKmh / 80f).coerceIn(0.15f, 1f)
            val pullDeg = (unclampedInputDeg * caster * speedNorm * 0.012f).coerceIn(-0.45f, 0.45f)
            unclampedAngleDeg -= pullDeg
            angleBaseOffsetDeg -= pullDeg
        }

        // Clamp ONLY the output mapped to the simulator wheel, NEVER the internal tracked angle!
        val clampedTarget = unclampedInputDeg.coerceIn(-halfLockDeg, halfLockDeg)
        anchoredAngleDeg = clampedTarget

        val smoothedAngle = filter.filter(anchoredAngleDeg, timestampNs * 1e-9)
        val totalAngle = if (settings.invertSteering) -smoothedAngle else smoothedAngle
        rawAngleDeg = totalAngle

        normalizedSteering = SteeringMath.shapeAngle(
            totalAngleDeg = totalAngle,
            halfLockDeg = halfLockDeg,
            speedKmh = currentSpeedKmh,
            settings = settings,
            coachSmoothMode = coachSmoothMode
        )

        val absAngle = abs(totalAngle)

        if (settings.steeringHapticTension) {
            val currentNotch = (absAngle / 15.0f).toInt()
            if (currentNotch != lastHapticNotch) {
                lastHapticNotch = currentNotch
                if (currentNotch > 0) onMicroHapticFeedback?.invoke()
            }
            if (absAngle > 6.0f) {
                centerArmed = true
            } else if (centerArmed && absAngle < 1.5f) {
                centerArmed = false
                onCenterCrossHaptic?.invoke()
            }
        }

        evaluateAutoCancelBlinker(totalAngle)
    }

    /** Evaluates automatic turn-signal cancel in GYRO, PAD, and SLIDE modes uniformly. */
    fun updateTouchSteeringBlinkerCancel(touchNorm: Float) {
        val effNorm = if (settings.invertSteering) -touchNorm else touchNorm
        evaluateAutoCancelBlinker(effNorm * 45f)
    }

    private fun evaluateAutoCancelBlinker(totalAngle: Float) {
        if (!settings.autoCancelBlinkers) return
        if (isLeftBlinkerActive) {
            if (totalAngle < -18.0f) leftBlinkerArmed = true
            else if (leftBlinkerArmed && totalAngle > -4.0f) {
                leftBlinkerArmed = false
                onAutoCancelBlinker?.invoke(true)
            }
        } else leftBlinkerArmed = false

        if (isRightBlinkerActive) {
            if (totalAngle > 18.0f) rightBlinkerArmed = true
            else if (rightBlinkerArmed && totalAngle < 4.0f) {
                rightBlinkerArmed = false
                onAutoCancelBlinker?.invoke(false)
            }
        } else rightBlinkerArmed = false
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
}
