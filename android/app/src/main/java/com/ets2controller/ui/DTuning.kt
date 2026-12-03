package com.ets2controller.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import kotlinx.coroutines.delay
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ets2controller.config.ControllerSettings
import com.ets2controller.haptics.HapticCue
import com.ets2controller.ui.theme.*
import kotlin.math.pow
import kotlin.math.roundToInt

private val TABS = listOf("Steering" to "wheel", "Controls & safety" to "lock", "Feedback" to "pulse", "Cockpit" to "gear", "Connection" to "wifi")

/** Tuning screens: responsive, cutout-safe, scrollable across all 5 tabs, live theme preview. */
@Composable
fun DTuningScreen(
    settings: ControllerSettings,
    onSave: (ControllerSettings) -> Unit,
    onDismiss: () -> Unit,
    isConnected: Boolean = false,
    connectedIp: String = "",
    packetsPerSec: Int = 0,
    savedManualIp: String = "",
    onSetManualIp: (String) -> Unit = {},
    sensorTierLabel: String = "ROT+GYRO",
    postureLabel: String = "UPRIGHT",
    liveAngleDeg: Float = 0f,
    estimatedBiasDegPerSec: Float = 0f,
    isBiasSampling: Boolean = false,
    onZeroCenterNow: () -> Unit = {},
    onSampleBias: () -> Unit = {},
    liveAngleProvider: (() -> Float)? = null,
    postureProvider: (() -> String)? = null,
    biasProvider: (() -> Float)? = null,
    onPreviewSettings: (ControllerSettings) -> Unit = {}
) {
    var s by remember { mutableStateOf(settings) }
    var tab by remember { mutableStateOf(0) }
    val accent = getThemeAccent(s.clusterTheme)
    LaunchedEffect(s) {
        onPreviewSettings(s)
    }
    val layoutDir = LocalLayoutDirection.current
    val safe = WindowInsets.safeDrawing.asPaddingValues()
    val leftPad = maxOf(8.dp, safe.calculateLeftPadding(layoutDir))
    val rightPad = maxOf(8.dp, safe.calculateRightPadding(layoutDir))
    val topPad = maxOf(6.dp, safe.calculateTopPadding())
    val botPad = maxOf(6.dp, safe.calculateBottomPadding())

    BoxWithConstraints(
        modifier = Modifier.fillMaxSize().background(DarkBackground)
            .pointerInput(Unit) { detectTapGestures { } }
            .padding(start = leftPad, end = rightPad, top = topPad, bottom = botPad)
    ) {
        val sidebarW = (maxWidth * 0.21f).coerceIn(132.dp, 174.dp)

        Row(modifier = Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier.width(sidebarW).fillMaxHeight()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 8.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text("Tuning", color = TextBright, fontSize = 18.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(start = 6.dp, bottom = 6.dp))
                TABS.forEachIndexed { i, (name, icon) ->
                    val on = i == tab
                    Row(
                        modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp).clip(RoundedCornerShape(12.dp))
                            .background(if (on) accent else CockpitTile)
                            .border(1.dp, if (on) accent else CockpitBorder, RoundedCornerShape(12.dp))
                            .clickable { tab = i }.padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        DIcon(icon, if (on) DarkBackground else TextBright, Modifier.size(15.dp))
                        Text(name.uppercase(), color = if (on) DarkBackground else TextBright, fontSize = 10.sp, lineHeight = 11.sp, fontWeight = FontWeight.ExtraBold, maxLines = 2)
                    }
                }
            }
            Box(Modifier.width(1.dp).fillMaxHeight().background(CockpitBorder))
            Column(Modifier.weight(1f).fillMaxHeight()) {
                val reduceMotion = LocalReduceMotion.current
                AnimatedContent(
                    targetState = tab,
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    transitionSpec = {
                        if (reduceMotion) {
                            EnterTransition.None togetherWith ExitTransition.None
                        } else {
                            fadeIn(tween(170)) togetherWith fadeOut(tween(120))
                        }
                    },
                    label = "tuningTabTransition"
                ) { activeTab ->
                    Row(
                        modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(18.dp)
                    ) {
                        when (activeTab) {
                            0 -> SteeringTab(
                                s = s,
                                accent = accent,
                                sensorTierLabel = sensorTierLabel,
                                postureLabel = postureLabel,
                                liveAngleDeg = liveAngleDeg,
                                liveAngleProvider = liveAngleProvider,
                                postureProvider = postureProvider,
                                biasProvider = biasProvider,
                                estimatedBiasDegPerSec = estimatedBiasDegPerSec,
                                isBiasSampling = isBiasSampling,
                                onZeroCenterNow = onZeroCenterNow,
                                onSampleBias = onSampleBias,
                                onChange = { s = it }
                            )
                            1 -> ControlsTab(s, accent) { s = it }
                            2 -> {
                                val playTest = LocalTestHapticCue.current
                                val playCue = LocalHapticCue.current
                                val fireTest: (HapticCue) -> Unit = { cue ->
                                    if (playTest != null) playTest(cue) else playCue(cue, 1.0f)
                                }
                                Column(
                                    Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()).padding(bottom = 12.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Toggle("Haptic feedback", "Crisp LRA clicks, pedal & trackpad ticks", s.hapticFeedbackEnabled, accent) { s = s.copy(hapticFeedbackEnabled = it) }
                                    Toggle("Force feedback rumble", "Crashes, shifts, suspension bumps & coach G-jerks", s.forceFeedbackEnabled, accent) { s = s.copy(forceFeedbackEnabled = it) }
                                    Toggle("Warning haptics", "Overspeed, low air pressure & redline pulses", s.warningHapticsEnabled, accent) { s = s.copy(warningHapticsEnabled = it) }
                                    Toggle("Steering detents & center", "Notches every 15\u00B0 plus center-crossing snap", s.steeringHapticTension, accent) { s = s.copy(steeringHapticTension = it) }
                                }
                                Column(
                                    Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()).padding(bottom = 12.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Toggle("Turn signal relay tick", "Subtle tactile tick when blinkers engage", s.blinkerHapticEnabled, accent) { s = s.copy(blinkerHapticEnabled = it) }
                                    Toggle("Follow OS touch switch", "Off keeps steering, pedals & EV haptics working when system touch feedback is muted", s.hapticFollowSystemTouch, accent) { s = s.copy(hapticFollowSystemTouch = it) }
                                    Toggle("Cockpit audio", "Relay tick, air hiss, EV chime, shifter, and air horn", s.soundEffectsEnabled, accent) { s = s.copy(soundEffectsEnabled = it) }
                                    TuneSlider("Haptic strength", "${(s.hapticStrength * 100).roundToInt()}%", s.hapticStrength, 0.1f, 1f, accent) { s = s.copy(hapticStrength = it) }
                                    Label("TEST HAPTIC FEEL")
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                        listOf(
                                            "Click" to HapticCue.SWITCH_CLICK,
                                            "Hold" to HapticCue.HOLD_CONFIRM,
                                            "EV On" to HapticCue.EV_MOTOR_READY,
                                            "Regen" to HapticCue.EV_REGEN_ENGAGE,
                                            "Crash" to HapticCue.COLLISION_IMPACT
                                        ).forEach { (lbl, cue) ->
                                            Box(
                                                Modifier.weight(1f).height(34.dp).clip(RoundedCornerShape(8.dp))
                                                    .background(CockpitDeep)
                                                    .border(1.dp, accent.copy(alpha = 0.55f), RoundedCornerShape(8.dp))
                                                    .clickable { fireTest(cue) },
                                                Alignment.Center
                                            ) {
                                                Text(lbl, color = TextBright, fontSize = 9.5.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1)
                                            }
                                        }
                                    }
                                }
                            }
                            3 -> {
                                Column(
                                    Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()).padding(bottom = 12.dp),
                                    verticalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    Label("VEHICLE PROFILE")
                                    Seg(listOf("Truck", "Coach"), if (s.coachMode) 1 else 0, accent) {
                                        s = s.copy(coachMode = it == 1, autoDetectCoachMode = false)
                                    }
                                    Toggle("Auto-detect Coach job", "Switches to Coach mode automatically when driving a passenger route", s.autoDetectCoachMode, accent) { s = s.copy(autoDetectCoachMode = it) }
                                    Label("POWERTRAIN (TRUCK & COACH)")
                                    val ptModes = listOf("AUTO", "DIESEL", "ELECTRIC")
                                    Seg(listOf("Auto", "Diesel", "Electric"), ptModes.indexOf(s.powertrainMode).coerceAtLeast(0), accent) {
                                        s = s.copy(powertrainMode = ptModes[it])
                                    }
                                    Label("RADIO OUTPUT")
                                    Seg(listOf("ETS2 PC", "Phone Stream"), if (s.radioUsePhoneStream) 1 else 0, accent) { s = s.copy(radioUsePhoneStream = it == 1) }
                                }
                                Column(
                                    Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()).padding(bottom = 12.dp),
                                    verticalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    Label("SPEED UNIT")
                                    val unitModes = listOf("AUTO", "KMH", "MPH")
                                    Seg(listOf("Auto (Area)", "km/h", "mph"), unitModes.indexOf(s.speedUnitMode).coerceAtLeast(0), accent) {
                                        val chosen = unitModes[it]
                                        s = s.copy(speedUnitMode = chosen, speedUnitMph = (chosen == "MPH"))
                                    }
                                    Label("COCKPIT THEME")
                                    val themes = listOf("SCANIA_AMBER", "VOLVO_CYAN", "MERCEDES_GREEN", "DAF_WHITE")
                                    Seg(listOf("Scania", "Volvo", "Mercedes", "DAF"), themes.indexOf(s.clusterTheme).coerceAtLeast(0), accent) { s = s.copy(clusterTheme = themes[it]) }
                                    Label("SCREEN ORIENTATION")
                                    val orientModes = listOf("LANDSCAPE", "REVERSE", "SENSOR")
                                    Seg(listOf("Lock L", "Lock R", "Auto"), orientModes.indexOf(s.orientationMode).coerceAtLeast(0), accent) { s = s.copy(orientationMode = orientModes[it]) }
                                    Toggle("Auto-cancel turn signals", "Cancels when the wheel straightens", s.autoCancelBlinkers, accent) { s = s.copy(autoCancelBlinkers = it) }
                                }
                            }
                            else -> Column(
                                Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()).padding(bottom = 12.dp)
                            ) {
                                DConnectionContent(
                                    isConnected = isConnected,
                                    connectedIp = connectedIp,
                                    packetsPerSec = packetsPerSec,
                                    savedManualIp = savedManualIp,
                                    onSetManualIp = onSetManualIp,
                                    accent = accent,
                                    onDone = {},
                                    serverPort = s.serverPort,
                                    onPortChange = { s = s.copy(serverPort = it) }
                                )
                            }
                        }
                    }
                }
                Box(Modifier.fillMaxWidth().height(1.dp).background(CockpitBorder))
                Row(
                    modifier = Modifier.fillMaxWidth().height(54.dp).padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Cancel", color = TextBright, fontSize = 14.sp, fontWeight = FontWeight.Bold,
                        modifier = Modifier.clip(RoundedCornerShape(10.dp)).clickable {
                            onPreviewSettings(settings)
                            onDismiss()
                        }.padding(horizontal = 16.dp, vertical = 10.dp))
                    Spacer(Modifier.width(12.dp))
                    Text("Save & apply", color = DarkBackground, fontSize = 14.sp, fontWeight = FontWeight.Black,
                        modifier = Modifier.clip(RoundedCornerShape(12.dp)).background(accent)
                            .clickable { onSave(s); onDismiss() }.padding(horizontal = 24.dp, vertical = 10.dp))
                }
            }
        }
    }
}

