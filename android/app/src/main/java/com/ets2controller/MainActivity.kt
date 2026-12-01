package com.ets2controller

import android.content.pm.ActivityInfo
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.doOnLayout
import com.ets2controller.audio.CockpitAudioSynthesizer
import com.ets2controller.audio.RadioStreamPlayer
import com.ets2controller.config.ControllerSettings
import com.ets2controller.config.MAX_CONTROL_BIT
import com.ets2controller.config.SettingsRepository
import com.ets2controller.config.resolveCoachAutoDetect
import com.ets2controller.config.resolveIsElectricVehicle
import com.ets2controller.haptics.CockpitHapticEngine
import com.ets2controller.haptics.HapticCue
import com.ets2controller.network.RadioStation
import com.ets2controller.network.TrailPoint
import com.ets2controller.network.TripSchedule
import com.ets2controller.network.TruckTelemetryV2
import com.ets2controller.network.UdpCockpitClient
import com.ets2controller.sensor.SteeringManager
import com.ets2controller.ui.DesignCockpitScreen
import com.ets2controller.ui.isContinentalMetricLimit
import com.ets2controller.ui.isInUkMapArea
import com.ets2controller.ui.isUkImperialLimit
import com.ets2controller.ui.resolveSpeedDisplay
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs

class MainActivity : ComponentActivity() {
    private lateinit var steeringManager: SteeringManager
    private lateinit var settingsRepo: SettingsRepository
    private lateinit var hapticEngine: CockpitHapticEngine
    private val audioSynth = CockpitAudioSynthesizer()
    private var udpClient: UdpCockpitClient? = null

