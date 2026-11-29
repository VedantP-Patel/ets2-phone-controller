package com.ets2controller

import android.content.pm.ActivityInfo
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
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
    @Volatile private var latestSchedSnapshot: TripSchedule = TripSchedule()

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
            SideEffect {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    view.doOnLayout {
                        val w = it.width
                        val h = it.height
                        it.systemGestureExclusionRects = listOf(
                            Rect(0, (h * 0.45f).toInt(), (w * 0.28f).toInt(), h),
                            Rect((w * 0.72f).toInt(), (h * 0.45f).toInt(), w, h)
                        )
                    }
                }
            }

            MaterialTheme(colorScheme = darkColorScheme()) {
                var settings by remember { mutableStateOf(steeringManager.settings) }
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
                    var prevGear = telemetry.gear
                    var prevPark = telemetry.isParkBrake
                    var prevMotorActive = telemetry.isTractionMotorActive
                    var hadFirstTelem = false
                    var prevBusDetected: Boolean? = null
                    var latestTelem = telemetry
                    latestSchedSnapshot = tripSchedule
                    val client = UdpCockpitClient(
                        context = this@MainActivity,
                        onTelemetryUpdate = { telem ->
                            val schedSnap = latestSchedSnapshot
                            val isEvNow = resolveIsElectricVehicle(livePowertrainMode, telem, schedSnap)
                            if (hadFirstTelem) {
                                if (!isEvNow && telem.gear != prevGear) audioSynth.playShifterThunk()
                                if (isEvNow && telem.isTractionMotorActive && !prevMotorActive) audioSynth.playEvReadyChime()
                                if (prevPark && !telem.isParkBrake) audioSynth.playAirBrakeHiss()
                            }
                            hadFirstTelem = true
                            prevGear = telem.gear
                            prevPark = telem.isParkBrake
                            prevMotorActive = telem.isTractionMotorActive
                            latestTelem = telem

                            steeringManager.currentSpeedKmh = telem.speedKmh
                            liveSpeedKmh = telem.speedKmh
                            steeringManager.isLeftBlinkerActive = telem.isLeftBlinker
                            steeringManager.isRightBlinkerActive = telem.isRightBlinker

                            val isBusDetected = schedSnap.isCoachSupportedByGame &&
                                (telem.busStageCount > 0 || (telem.passengerSatisfactionPct in 0..100))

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
                        },
                        onHapticPulse = { large, small ->
                            val tSnapshot = latestTelem
                            val isEvSnapshot = resolveIsElectricVehicle(livePowertrainMode, tSnapshot, latestSchedSnapshot)
                            val isOverspeed = tSnapshot.speedLimitKmh > 1.0f && tSnapshot.speedKmh > (tSnapshot.speedLimitKmh + 5.0f)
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
                        steeringProvider = {
                            val touch = touchSteer
                            if (touch != null) {
                                val scale = 1f - liveSpeedSens * 0.45f * (liveSpeedKmh / 120f).coerceIn(0f, 1f)
                                (touch * scale).coerceIn(-1f, 1f)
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
                        throttle = it
                        udpClient?.throttle = it
                    },
                    onBrakeChange = {
                        brake = it
                        udpClient?.brake = it
                    },
                    onClutchChange = {
                        clutch = it
                        udpClient?.clutch = it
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
                        usePhoneStream = updated.radioUsePhoneStream
                        if (!updated.radioUsePhoneStream) streamPlayer.pauseIfPlaying()
                        audioSynth.isEnabled = updated.soundEffectsEnabled
                        udpClient?.coachSmoothMode = updated.coachMode
                        settingsRepo.saveSettings(updated)
                        steeringManager.settings = updated
                    },
                    onLookChange = { lx, ly ->
                        udpClient?.lookX = lx
                        udpClient?.lookY = ly
                    },
                    onTouchSteerChange = { touchSteer = it },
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
                    onSampleBiasClick = { steeringManager.startStationaryBiasCalibration() }
                )
            }
        }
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