@Composable
private fun RowScope.SteeringTab(
    s: ControllerSettings,
    accent: Color,
    sensorTierLabel: String,
    postureLabel: String,
    liveAngleDeg: Float,
    liveAngleProvider: (() -> Float)?,
    postureProvider: (() -> String)?,
    biasProvider: (() -> Float)?,
    estimatedBiasDegPerSec: Float,
    isBiasSampling: Boolean,
    onZeroCenterNow: () -> Unit,
    onSampleBias: () -> Unit,
    onChange: (ControllerSettings) -> Unit
) {
    val sens = (45f / s.steeringMaxAngleDeg).coerceIn(0.5f, 2.0f)
    val playCue = LocalHapticCue.current
    var shownAngle by remember { mutableFloatStateOf(liveAngleProvider?.invoke() ?: liveAngleDeg) }
    var shownPosture by remember { mutableStateOf(postureProvider?.invoke() ?: postureLabel) }
    var shownBias by remember { mutableFloatStateOf(biasProvider?.invoke() ?: estimatedBiasDegPerSec) }
    LaunchedEffect(liveAngleProvider, postureProvider, biasProvider) {
        if (liveAngleProvider == null && postureProvider == null && biasProvider == null) return@LaunchedEffect
        while (true) {
            liveAngleProvider?.let { shownAngle = it() }
            postureProvider?.let { shownPosture = it() }
            biasProvider?.let { shownBias = it() }
            delay(50L)
        }
    }
    Column(
        Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()).padding(bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Label("SENSOR DIAGNOSTICS & DRIFT LOCK")
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(CockpitDeep)
                .border(1.dp, CockpitBorder, RoundedCornerShape(10.dp))
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("$sensorTierLabel \u00B7 $shownPosture", color = accent, fontSize = 10.5.sp, fontWeight = FontWeight.ExtraBold)
                Text("%+.1f\u00B0 \u00B7 bias %.2f\u00B0/s".format(shownAngle, shownBias), color = TextMuted, fontSize = 10.sp, fontWeight = FontWeight.Bold)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Box(
                    Modifier.weight(1f).height(32.dp).clip(RoundedCornerShape(8.dp))
                        .background(CockpitPanel)
                        .border(1.dp, accent.copy(alpha = 0.55f), RoundedCornerShape(8.dp))
                        .clickable {
                            playCue(HapticCue.STEER_CENTER, 1.0f)
                            onZeroCenterNow()
                        },
                    Alignment.Center
                ) {
                    Text("Zero Center Now", color = TextBright, fontSize = 10.sp, fontWeight = FontWeight.ExtraBold)
                }
                Box(
                    Modifier.weight(1f).height(32.dp).clip(RoundedCornerShape(8.dp))
                        .background(if (isBiasSampling) accent.copy(alpha = 0.22f) else CockpitPanel)
                        .border(1.dp, if (isBiasSampling) accent else CockpitBorder, RoundedCornerShape(8.dp))
                        .clickable(enabled = !isBiasSampling) {
                            playCue(HapticCue.SWITCH_CLICK, 0.9f)
                            onSampleBias()
                        },
                    Alignment.Center
                ) {
                    Text(
                        if (isBiasSampling) "Hold Still 1.2s..." else "Calibrate Bias",
                        color = if (isBiasSampling) accent else TextBright,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.ExtraBold
                    )
                }
            }
        }
        Label("WHEEL RANGE")
        val ranges = listOf(540, 720, 900, 1080)
        Seg(ranges.map { "$it" }, ranges.indexOf(s.wheelDegreesRange.toInt()).coerceAtLeast(0), accent) { onChange(s.copy(wheelDegreesRange = ranges[it].toFloat())) }
        Label("RESPONSE CURVE \u00B7 THEME NOW, BLUE AT 120 KM/H")
        CurveChart(s.steeringCurvePower, s.speedSensitivity, s.wheelMode1to1, s.coachMode, accent)
        Toggle("1:1 wheel mode", "Uses full selected wheel range instead of wrist angle", s.wheelMode1to1, accent) { onChange(s.copy(wheelMode1to1 = it)) }
        Toggle("Invert steering", "Flips left and right across GYRO, PAD & SLIDE", s.invertSteering, accent) { onChange(s.copy(invertSteering = it)) }
        Toggle("Center snap pocket", "Extra-fine smoothing within 2.5\u00B0 around straight ahead", s.centerSnapAssistance, accent) { onChange(s.copy(centerSnapAssistance = it)) }
        Toggle("Tilt horizon anchor", "Keeps gravity pitch correction active for GYRO+Q tier", s.gravityAnchorEnabled, accent) { onChange(s.copy(gravityAnchorEnabled = it)) }
    }
    Column(
        Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()).padding(bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Text("Tune in this order: sensitivity, deadzone, smoothing.", color = TextMuted, fontSize = 10.sp)
        TuneSlider(
            label = if (s.wheelMode1to1) "1  Sensitivity (1:1 active)" else "1  Sensitivity",
            valueText = if (s.wheelMode1to1) "1:1" else "%.1f\u00D7".format(sens),
            value = sens, min = 0.5f, max = 2.0f, accent = if (s.wheelMode1to1) TextMuted else accent
        ) { if (!s.wheelMode1to1) onChange(s.copy(steeringMaxAngleDeg = 45f / it)) }
        TuneSlider("2  Deadzone", "%.1f\u00B0".format(s.steeringDeadzoneDeg), s.steeringDeadzoneDeg, 0f, 10f, accent) { onChange(s.copy(steeringDeadzoneDeg = it)) }
        TuneSlider("3  Smoothing (cutoff)", "%.1f".format(s.filterMinCutoff), s.filterMinCutoff, 0.4f, 2.5f, accent) { onChange(s.copy(filterMinCutoff = it)) }
        TuneSlider("Snap response (beta)", "%.2f".format(s.filterBeta), s.filterBeta, 0.02f, 0.25f, accent) { onChange(s.copy(filterBeta = it)) }
        val curveOverridden = s.wheelMode1to1 || s.coachMode
        TuneSlider(
            label = if (curveOverridden) "Curve gamma (${if (s.coachMode) "Coach" else "1:1"})" else "Curve (gamma)",
            valueText = if (curveOverridden) "Auto" else "%.2f".format(s.steeringCurvePower),
            value = s.steeringCurvePower, min = 1.0f, max = 2.2f, accent = if (curveOverridden) TextMuted else accent
        ) { if (!curveOverridden) onChange(s.copy(steeringCurvePower = it)) }
        TuneSlider("Speed sensitivity", "${(s.speedSensitivity * 100).roundToInt()}%", s.speedSensitivity, 0f, 1f, accent) { onChange(s.copy(speedSensitivity = it)) }
        TuneSlider("Caster self-center", "${(s.casterSpringStrength * 100).roundToInt()}%", s.casterSpringStrength, 0f, 1f, accent) { onChange(s.copy(casterSpringStrength = it)) }
        TuneSlider("Auto-bias speed", "%.1f\u00D7".format(s.autoZeroRecenterSensitivity), s.autoZeroRecenterSensitivity, 0.5f, 2.0f, accent) { onChange(s.copy(autoZeroRecenterSensitivity = it)) }
    }
}