    // Touch steering (PAD / SLIDE). When non-null it replaces the gyro value sent to the PC.
    @Volatile private var touchSteer: Float? = null
    @Volatile private var liveSpeedKmh: Float = 0f
    @Volatile private var liveSpeedSens: Float = 0.4f
    @Volatile private var liveCoachMode: Boolean = false
    @Volatile private var livePowertrainMode: String = "AUTO"
    @Volatile private var liveInvertSteering: Boolean = false
    @Volatile private var liveBrakeWins: Boolean = true
    @Volatile private var liveVolumeKeyMode: String = "OFF"
    @Volatile private var liveSpeedUnitMode: String = "AUTO"
    @Volatile private var liveUkAreaLatched: Boolean = false
    @Volatile private var latestSchedSnapshot: TripSchedule = TripSchedule()
    private var volDownDidRegrip: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settingsRepo = SettingsRepository(this)
        val initialSettings = settingsRepo.loadSettings()
        applyOrientationMode(initialSettings.orientationMode)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }

        hapticEngine = CockpitHapticEngine(this).apply {
            settings = initialSettings
        }

        steeringManager = SteeringManager(this).apply {
            settings = initialSettings
            audioSynth.isEnabled = settings.soundEffectsEnabled
            onMicroHapticFeedback = { hapticEngine.play(HapticCue.STEER_NOTCH, 0.85f) }
            onCenterCrossHaptic = { hapticEngine.play(HapticCue.STEER_CENTER, 0.90f) }
            onAutoCancelBlinker = { isLeft -> udpClient?.triggerPulse(if (isLeft) 4 else 5, 65L) }
            onBiasCalibrated = { bx, by, bz ->
                val cur = settingsRepo.loadSettings()
                val updated = cur.copy(gyroBiasX = bx, gyroBiasY = by, gyroBiasZ = bz)
                settingsRepo.saveSettings(updated)
            }
        }

        setContent {
            val view = LocalView.current
            var settings by remember { mutableStateOf(steeringManager.settings) }
            SideEffect {
                val edgeGuardDp = settings.edgeGuardDp
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    view.doOnLayout {
                        val w = it.width
                        val h = it.height
                        val guardPx = ((edgeGuardDp + 36) * resources.displayMetrics.density).toInt()
                            .coerceIn((w * 0.14f).toInt(), (w * 0.30f).toInt())
                        it.systemGestureExclusionRects = listOf(
                            Rect(0, (h * 0.40f).toInt(), guardPx, h),
                            Rect(w - guardPx, (h * 0.40f).toInt(), w, h)
                        )
                    }
                }
            }

            MaterialTheme(colorScheme = darkColorScheme()) {
                LaunchedEffect(settings.orientationMode) {
                    applyOrientationMode(settings.orientationMode)
                }
                LaunchedEffect(settings.coachMode) {
                    liveCoachMode = settings.coachMode
                    udpClient?.coachSmoothMode = settings.coachMode
                }
                LaunchedEffect(settings.powertrainMode) {
                    livePowertrainMode = settings.powertrainMode
                }
                LaunchedEffect(settings) {
                    hapticEngine.settings = settings
                    liveInvertSteering = settings.invertSteering
                    liveBrakeWins = settings.brakeWins
                    liveVolumeKeyMode = settings.volumeKeyMode
                    liveSpeedUnitMode = settings.speedUnitMode
                    udpClient?.controlPort = settings.serverPort
                }
                val radioScope = rememberCoroutineScope()
                var isConnected by remember { mutableStateOf(false) }
                var connectedIp by remember { mutableStateOf("") }
                var packetsPerSec by remember { mutableIntStateOf(0) }
                var telemetry by remember { mutableStateOf(TruckTelemetryV2()) }
                var tripSchedule by remember { mutableStateOf(TripSchedule()) }
                var worldTrail by remember { mutableStateOf<List<TrailPoint>>(emptyList()) }

                var throttle by remember { mutableFloatStateOf(0f) }
                var brake by remember { mutableFloatStateOf(0f) }
                var clutch by remember { mutableFloatStateOf(0f) }
                var buttonMask by remember { mutableLongStateOf(0L) }

                var radioStations by remember { mutableStateOf<List<RadioStation>>(emptyList()) }
                var usePhoneStream by remember { mutableStateOf(settings.radioUsePhoneStream) }
                var streamPlaying by remember { mutableStateOf(false) }
                var streamBuffering by remember { mutableStateOf(false) }
                var streamStation by remember { mutableStateOf<RadioStation?>(null) }
                var streamNowPlaying by remember { mutableStateOf<String?>(null) }
                var streamError by remember { mutableStateOf<String?>(null) }
                var streamVolume by remember { mutableFloatStateOf(0.85f) }

                val streamPlayer = remember {
                    RadioStreamPlayer(this@MainActivity) { playing, buffering, st, nowPlaying, err ->
                        streamPlaying = playing
                        streamBuffering = buffering
                        if (st != null) streamStation = st
                        streamNowPlaying = nowPlaying
                        streamError = err
                    }
                }

                DisposableEffect(Unit) {
                    liveSpeedSens = steeringManager.settings.speedSensitivity
                    liveCoachMode = steeringManager.settings.coachMode
                    livePowertrainMode = steeringManager.settings.powertrainMode
                    liveInvertSteering = steeringManager.settings.invertSteering
                    liveBrakeWins = steeringManager.settings.brakeWins
                    liveVolumeKeyMode = steeringManager.settings.volumeKeyMode
                    liveSpeedUnitMode = steeringManager.settings.speedUnitMode
                    var prevGear = telemetry.gear
                    var prevPark = telemetry.isParkBrake
                    var prevMotorActive = telemetry.isTractionMotorActive
                    var prevCruiseActive = telemetry.isCruiseActive
                    var prevOverspeedAudio = false
                    var lastOverspeedPingMs = 0L
                    var prevLowWarnAudio = false
                    var lastWarnAudioMs = 0L
                    var prevShiftCueAudio = false
                    var hadFirstTelem = false
                    var prevBusDetected: Boolean? = null
                    var lastUiTelemMs = 0L
                    var lastUiTelem = telemetry
                    var latestTelem = telemetry
                    latestSchedSnapshot = tripSchedule
                    val client = UdpCockpitClient(
                        context = this@MainActivity,
                        onTelemetryUpdate = { telem ->
                            val schedSnap = latestSchedSnapshot
                            val isEvNow = resolveIsElectricVehicle(livePowertrainMode, telem, schedSnap)
                            if (isInUkMapArea(telem.worldX, telem.worldZ) || isUkImperialLimit(telem.speedLimitKmh)) {
                                liveUkAreaLatched = true
                            } else if (isContinentalMetricLimit(telem.speedLimitKmh) && !isInUkMapArea(telem.worldX, telem.worldZ)) {
                                liveUkAreaLatched = false
                            }
                            val spdNow = resolveSpeedDisplay(liveSpeedUnitMode, telem, liveUkAreaLatched)
                            val nowMs = SystemClock.elapsedRealtime()
                            val isManualBox = (telem.safetyFlags and (1 shl 5)) == 0
                            val shiftCueNow = !isEvNow && isManualBox && telem.maxRpm > 100f && (telem.engineRpm / telem.maxRpm) > 0.86f
                            val lowWarnNow = telem.isLowAir ||
                                (telem.airPressureBar < 4.5f && telem.isTractionMotorActive) ||
                                (isEvNow && telem.isScsLowEnergyWarn)

                            if (hadFirstTelem) {
                                if (!isEvNow && telem.gear != prevGear) audioSynth.playShifterThunk()
                                if (isEvNow && telem.isTractionMotorActive && !prevMotorActive) audioSynth.playEvReadyChime()
                                if (prevPark && !telem.isParkBrake) audioSynth.playAirBrakeHiss()
                                if (telem.isCruiseActive != prevCruiseActive) audioSynth.playCruiseTone(telem.isCruiseActive)
                                if (spdNow.overspeed && (!prevOverspeedAudio || (nowMs - lastOverspeedPingMs) >= 7000L)) {
                                    lastOverspeedPingMs = nowMs
                                    audioSynth.playOverspeedPing()
                                }
                                if (lowWarnNow && (!prevLowWarnAudio || (nowMs - lastWarnAudioMs) >= 8500L)) {
                                    lastWarnAudioMs = nowMs
                                    audioSynth.playWarningChirp()
                                }
                                if (shiftCueNow && !prevShiftCueAudio) audioSynth.playShiftPip()
                            }
                            hadFirstTelem = true
                            prevGear = telem.gear
                            prevPark = telem.isParkBrake
                            prevMotorActive = telem.isTractionMotorActive
                            prevCruiseActive = telem.isCruiseActive
                            prevOverspeedAudio = spdNow.overspeed
                            prevLowWarnAudio = lowWarnNow
                            prevShiftCueAudio = shiftCueNow
                            latestTelem = telem

                            steeringManager.currentSpeedKmh = telem.speedKmh
                            liveSpeedKmh = telem.speedKmh
                            steeringManager.isLeftBlinkerActive = telem.isLeftBlinker
                            steeringManager.isRightBlinkerActive = telem.isRightBlinker

                            val isBusDetected = schedSnap.isCoachSupportedByGame &&
                                (telem.busStageCount > 0 || (telem.passengerSatisfactionPct in 0..100))

                            val discreteChanged = telem.gear != lastUiTelem.gear ||
                                telem.dashboardFlags != lastUiTelem.dashboardFlags ||
                                telem.safetyFlags != lastUiTelem.safetyFlags ||
                                telem.evFlags != lastUiTelem.evFlags ||
                                telem.truckDamagePct != lastUiTelem.truckDamagePct ||
                                telem.busStageCurrent != lastUiTelem.busStageCurrent ||
                                telem.routeDistanceKm != lastUiTelem.routeDistanceKm ||
                                abs(telem.speedLimitKmh - lastUiTelem.speedLimitKmh) > 0.2f

                            if (discreteChanged || (nowMs - lastUiTelemMs) >= 33L) {
                                lastUiTelemMs = nowMs
                                lastUiTelem = telem
                                runOnUiThread {
                                    telemetry = telem
                                    val coachSupported = tripSchedule.isCoachSupportedByGame
                                    val (nextCoachMode, nextPrevBus) = if (!coachSupported && settings.autoDetectCoachMode) {
                                        prevBusDetected = false
                                        false to false
                                    } else {
                                        resolveCoachAutoDetect(
                                            prevBusDetected = prevBusDetected,
                                            currentBusDetected = isBusDetected,
                                            currentCoachMode = settings.coachMode,
                                            autoDetectEnabled = settings.autoDetectCoachMode
                                        )
                                    }
                                    prevBusDetected = nextPrevBus
                                    if (nextCoachMode != settings.coachMode) {
                                        val updated = settings.copy(coachMode = nextCoachMode)
                                        settings = updated
                                        liveCoachMode = nextCoachMode
                                        settingsRepo.saveSettings(updated)
                                    }
                                }
                            }
                        },
                        onHapticPulse = { large, small ->
                            val tSnapshot = latestTelem
                            val isEvSnapshot = resolveIsElectricVehicle(livePowertrainMode, tSnapshot, latestSchedSnapshot)
                            val isOverspeed = resolveSpeedDisplay(liveSpeedUnitMode, tSnapshot, liveUkAreaLatched).overspeed
                            val active = hapticEngine.onTelemetryFrame(
                                telem = tSnapshot,
                                rumbleLarge = large,
                                rumbleSmall = small,
                                isOverspeed = isOverspeed,
                                coachMode = liveCoachMode,
                                isEv = isEvSnapshot
                            )
                            steeringManager.isHapticVibrating = active || hapticEngine.isRecentlyVibrating()
                        },
                        onConnectionState = { conn, ip, pps ->
                            runOnUiThread {
                                isConnected = conn
                                connectedIp = ip
                                packetsPerSec = pps
                            }
                        },
                        onRadioStations = { list ->
                            runOnUiThread { radioStations = list }
                        },
                        onTripSchedule = { sched ->
                            latestSchedSnapshot = sched
                            runOnUiThread {
                                tripSchedule = sched
                                if (sched.isVersionCapsKnown && !sched.isCoachSupportedByGame &&
                                    settings.autoDetectCoachMode && settings.coachMode
                                ) {
                                    val updated = settings.copy(coachMode = false)
                                    settings = updated
                                    liveCoachMode = false
                                    settingsRepo.saveSettings(updated)
                                }
                            }
                        },
                        onTrailUpdate = { list ->
                            runOnUiThread { worldTrail = list }
                        }
                    ).apply {
                        coachSmoothMode = settings.coachMode
                        controlPort = settings.serverPort
                        steeringProvider = {
                            val touch = touchSteer
                            if (touch != null) {
                                val signedTouch = if (liveInvertSteering) -touch else touch
                                val scale = 1f - liveSpeedSens * 0.45f * (liveSpeedKmh / 120f).coerceIn(0f, 1f)
                                (signedTouch * scale).coerceIn(-1f, 1f)
                            } else {
                                steeringManager.normalizedSteering.coerceIn(-1f, 1f)
                            }
                        }
                    }
                    udpClient = client
                    client.start()
                    steeringManager.start()

                    onDispose {
                        audioSynth.release()
                        streamPlayer.release()
                        hapticEngine.release()
                        steeringManager.stop()
                        client.stop()
                        udpClient = null
                    }
                }

                LaunchedEffect(telemetry.isLeftBlinker, telemetry.isRightBlinker, telemetry.isHazard, settings.soundEffectsEnabled) {
                    if ((telemetry.isLeftBlinker || telemetry.isRightBlinker || telemetry.isHazard) && settings.soundEffectsEnabled) {
                        while (true) {
                            audioSynth.playIndicatorTick()
                            kotlinx.coroutines.delay(420L)
                        }
                    }
                }

                DesignCockpitScreen(
                    isConnected = isConnected,
                    connectedIp = connectedIp,
                    packetsPerSec = packetsPerSec,
                    savedManualIp = udpClient?.getSavedIp()?.ifBlank { settings.serverIp } ?: settings.serverIp,
                    onSetManualIp = { ip ->
                        udpClient?.setManualHost(ip)
                        val trimmed = ip.trim()
                        if (settings.serverIp != trimmed) {
                            settings = settings.copy(serverIp = trimmed)
                            settingsRepo.saveSettings(settings)
                        }
                    },
                    rawAngleProvider = { steeringManager.rawAngleDeg },
                    sensorModeLabel = steeringManager.sensorModeLabel,
                    throttle = throttle,
                    brake = brake,
                    clutch = clutch,
                    buttonMask = buttonMask,
                    settings = settings,
                    telemetry = telemetry,
                    onThrottleChange = {
                        val effectiveGas = if (liveBrakeWins && (udpClient?.brake ?: brake) > 0.02f) 0f else it
                        udpClient?.throttle = effectiveGas
                        if (abs(effectiveGas - throttle) >= 0.015f || effectiveGas == 0f || effectiveGas == 1f) {
                            throttle = effectiveGas
                        }
                    },
                    onBrakeChange = {
                        udpClient?.brake = it
                        if (abs(it - brake) >= 0.015f || it == 0f || it == 1f) {
                            brake = it
                        }
                        if (liveBrakeWins && it > 0.02f) {
                            udpClient?.throttle = 0f
                            if (throttle > 0f) throttle = 0f
                        }
                    },
                    onClutchChange = {
                        udpClient?.clutch = it
                        if (abs(it - clutch) >= 0.02f || it == 0f || it == 1f) {
                            clutch = it
                        }
                    },
                    onButtonStateChange = { bit, pressed ->
                        if (bit in 0..MAX_CONTROL_BIT) {
                            if (bit < 64) {
                                val mask = 1L shl bit
                                buttonMask = if (pressed) (buttonMask or mask) else (buttonMask and mask.inv())
                            }
                            udpClient?.setButtonHeld(bit, pressed)
                            if (pressed) {
                                if (bit == 23) audioSynth.playAirHornBlast()
                                val pulseMs = when (bit) {
                                    in setOf(15, 16, 60, 61, 62, 63) -> 140L
                                    26, 27 -> 110L
                                    else -> 65L
                                }
                                udpClient?.triggerPulse(bit, pulseMs)
                            }
                        }
                    },
                    onPulseBit = { bit ->
                        if (bit == 23) audioSynth.playAirHornBlast()
                        val pulseMs = when (bit) {
                            in setOf(15, 16, 60, 61, 62, 63) -> 140L
                            26, 27 -> 110L
                            else -> 65L
                        }
                        udpClient?.triggerPulse(bit, pulseMs)
                    },
                    onCalibrateClick = { steeringManager.calibrateCenter() },
                    onSaveSettings = { updated: ControllerSettings ->
                        settings = updated
                        hapticEngine.settings = updated
                        liveSpeedSens = updated.speedSensitivity
                        livePowertrainMode = updated.powertrainMode
                        liveCoachMode = updated.coachMode
                        liveInvertSteering = updated.invertSteering
                        liveBrakeWins = updated.brakeWins
                        liveVolumeKeyMode = updated.volumeKeyMode
                        liveSpeedUnitMode = updated.speedUnitMode
                        usePhoneStream = updated.radioUsePhoneStream
                        if (!updated.radioUsePhoneStream) streamPlayer.pauseIfPlaying()
                        audioSynth.isEnabled = updated.soundEffectsEnabled
                        udpClient?.coachSmoothMode = updated.coachMode
                        udpClient?.controlPort = updated.serverPort
                        settingsRepo.saveSettings(updated)
                        steeringManager.settings = updated
                    },
                    onLookChange = { lx, ly ->
                        udpClient?.lookX = lx
                        udpClient?.lookY = ly
                    },
                    onTouchSteerChange = {
                        touchSteer = it
                        if (it != null) steeringManager.updateTouchSteeringBlinkerCancel(it)
                    },
                    radioStations = radioStations,
                    streamPlaying = streamPlaying,
                    streamBuffering = streamBuffering,
                    streamStation = streamStation,
                    streamError = streamError,
                    streamVolume = streamVolume,
                    usePhoneStream = usePhoneStream,
                    onToggleRadioMode = { phoneMode ->
                        usePhoneStream = phoneMode
                        if (!phoneMode) streamPlayer.pauseIfPlaying()
                        val updated = settings.copy(radioUsePhoneStream = phoneMode)
                        settings = updated
                        settingsRepo.saveSettings(updated)
                    },
                    onPlayStreamStation = { st ->
                        streamPlayer.play(st)
                    },
                    onToggleStreamPlayPause = {
                        streamPlayer.togglePlayPause(radioStations.firstOrNull())
                    },
                    onStreamVolumeChange = { v ->
                        streamVolume = v
                        streamPlayer.setVolume(v)
                    },
                    onRequestRadioSync = {
                        udpClient?.requestRadioList()
                    },
                    onUiCommand = { cmd ->
                        udpClient?.sendUiCommand(cmd)
                    },
                    tripSchedule = tripSchedule,
                    worldTrail = worldTrail,
                    streamNowPlaying = streamNowPlaying,
                    onClearTrail = {
                        udpClient?.clearTrail()
                    },
                    onMouseCommand = { dx, dy, actions ->
                        udpClient?.sendMouseCommand(dx, dy, actions)
                    },
                    onStepEts2Radio = { delta ->
                        val stepBit = if (delta > 0) 15 else 16
                        val steps = abs(delta).coerceAtMost(12)
                        radioScope.launch {
                            repeat(steps) {
                                udpClient?.triggerPulse(stepBit, 110L)
                                delay(160L)
                            }
                        }
                    },
                    hapticEngine = hapticEngine,
                    sensorTierLabel = steeringManager.sensorTierLabel,
                    postureLabel = steeringManager.postureLabel,
                    estimatedBiasDegPerSec = steeringManager.estimatedBiasDegPerSec,
                    isClutchEngaged = steeringManager.isClutchEngaged,
                    isBiasSampling = steeringManager.isBiasSampling,
                    onRegripClutchChange = { steeringManager.setRegripClutch(it) },
                    onSampleBiasClick = { steeringManager.startStationaryBiasCalibration() },
                    onPreviewSettings = { preview ->
                        hapticEngine.settings = preview
                        audioSynth.isEnabled = preview.soundEffectsEnabled
                    },
                    steerNormProvider = { steeringManager.normalizedSteering },
                    postureProvider = { steeringManager.postureLabel },
                    biasProvider = { steeringManager.estimatedBiasDegPerSec }
                )
            }
        }
    }

    override fun onPause() {
        super.onPause()
        udpClient?.clearHeldButtons()
        if (volDownDidRegrip) {
            volDownDidRegrip = false
            steeringManager.setRegripClutch(false)
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) {
            udpClient?.clearHeldButtons()
            if (volDownDidRegrip) {
                volDownDidRegrip = false
                steeringManager.setRegripClutch(false)
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val mode = liveVolumeKeyMode
        if (mode == "OFF") return super.onKeyDown(keyCode, event)
        if (mode == "ZERO_REGRIP") {
            when (keyCode) {
                KeyEvent.KEYCODE_VOLUME_DOWN -> {
                    if (event.repeatCount > 0 && !volDownDidRegrip) {
                        volDownDidRegrip = true
                        steeringManager.setRegripClutch(true)
                        hapticEngine.play(HapticCue.SWITCH_CLICK, 0.95f)
                    }
                    return true
                }
                KeyEvent.KEYCODE_VOLUME_UP -> {
                    if (event.repeatCount == 0) {
                        udpClient?.triggerPulse(9, 65L)
                        hapticEngine.play(HapticCue.SWITCH_CLICK, 0.9f)
                    }
                    return true
                }
            }
        } else if (mode == "RETARDER") {
            when (keyCode) {
                KeyEvent.KEYCODE_VOLUME_UP -> {
                    if (event.repeatCount == 0) {
                        udpClient?.triggerPulse(24, 65L)
                        hapticEngine.play(HapticCue.STEP_NOTCH, 0.8f)
                    }
                    return true
                }
                KeyEvent.KEYCODE_VOLUME_DOWN -> {
                    if (event.repeatCount == 0) {
                        udpClient?.triggerPulse(25, 65L)
                        hapticEngine.play(HapticCue.STEP_NOTCH, 0.7f)
                    }
                    return true
                }
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        val mode = liveVolumeKeyMode
        if (mode == "ZERO_REGRIP" && keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            if (volDownDidRegrip) {
                volDownDidRegrip = false
                steeringManager.setRegripClutch(false)
                hapticEngine.play(HapticCue.HOLD_CONFIRM, 0.9f)
            } else {
                steeringManager.calibrateCenter()
                hapticEngine.play(HapticCue.STEER_CENTER, 1.0f)
            }
            return true
        }
        if (mode == "RETARDER" && (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN)) {
            return true
        }
        if (mode == "ZERO_REGRIP" && keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    private fun applyOrientationMode(mode: String) {
        val target = when (mode) {
            "REVERSE" -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE
            "SENSOR" -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            else -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        }
        if (requestedOrientation != target) {
            requestedOrientation = target
        }
    }
}