@Composable
private fun RowScope.ControlsTab(s: ControllerSettings, accent: Color, onChange: (ControllerSettings) -> Unit) {
    Column(
        Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()).padding(bottom = 8.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Label("CONTROL SIZE")
        val sizes = listOf(0.88f, 1.0f, 1.15f)
        Seg(listOf("Compact", "Standard", "Large"), sizes.indexOfFirst { kotlin.math.abs(it - s.controlScale) < 0.04f }.let { if (it < 0) 1 else it }, accent) { onChange(s.copy(controlScale = sizes[it])) }
        Label("HAND LAYOUT")
        Seg(listOf("Right-handed", "Left-handed mirror"), if (s.leftHanded) 1 else 0, accent) { onChange(s.copy(leftHanded = it == 1)) }
        Label("VOLUME KEYS SHORTCUT")
        val volModes = listOf("OFF", "ZERO_REGRIP", "RETARDER")
        Seg(listOf("Off", "Zero/Regrip", "Retarder"), volModes.indexOf(s.volumeKeyMode).coerceAtLeast(0), accent) { onChange(s.copy(volumeKeyMode = volModes[it])) }
        Toggle("Ergonomic thumb layout", "Places blinkers, shift & BRAKE in thumb reach", s.ergonomicLayout, accent) { onChange(s.copy(ergonomicLayout = it)) }
        Toggle("Relative drag pedals", "Slide up from anywhere on GAS/BRAKE", s.relativePedalDrag, accent) { onChange(s.copy(relativePedalDrag = it)) }
        Toggle("Brake wins over gas", "Brake overrides throttle if both touched", s.brakeWins, accent) { onChange(s.copy(brakeWins = it)) }
    }
    Column(
        Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()).padding(bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        TuneSlider("Hold-to-confirm time", "%.1f s".format(s.holdConfirmMs / 1000f), s.holdConfirmMs.toFloat(), 200f, 800f, accent) { onChange(s.copy(holdConfirmMs = (it / 50f).roundToInt() * 50)) }
        TuneSlider("Edge guard width", "${s.edgeGuardDp} dp", s.edgeGuardDp.toFloat(), 8f, 32f, accent) { onChange(s.copy(edgeGuardDp = it.roundToInt())) }
        Toggle("Cancel tap on slide-off", "Drag off a button before lifting to cancel", s.slideOffCancel, accent) { onChange(s.copy(slideOffCancel = it)) }
        Toggle("Hazard needs a hold", "Turn off to make hazard instant", s.hazardNeedsHold, accent) { onChange(s.copy(hazardNeedsHold = it)) }
        Toggle("Drive focus lock", "Guards Data, More & Tuning above 15 km/h", s.driveFocusLock, accent) { onChange(s.copy(driveFocusLock = it)) }
        Toggle("Speed-sensitive deadzone", "Smaller deadzone at low speed", s.speedSensitiveDeadzone, accent) { onChange(s.copy(speedSensitiveDeadzone = it)) }
        Toggle("Reduce motion", "Disables decorative pulse & scale transitions", s.reduceMotion, accent) { onChange(s.copy(reduceMotion = it)) }
    }
}

@Composable
private fun Label(text: String) {
    Text(text, color = TextMuted, fontSize = 10.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.8.sp)
}

@Composable
private fun Seg(options: List<String>, selected: Int, accent: Color, onSelect: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        options.forEachIndexed { i, o ->
            val on = i == selected
            Box(
                Modifier.weight(1f).height(36.dp).clip(RoundedCornerShape(10.dp))
                    .background(if (on) accent else CockpitDeep)
                    .border(1.dp, if (on) accent else CockpitBorder, RoundedCornerShape(10.dp))
                    .clickable { onSelect(i) },
                Alignment.Center
            ) { Text(o, color = if (on) DarkBackground else TextBright, fontSize = 11.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1) }
        }
    }
}

@Composable
private fun TuneSlider(label: String, valueText: String, value: Float, min: Float, max: Float, accent: Color, onChange: (Float) -> Unit) {
    Column {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, color = TextBright, fontSize = 12.sp, fontWeight = FontWeight.Bold)
            Text(valueText, color = accent, fontSize = 12.sp, fontWeight = FontWeight.Bold)
        }
        Slider(
            value = value.coerceIn(min, max), onValueChange = onChange, valueRange = min..max,
            colors = SliderDefaults.colors(thumbColor = accent, activeTrackColor = accent, inactiveTrackColor = CockpitBorder),
            modifier = Modifier.height(34.dp)
        )
    }
}

@Composable
private fun Toggle(label: String, sub: String, checked: Boolean, accent: Color, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 8.dp)) {
            Text(label, color = TextBright, fontSize = 12.sp, fontWeight = FontWeight.Bold)
            Text(sub, color = TextMuted, fontSize = 10.sp)
        }
        Switch(
            checked = checked, onCheckedChange = onChange,
            colors = SwitchDefaults.colors(checkedThumbColor = accent, checkedTrackColor = accent.copy(alpha = 0.4f))
        )
    }
}

/** Response curve: matches SteeringMath.shapeAngle live across 1:1 / Coach / Gamma modes. */
@Composable
private fun CurveChart(gamma: Float, speedSens: Float, wheelMode1to1: Boolean, coachMode: Boolean, accent: Color) {
    Canvas(
        Modifier.fillMaxWidth().height(96.dp).clip(RoundedCornerShape(10.dp)).background(CockpitDeep)
            .border(1.dp, CockpitBorder, RoundedCornerShape(10.dp))
    ) {
        val pad = 10.dp.toPx()
        val w = size.width - pad * 2f
        val h = size.height - pad * 2f
        fun pt(x: Float, y: Float) = Offset(pad + w * x, pad + h * (1f - y))
        drawLine(CockpitBorderStrong, pt(0f, 0f), pt(1f, 1f), 1.5.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 10f)))
        val fast = 1f - speedSens * 0.45f
        for (pass in 0..1) {
            var prev = pt(0f, 0f)
            for (i in 1..40) {
                val x = i / 40f
                val baseY = if (wheelMode1to1 || coachMode) {
                    val cubicW = if (coachMode) 0.30f else if (pass == 0) 0.30f else 0.15f
                    (1f - cubicW) * x + cubicW * (x * x * x)
                } else {
                    x.pow(gamma)
                }
                val y = baseY * (if (pass == 0) fast else 1f)
                val p = pt(x, y)
                drawLine(if (pass == 0) VolvoIceBlue else accent, prev, p, if (pass == 0) 2.dp.toPx() else 3.dp.toPx(), StrokeCap.Round)
                prev = p
            }
        }
    }
}
