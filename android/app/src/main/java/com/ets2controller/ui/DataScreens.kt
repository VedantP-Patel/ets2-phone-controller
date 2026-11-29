package com.ets2controller.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ets2controller.haptics.HapticCue
import com.ets2controller.network.StopScheduleEntry
import com.ets2controller.network.TrailPoint
import com.ets2controller.network.TripSchedule
import com.ets2controller.network.TruckTelemetryV2
import com.ets2controller.ui.theme.*
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

private enum class DataTab { TRIP, TRUCK }

private val AmberWarn = Color(0xFFFFB020)

/**
 * Full-screen data pages (TRIP: Live Map, Multi-Stop Timetable / Freight Deadline, G-Force & Comfort;
 * TRUCK: Air Pressure, Brake Temp, Oil/Water Temp, Battery, Tanks, Damage & Warning Lamps).
 */
@Composable
fun DataOverlay(
    telemetry: TruckTelemetryV2,
    brakeTempC: Float,
    speedUnitMph: Boolean,
    accentColor: Color,
    onDismiss: () -> Unit,
    schedule: TripSchedule = TripSchedule(),
    trail: List<TrailPoint> = emptyList(),
    coachMode: Boolean = false,
    onToggleCoachMode: (Boolean) -> Unit = {},
    onClearTrail: () -> Unit = {},
    speedUnitMode: String? = null,
    onChangeSpeedUnitMode: (String) -> Unit = {},
    isEv: Boolean = false
) {
    var tab by remember { mutableStateOf(DataTab.TRIP) }
    val isAuto = (telemetry.safetyFlags and (1 shl 5)) != 0
    val clockStr = formatEts2GameClock(telemetry.gameTimeMin)

    val effectiveUnitMode = speedUnitMode ?: if (speedUnitMph) "MPH" else "KMH"
    var ukAreaLatched by remember { mutableStateOf(false) }
    LaunchedEffect(telemetry.speedLimitKmh, telemetry.worldX, telemetry.worldZ) {
        if (isInUkMapArea(telemetry.worldX, telemetry.worldZ) || isUkImperialLimit(telemetry.speedLimitKmh)) ukAreaLatched = true
        else if (isContinentalMetricLimit(telemetry.speedLimitKmh) && !isInUkMapArea(telemetry.worldX, telemetry.worldZ)) ukAreaLatched = false
    }
    val speedDisplay = resolveSpeedDisplay(effectiveUnitMode, telemetry, ukAreaLatched)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(DarkBackground)
            .pointerInput(Unit) { detectTapGestures { } }
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                DataTabButton("TRIP", "route", tab == DataTab.TRIP, accentColor) { tab = DataTab.TRIP }
                DataTabButton(
                    when {
                        isEv && coachMode -> "EV COACH"
                        isEv -> "EV TRUCK"
                        coachMode -> "COACH"
                        else -> "TRUCK"
                    },
                    if (isEv) "flash" else if (coachMode) "coach" else "truck",
                    tab == DataTab.TRUCK,
                    accentColor
                ) { tab = DataTab.TRUCK }
                VehicleModePill(coachMode = coachMode, accent = accentColor, onToggle = onToggleCoachMode)
                if (schedule.isVersionCapsKnown && !schedule.isCoachSupportedByGame) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(AmberWarn.copy(alpha = 0.16f))
                            .border(1.dp, AmberWarn.copy(alpha = 0.55f), RoundedCornerShape(6.dp))
                            .padding(horizontal = 6.dp, vertical = 3.dp)
                    ) {
                        Text(
                            text = if (schedule.isClassicUiGame) "ETS2 \u22641.57" else "FREIGHT",
                            color = AmberWarn,
                            fontSize = 8.5.sp,
                            fontWeight = FontWeight.Black
                        )
                    }
                }
                SpeedUnitPill(unitMode = effectiveUnitMode, resolvedMph = speedDisplay.useMph, accent = accentColor, onSelect = onChangeSpeedUnitMode)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (clockStr != "\u2014") {
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(CockpitPanel)
                            .border(1.dp, CockpitBorder, RoundedCornerShape(8.dp))
                            .padding(horizontal = 8.dp, vertical = 5.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        DIcon("clock", accentColor, Modifier.size(13.dp))
                        Text(clockStr, color = TextBright, fontSize = 10.5.sp, fontWeight = FontWeight.ExtraBold)
                    }
                }
                Text(
                    text = when {
                        isEv && coachMode -> "EV COACH"
                        isEv -> "ELECTRIC EV"
                        coachMode -> "COACH"
                        isAuto -> "AUTO GB"
                        else -> "MAN GB"
                    },
                    color = if (isEv) ConnectedGreen else TextMuted,
                    fontSize = 9.sp,
                    fontWeight = FontWeight.ExtraBold,
                    letterSpacing = 0.6.sp
                )
            }
            Text(
                text = "\u2715 Close",
                color = BrakePedalRed,
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .clickable { onDismiss() }
                    .padding(horizontal = 8.dp, vertical = 8.dp)
            )
        }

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
            label = "dataTabTransition"
        ) { activeTab ->
            when (activeTab) {
                DataTab.TRIP -> TripPage(
                    t = telemetry,
                    schedule = schedule,
                    trail = trail,
                    coachMode = coachMode,
                    isEv = isEv,
                    speedDisplay = speedDisplay,
                    accent = accentColor,
                    onClearTrail = onClearTrail,
                    modifier = Modifier.fillMaxSize()
                )
                DataTab.TRUCK -> TruckPage(telemetry, brakeTempC, speedDisplay, coachMode, isEv, accentColor, Modifier.fillMaxSize())
            }
        }
    }
}

@Composable
private fun SpeedUnitPill(unitMode: String, resolvedMph: Boolean, accent: Color, onSelect: (String) -> Unit) {
    val playCue = LocalHapticCue.current
    Row(
        modifier = Modifier
            .height(40.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(CockpitPanel)
            .border(1.dp, CockpitBorder, RoundedCornerShape(10.dp))
    ) {
        listOf("AUTO" to (if (resolvedMph) "A\u00B7MI" else "A\u00B7KM"), "KMH" to "KM/H", "MPH" to "MPH").forEach { (key, label) ->
            val on = unitMode == key
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .background(if (on) accent.copy(alpha = 0.22f) else Color.Transparent)
                    .clickable {
                        playCue(HapticCue.SWITCH_CLICK, 0.8f)
                        onSelect(key)
                    }
                    .padding(horizontal = 7.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(label, color = if (on) accent else TextMuted, fontSize = 9.sp, fontWeight = FontWeight.ExtraBold)
            }
        }
    }
}

@Composable
private fun VehicleModePill(coachMode: Boolean, accent: Color, onToggle: (Boolean) -> Unit) {
    val playCue = LocalHapticCue.current
    Row(
        modifier = Modifier
            .height(40.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(CockpitPanel)
            .border(1.dp, CockpitBorder, RoundedCornerShape(10.dp))
    ) {
        listOf(false to "TRUCK", true to "COACH").forEach { (isCoach, label) ->
            val on = coachMode == isCoach
            Row(
                modifier = Modifier
                    .fillMaxHeight()
                    .background(if (on) accent.copy(alpha = 0.22f) else Color.Transparent)
                    .clickable {
                        playCue(HapticCue.SWITCH_CLICK, 0.9f)
                        onToggle(isCoach)
                    }
                    .padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                DIcon(if (isCoach) "coach" else "truck", if (on) accent else TextMuted, Modifier.size(14.dp))
                Text(label, color = if (on) accent else TextMuted, fontSize = 10.sp, fontWeight = FontWeight.ExtraBold)
            }
        }
    }
}

@Composable
private fun DataTabButton(label: String, icon: String, selected: Boolean, accent: Color, onClick: () -> Unit) {
    val playCue = LocalHapticCue.current
    Row(
        modifier = Modifier
            .height(40.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(if (selected) accent else CockpitPanel)
            .border(1.dp, if (selected) accent else CockpitBorder, RoundedCornerShape(10.dp))
            .clickable {
                playCue(HapticCue.UI_TICK, 0.85f)
                onClick()
            }
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        DIcon(icon, tint = if (selected) Color(0xFF0D1015) else TextBright, modifier = Modifier.size(16.dp))
        Text(label, color = if (selected) Color(0xFF0D1015) else TextBright, fontSize = 11.sp, fontWeight = FontWeight.ExtraBold)
    }
}

@Composable
private fun DataCard(title: String, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(CockpitTile)
            .border(1.dp, CockpitBorder, RoundedCornerShape(14.dp))
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Text(title, color = TextMuted, fontSize = 9.5.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = 0.8.sp)
        content()
    }
}

@Composable
private fun BigStat(label: String, value: String, unit: String, color: Color = TextBright) {
    Column {
        Text(label, color = TextMuted, fontSize = 9.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.6.sp)
        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(value, color = color, fontSize = 22.sp, fontWeight = FontWeight.Black)
            Text(unit, color = TextMuted, fontSize = 10.sp, modifier = Modifier.padding(bottom = 3.dp))
        }
    }
}

@Composable
private fun TripPage(
    t: TruckTelemetryV2,
    schedule: TripSchedule,
    trail: List<TrailPoint>,
    coachMode: Boolean,
    isEv: Boolean,
    speedDisplay: SpeedDisplayState,
    accent: Color,
    onClearTrail: () -> Unit,
    modifier: Modifier
) {
    Row(modifier = modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        TripMapCard(
            t = t,
            schedule = schedule,
            trail = trail,
            mph = speedDisplay.useMph,
            accent = accent,
            onClearTrail = onClearTrail,
            modifier = Modifier.weight(1.35f).fillMaxHeight()
        )
        TripScheduleCard(
            t = t,
            schedule = schedule,
            coachMode = coachMode,
            speedDisplay = speedDisplay,
            accent = accent,
            modifier = Modifier.weight(1.25f).fillMaxHeight()
        )
        TripComfortCard(
            t = t,
            coachMode = coachMode,
            isEv = isEv,
            useMph = speedDisplay.useMph,
            accent = accent,
            modifier = Modifier.weight(1.0f).fillMaxHeight()
        )
    }
}

@Composable
private fun TripMapCard(
    t: TruckTelemetryV2,
    schedule: TripSchedule,
    trail: List<TrailPoint>,
    mph: Boolean,
    accent: Color,
    onClearTrail: () -> Unit,
    modifier: Modifier = Modifier
) {
    val zoomSpans = remember { listOf(3500f, 9000f, 22000f, 55000f) }
    var zoomIdx by remember { mutableIntStateOf(1) }
    var followMode by remember { mutableStateOf(true) }
    var headingUp by remember { mutableStateOf(false) }
    var panOffsetX by remember { mutableFloatStateOf(0f) }
    var panOffsetZ by remember { mutableFloatStateOf(0f) }

    val halfSpanMeters = zoomSpans[zoomIdx]
    val measurer: TextMeasurer = rememberTextMeasurer()

    val sourceCoord = remember(schedule.sourceCity) { Ets2MapAtlas.findByName(schedule.sourceCity) }
    val destCoord = remember(schedule.destCity) { Ets2MapAtlas.findByName(schedule.destCity) }
    val stopCoords = remember(schedule.stops) {
        schedule.stops.mapNotNull { st -> Ets2MapAtlas.findByName(st.name)?.let { st to it } }
    }
    val nearestCity = remember(t.worldX, t.worldZ) { Ets2MapAtlas.nearestCity(t.worldX, t.worldZ) }

    val distVal = if (mph) (t.routeDistanceKm * 0.621371f).roundToInt() else t.routeDistanceKm
    val distUnit = if (mph) "mi" else "km"
    val eta = if (t.routeTimeMin > 0) "%d:%02d".format(t.routeTimeMin / 60, t.routeTimeMin % 60) else "\u2014"

    Column(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(CockpitTile)
            .border(1.dp, CockpitBorder, RoundedCornerShape(14.dp))
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("LIVE MAP", color = TextMuted, fontSize = 9.5.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = 0.8.sp)
                if (nearestCity != null) {
                    Text(
                        "\u2022 Near ${nearestCity.name}",
                        color = accent,
                        fontSize = 9.5.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                MapCtrlPill(if (followMode) "FOLLOW" else "PAN", followMode, accent) {
                    followMode = !followMode
                    if (followMode) {
                        panOffsetX = 0f
                        panOffsetZ = 0f
                    }
                }
                MapCtrlPill(if (headingUp) "HDG" else "N-UP", headingUp, accent) { headingUp = !headingUp }
                MapCtrlPill("+", false, accent) { if (zoomIdx > 0) zoomIdx-- }
                MapCtrlPill("-", false, accent) { if (zoomIdx < zoomSpans.lastIndex) zoomIdx++ }
                MapCtrlPill("CLR", false, BrakePedalRed) { onClearTrail() }
            }
        }

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(CockpitDeep)
                .border(1.dp, CockpitBorder, RoundedCornerShape(10.dp))
                .pointerInput(halfSpanMeters, headingUp, t.headingDeg) {
                    detectDragGestures { change, dragAmount ->
                        change.consume()
                        followMode = false
                        val scale = (halfSpanMeters * 2f) / max(size.width.toFloat(), 1f)
                        val rotRad = if (headingUp) Math.toRadians(t.headingDeg.toDouble()) else 0.0
                        val cosA = cos(rotRad).toFloat()
                        val sinA = sin(rotRad).toFloat()
                        val dxScreen = -dragAmount.x * scale
                        val dzScreen = -dragAmount.y * scale
                        panOffsetX += dxScreen * cosA - dzScreen * sinA
                        panOffsetZ += dxScreen * sinA + dzScreen * cosA
                    }
                }
        ) {
            val hasPos = (t.worldX != 0f || t.worldZ != 0f)
            val centerX = t.worldX + panOffsetX
            val centerZ = t.worldZ + panOffsetZ

            Canvas(modifier = Modifier.fillMaxSize()) {
                clipRect {
                    val cx = size.width / 2f
                    val cy = size.height / 2f
                    val pxPerMeter = size.minDimension / (halfSpanMeters * 2f)
                    val rotRad = if (headingUp) -Math.toRadians(t.headingDeg.toDouble()) else 0.0
                    val cosA = cos(rotRad).toFloat()
                    val sinA = sin(rotRad).toFloat()

                    fun project(wx: Float, wz: Float): Offset {
                        val dx = wx - centerX
                        val dz = wz - centerZ
                        val rx = dx * cosA - dz * sinA
                        val rz = dx * sinA + dz * cosA
                        return Offset(cx + rx * pxPerMeter, cy + rz * pxPerMeter)
                    }

                    // Radar grid rings & axis
                    val gridStep = when {
                        halfSpanMeters <= 4000f -> 1000f
                        halfSpanMeters <= 10000f -> 2500f
                        halfSpanMeters <= 25000f -> 5000f
                        else -> 15000f
                    }
                    val startX = kotlin.math.floor((centerX - halfSpanMeters * 2f) / gridStep) * gridStep
                    val endX = centerX + halfSpanMeters * 2f
                    val startZ = kotlin.math.floor((centerZ - halfSpanMeters * 2f) / gridStep) * gridStep
                    val endZ = centerZ + halfSpanMeters * 2f

                    var gx = startX
                    while (gx <= endX) {
                        val p1 = project(gx, startZ)
                        val p2 = project(gx, endZ)
                        drawLine(CockpitBorder.copy(alpha = 0.4f), p1, p2, 1f)
                        gx += gridStep
                    }
                    var gz = startZ
                    while (gz <= endZ) {
                        val p1 = project(startX, gz)
                        val p2 = project(endX, gz)
                        drawLine(CockpitBorder.copy(alpha = 0.4f), p1, p2, 1f)
                        gz += gridStep
                    }

                    // Distance rings around truck
                    val tPt = project(t.worldX, t.worldZ)
                    drawCircle(CockpitBorderStrong.copy(alpha = 0.35f), radius = halfSpanMeters * 0.45f * pxPerMeter, center = tPt, style = Stroke(1.5f))
                    drawCircle(CockpitBorderStrong.copy(alpha = 0.25f), radius = halfSpanMeters * 0.90f * pxPerMeter, center = tPt, style = Stroke(1.5f))

                    // Bearing vector to active destination city
                    if (hasPos && destCoord != null) {
                        val dPt = project(destCoord.x, destCoord.z)
                        drawLine(
                            color = accent.copy(alpha = 0.45f),
                            start = tPt,
                            end = dPt,
                            strokeWidth = 2.dp.toPx(),
                            pathEffect = PathEffect.dashPathEffect(floatArrayOf(12f, 10f))
                        )
                    }

                    // Driven breadcrumb trail
                    if (trail.size >= 2) {
                        val trailPath = Path()
                        val p0 = project(trail.first().x, trail.first().z)
                        trailPath.moveTo(p0.x, p0.y)
                        for (i in 1 until trail.size) {
                            val pt = project(trail[i].x, trail[i].z)
                            trailPath.lineTo(pt.x, pt.y)
                        }
                        if (hasPos) trailPath.lineTo(tPt.x, tPt.y)
                        drawPath(trailPath, color = CruiseSkyBlue, style = Stroke(width = 2.5.dp.toPx(), cap = StrokeCap.Round))
                    }

                    // Nearby cities from ETS2 atlas
                    Ets2MapAtlas.cities.forEach { city ->
                        val pt = project(city.x, city.z)
                        if (pt.x in -16f..(size.width + 16f) && pt.y in -16f..(size.height + 16f)) {
                            val isSrc = sourceCoord?.name == city.name
                            val isDst = destCoord?.name == city.name
                            val isStop = stopCoords.any { it.second.name == city.name }
                            val dotCol = when {
                                isDst -> ConnectedGreen
                                isStop -> accent
                                isSrc -> CruiseSkyBlue
                                else -> TextMuted.copy(alpha = 0.7f)
                            }
                            drawCircle(dotCol, radius = if (isDst || isStop) 4.5.dp.toPx() else 2.8.dp.toPx(), center = pt)
                            val labelText = if (isDst) "\u2605 ${city.name}" else city.name
                            val style = TextStyle(
                                color = if (isDst || isStop || isSrc) TextBright else TextMuted,
                                fontSize = if (isDst || isStop) 9.sp else 8.sp,
                                fontWeight = if (isDst || isStop) FontWeight.Bold else FontWeight.Normal
                            )
                            val measured = measurer.measure(labelText, style = style, softWrap = false)
                            val tx = pt.x + 6.dp.toPx()
                            val ty = pt.y - 7.dp.toPx()
                            if (tx >= 0f && ty >= 0f && tx < size.width - 4f && ty < size.height - 4f) {
                                drawText(textLayoutResult = measured, topLeft = Offset(tx, ty))
                            }
                        }
                    }

                    // Vehicle chevron
                    if (hasPos) {
                        val arrowAngleDeg = if (headingUp) 0.0 else t.headingDeg.toDouble()
                        val rad = Math.toRadians(arrowAngleDeg - 90.0)
                        val tipLen = 11.dp.toPx()
                        val tailLen = 7.dp.toPx()
                        val wingRad = Math.toRadians(145.0)
                        val tip = Offset(tPt.x + tipLen * cos(rad).toFloat(), tPt.y + tipLen * sin(rad).toFloat())
                        val leftW = Offset(tPt.x + tailLen * cos(rad - wingRad).toFloat(), tPt.y + tailLen * sin(rad - wingRad).toFloat())
                        val rightW = Offset(tPt.x + tailLen * cos(rad + wingRad).toFloat(), tPt.y + tailLen * sin(rad + wingRad).toFloat())
                        val p = Path().apply {
                            moveTo(tip.x, tip.y)
                            lineTo(leftW.x, leftW.y)
                            lineTo(tPt.x, tPt.y)
                            lineTo(rightW.x, rightW.y)
                            close()
                        }
                        drawPath(p, color = accent)
                        drawCircle(DarkBackground, 2.dp.toPx(), tPt)
                    }
                }
            }

            if (!hasPos) {
                Text(
                    "Waiting for live ETS2 coordinates...",
                    color = TextMuted,
                    fontSize = 10.sp,
                    modifier = Modifier.align(Alignment.Center)
                )
            }

            // Bottom route & compass strip
            Row(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .background(CockpitPanel.copy(alpha = 0.85f))
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "DIST: ${if (t.routeDistanceKm > 0) "$distVal $distUnit" else "\u2014"} \u00B7 ETA $eta",
                    color = TextBright,
                    fontSize = 9.5.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    if (hasPos) "X:${t.worldX.roundToInt()} Z:${t.worldZ.roundToInt()}" else "Trail: ${trail.size} pts",
                    color = TextMuted,
                    fontSize = 9.sp
                )
            }
        }
    }
}

@Composable
private fun MapCtrlPill(label: String, active: Boolean, accent: Color, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(if (active) accent else CockpitPanel)
            .border(1.dp, if (active) accent else CockpitBorder, RoundedCornerShape(6.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 7.dp, vertical = 3.dp)
    ) {
        Text(label, color = if (active) DarkBackground else TextBright, fontSize = 8.5.sp, fontWeight = FontWeight.ExtraBold)
    }
}

@Composable
private fun TripScheduleCard(
    t: TruckTelemetryV2,
    schedule: TripSchedule,
    coachMode: Boolean,
    speedDisplay: SpeedDisplayState,
    accent: Color,
    modifier: Modifier = Modifier
) {
    val unit = speedDisplay.unitLabel
    val speed = speedDisplay.speed
    val limit = if (speedDisplay.limit > 0) speedDisplay.limit.toString() else "\u2014"
    val cruise = if (speedDisplay.cruise > 0) speedDisplay.cruise.toString() else "OFF"
    val over = speedDisplay.overspeed

    val isBusActive = coachMode && (schedule.mode == 2 || t.busStageCount > 0 || schedule.stops.isNotEmpty())
    val title = if (coachMode) "TIMETABLE & STOPS" else "ROUTE & TIMETABLE"

    DataCard(title, modifier) {
        if (isBusActive && schedule.stops.isNotEmpty()) {
            val totalStages = max(t.busStageCount, schedule.stops.size)
            val stageCur = (t.busStageCurrent + 1).coerceAtMost(totalStages)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "STOP $stageCur / $totalStages",
                    color = accent,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Black
                )
                if (schedule.totalPassengers > 0) {
                    Text(
                        "${schedule.totalPassengers} PAX",
                        color = TextBright,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
            LazyColumn(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                items(schedule.stops, key = { it.index }) { st ->
                    StopRowItem(
                        stop = st,
                        isCurrent = st.index == t.busStageCurrent,
                        isPast = st.actualArrivalMin > 0 || st.index < t.busStageCurrent,
                        nowGameMin = t.gameTimeMin,
                        etaMin = t.routeTimeMin,
                        accent = accent
                    )
                }
            }
        } else {
            val routeTitle = if (schedule.sourceCity.isNotBlank() && schedule.destCity.isNotBlank()) {
                "${schedule.sourceCity} \u2192 ${schedule.destCity}"
            } else {
                if (coachMode) "No Active Bus Route" else "Free Roam / No Active Job"
            }
            Text(routeTitle, color = TextBright, fontSize = 13.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1, overflow = TextOverflow.Ellipsis)

            if (schedule.deliveryDeadlineMin > 0) {
                val estArrival = if (t.gameTimeMin > 0) t.gameTimeMin + t.routeTimeMin else 0
                val delta = computeScheduleDelta(schedule.deliveryDeadlineMin, estArrival)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .background(CockpitDeep)
                        .border(1.dp, CockpitBorder, RoundedCornerShape(8.dp))
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        Text("DUE", color = TextMuted, fontSize = 8.sp, fontWeight = FontWeight.Bold)
                        Text(formatEts2GameClock(schedule.deliveryDeadlineMin), color = TextBright, fontSize = 12.sp, fontWeight = FontWeight.ExtraBold)
                    }
                    if (delta != null) {
                        val dCol = when {
                            delta.isLate -> BrakePedalRed
                            delta.isEarly -> ConnectedGreen
                            else -> ConnectedGreen
                        }
                        Text(
                            if (delta.isLate) "EST ${delta.label} LATE"
                            else if (delta.isEarly) "EST ${abs(delta.minutes)}m EARLY"
                            else "ON TIME",
                            color = dCol,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Black
                        )
                    }
                }
            }
            Spacer(Modifier.weight(1f))
        }

        // Compact Speed / Limit / Cruise strip always visible at bottom
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .background(CockpitDeep)
                .border(1.dp, CockpitBorder, RoundedCornerShape(8.dp))
                .padding(horizontal = 8.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            MiniStat("SPEED", "$speed $unit", if (over) BrakePedalRed else TextBright)
            MiniStat("LIMIT", if (limit == "\u2014") limit else if (speedDisplay.roadSignSubLabel != null) "$limit (${speedDisplay.roadSignSubLabel})" else "$limit $unit", TextBright)
            MiniStat("CRUISE", if (cruise == "OFF") "OFF" else "$cruise $unit", if (t.isCruiseActive) CruiseSkyBlue else TextMuted)
        }
    }
}

@Composable
private fun StopRowItem(
    stop: StopScheduleEntry,
    isCurrent: Boolean,
    isPast: Boolean,
    nowGameMin: Int,
    etaMin: Int,
    accent: Color
) {
    val compareMin = when {
        stop.actualArrivalMin > 0 -> stop.actualArrivalMin
        isCurrent && nowGameMin > 0 -> nowGameMin + etaMin
        else -> 0
    }
    val delta = computeScheduleDelta(stop.plannedArrivalMin, compareMin)
    val deltaColor = when {
        delta == null -> TextMuted
        delta.isLate -> BrakePedalRed
        delta.isEarly -> CruiseSkyBlue
        else -> ConnectedGreen
    }
    val rowBg = if (isCurrent) accent.copy(alpha = 0.14f) else CockpitDeep
    val rowBorder = if (isCurrent) accent else CockpitBorder

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(rowBg)
            .border(1.dp, rowBorder, RoundedCornerShape(8.dp))
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(RoundedCornerShape(4.dp))
                .background(
                    when {
                        isCurrent -> accent
                        isPast -> ConnectedGreen
                        else -> CockpitBorderStrong
                    }
                )
        )
        Column(Modifier.weight(1f)) {
            Text(
                stop.name,
                color = if (isCurrent) TextBright else if (isPast) TextMuted else TextBright.copy(alpha = 0.9f),
                fontSize = 11.sp,
                fontWeight = if (isCurrent) FontWeight.ExtraBold else FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            val paxInfo = buildString {
                if (stop.enteringPassengers > 0) append("+${stop.enteringPassengers} ")
                if (stop.leavingPassengers > 0) append("-${stop.leavingPassengers} ")
                if (isNotEmpty()) append("PAX \u00B7 ")
                append("Plan ${formatEts2GameClock(stop.plannedArrivalMin)}")
            }
            Text(paxInfo, color = TextMuted, fontSize = 8.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (delta != null) {
            val tag = if (stop.actualArrivalMin > 0) delta.label else "EST ${delta.label}"
            Text(tag, color = deltaColor, fontSize = 9.5.sp, fontWeight = FontWeight.Black, maxLines = 1)
        } else {
            Text(formatEts2GameClock(stop.plannedArrivalMin), color = TextMuted, fontSize = 9.sp, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun MiniStat(label: String, value: String, color: Color) {
    Column(horizontalAlignment = Alignment.Start) {
        Text(label, color = TextMuted, fontSize = 8.sp, fontWeight = FontWeight.Bold)
        Text(value, color = color, fontSize = 11.5.sp, fontWeight = FontWeight.Black)
    }
}

@Composable
private fun TripComfortCard(
    t: TruckTelemetryV2,
    coachMode: Boolean,
    isEv: Boolean,
    useMph: Boolean,
    accent: Color,
    modifier: Modifier = Modifier
) {
    var peakG by remember { mutableFloatStateOf(0f) }
    val curG = sqrt(t.lateralG * t.lateralG + t.longitudinalG * t.longitudinalG)
    LaunchedEffect(curG) {
        if (curG > peakG) peakG = curG
    }
    val smoothLatMax = if (coachMode) 0.25f else 0.40f
    val smoothLongMax = if (coachMode) 0.30f else 0.45f
    val isRough = abs(t.lateralG) > smoothLatMax || abs(t.longitudinalG) > smoothLongMax

    val title = if (coachMode) "G-FORCE & COMFORT" else "G-FORCE & STATUS"
    DataCard(title, modifier) {
        // 2D G-force crosshair bullseye (tap to reset peak)
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(CockpitDeep)
                .border(1.dp, if (isRough) BrakePedalRed else CockpitBorder, RoundedCornerShape(10.dp))
                .clickable { peakG = 0f }
                .padding(6.dp)
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val maxG = 0.60f
                val r = size.minDimension / 2f - 4.dp.toPx()
                val c = Offset(size.width / 2f, size.height / 2f)
                drawLine(CockpitBorderStrong, Offset(c.x - r, c.y), Offset(c.x + r, c.y), 1f)
                drawLine(CockpitBorderStrong, Offset(c.x, c.y - r), Offset(c.x, c.y + r), 1f)
                drawCircle(CockpitBorderStrong, r, c, style = Stroke(1.5f))
                val safeR = r * (smoothLatMax / maxG).coerceIn(0.1f, 1f)
                drawCircle(
                    color = ConnectedGreen.copy(alpha = 0.6f),
                    radius = safeR,
                    center = c,
                    style = Stroke(width = 1.5.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 6f)))
                )
                val gx = (t.lateralG / maxG).coerceIn(-1f, 1f) * r
                val gy = (-t.longitudinalG / maxG).coerceIn(-1f, 1f) * r
                val dotPt = Offset(c.x + gx, c.y + gy)
                val dotCol = if (isRough) BrakePedalRed else accent
                drawLine(dotCol.copy(alpha = 0.55f), c, dotPt, 2.dp.toPx(), StrokeCap.Round)
                drawCircle(dotCol, 5.5.dp.toPx(), dotPt)
            }
            Text(
                if (isRough) "JERK!" else "TAP RESET",
                color = if (isRough) BrakePedalRed else TextMuted,
                fontSize = 7.5.sp,
                fontWeight = FontWeight.ExtraBold,
                modifier = Modifier.align(Alignment.TopEnd)
            )
            Row(
                modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("LAT %.2fG".format(t.lateralG), color = TextMuted, fontSize = 8.sp, fontWeight = FontWeight.Bold)
                Text("LNG %.2fG".format(t.longitudinalG), color = TextMuted, fontSize = 8.sp, fontWeight = FontWeight.Bold)
                Text("PK %.2f".format(peakG), color = accent, fontSize = 8.sp, fontWeight = FontWeight.Black)
            }
        }

        // Passenger Satisfaction bar when in Coach mode or active bus job
        if (coachMode || t.passengerSatisfactionPct in 0..100) {
            val sat = t.passengerSatisfactionPct
            val hasSat = sat in 0..100
            val satCol = when {
                !hasSat -> TextMuted
                sat >= 75 -> ConnectedGreen
                sat >= 45 -> AmberWarn
                else -> BrakePedalRed
            }
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("PASSENGER SATISFACTION", color = TextMuted, fontSize = 8.5.sp, fontWeight = FontWeight.ExtraBold)
                    Text(if (hasSat) "$sat%" else "--%", color = satCol, fontSize = 10.sp, fontWeight = FontWeight.Black)
                }
                Box(Modifier.fillMaxWidth().height(7.dp).clip(RoundedCornerShape(3.5.dp)).background(CockpitBorder)) {
                    if (hasSat) {
                        Box(Modifier.fillMaxWidth((sat / 100f).coerceIn(0f, 1f)).fillMaxHeight().background(satCol))
                    }
                }
            }
        }

        // Compact Energy / Tanks + Damage footer
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .background(CockpitDeep)
                .border(1.dp, CockpitBorder, RoundedCornerShape(8.dp))
                .padding(horizontal = 8.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            MiniStat(if (isEv) "HV BATT" else "FUEL", "${t.fuelPercent}%", if (t.fuelPercent <= 15) BrakePedalRed else ConnectedGreen)
            if (isEv || t.hasNoAdblue) {
                val rng = if (useMph) (t.rangeKm * 0.621371f).roundToInt() else t.rangeKm
                val u = if (useMph) "mi" else "km"
                MiniStat("RANGE", if (t.rangeKm > 0) "$rng$u" else "--", VolvoIceBlue)
            } else {
                MiniStat("ADBLUE", "${t.adbluePercent}%", VolvoIceBlue)
            }
            MiniStat("DMG", "${t.truckDamagePct}%", if (t.truckDamagePct >= 15) AmberWarn else ConnectedGreen)
        }
    }
}

@Composable
private fun TruckPage(t: TruckTelemetryV2, brakeTempC: Float, speedDisplay: SpeedDisplayState, coachMode: Boolean, isEv: Boolean, accent: Color, modifier: Modifier) {
    val airFrac = (t.airPressureBar / 10f).coerceIn(0f, 1f)
    val airZones = listOf(
        Triple(0f, 0.2f, BrakePedalRed),
        Triple(0.2f, 0.45f, AmberWarn),
        Triple(0.45f, 1f, ConnectedGreen)
    )
    val brakeZones = listOf(
        Triple(0f, 0.555f, ConnectedGreen),
        Triple(0.555f, 0.778f, AmberWarn),
        Triple(0.778f, 1f, BrakePedalRed)
    )
    val none = listOf(Triple(0f, 1f, CockpitBorder))

    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(modifier = Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(modifier = Modifier.weight(3f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(modifier = Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ArcGauge("AIR PRESSURE", "%.1f bar".format(t.airPressureBar), airFrac, airZones, t.isLowAir || t.airPressureBar < 4.5f, Modifier.weight(1f).fillMaxHeight())
                    ArcGauge("BRAKE TEMP (EST.)", "%.0f\u00B0C".format(brakeTempC), (brakeTempC / 450f).coerceIn(0f, 1f), brakeZones, brakeTempC > 350f, Modifier.weight(1f).fillMaxHeight())
                    val cruiseVal = speedDisplay.cruise
                    val maxCruise = if (speedDisplay.useMph) 85f else 130f
                    ArcGauge("CRUISE SET", if (cruiseVal > 0) "$cruiseVal ${speedDisplay.unitLabel}" else "OFF", (cruiseVal / maxCruise).coerceIn(0f, 1f), none, false, Modifier.weight(1f).fillMaxHeight())
                }
                Row(modifier = Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val hasOil = t.oilTempC > 0
                    val hasWater = t.waterTempC > 0
                    val hasBatt = t.batteryVolts > 0.5f
                    val oilZones = listOf(Triple(0f, 0.72f, ConnectedGreen), Triple(0.72f, 0.88f, AmberWarn), Triple(0.88f, 1f, BrakePedalRed))
                    val waterZones = listOf(Triple(0f, 0.65f, ConnectedGreen), Triple(0.65f, 0.80f, AmberWarn), Triple(0.80f, 1f, BrakePedalRed))
                    val battZones = listOf(Triple(0f, 0.38f, BrakePedalRed), Triple(0.38f, 0.48f, AmberWarn), Triple(0.48f, 1f, ConnectedGreen))

                    if (isEv) {
                        val rng = if (speedDisplay.useMph) (t.rangeKm * 0.621371f).roundToInt() else t.rangeKm
                        val rngUnit = if (speedDisplay.useMph) "mi" else "km"
                        val pwrZones = listOf(Triple(0f, 0.35f, ConnectedGreen), Triple(0.35f, 0.78f, VolvoIceBlue), Triple(0.78f, 1f, AmberWarn))
                        ArcGauge(
                            "RANGE EST.",
                            if (t.rangeKm > 0) "$rng $rngUnit" else "\u2014",
                            if (t.rangeKm > 0) (t.rangeKm / 450f).coerceIn(0.05f, 1f) else null,
                            listOf(Triple(0f, 0.2f, BrakePedalRed), Triple(0.2f, 1f, ConnectedGreen)),
                            t.rangeKm in 1..45,
                            Modifier.weight(1f).fillMaxHeight()
                        )
                        val pwrFrac = ((t.motorPowerKw + 320f) / 870f).coerceIn(0f, 1f)
                        ArcGauge(
                            if (t.isRegenActive) "REGEN kW" else "DRIVE kW",
                            if (t.motorPowerKw < 0) "${t.motorPowerKw} kW" else "+${t.motorPowerKw} kW",
                            pwrFrac,
                            pwrZones,
                            false,
                            Modifier.weight(1f).fillMaxHeight()
                        )
                    } else {
                        ArcGauge(
                            "OIL TEMP",
                            if (hasOil) "${t.oilTempC}\u00B0C" else "\u2014",
                            if (hasOil) ((t.oilTempC - 40f) / 90f).coerceIn(0f, 1f) else null,
                            oilZones, t.oilTempC >= 115, Modifier.weight(1f).fillMaxHeight()
                        )
                        ArcGauge(
                            "WATER TEMP",
                            if (hasWater) "${t.waterTempC}\u00B0C" else "\u2014",
                            if (hasWater) ((t.waterTempC - 40f) / 80f).coerceIn(0f, 1f) else null,
                            waterZones, t.waterTempC >= 100, Modifier.weight(1f).fillMaxHeight()
                        )
                    }
                    ArcGauge(
                        if (isEv) "AUX 24V BATT" else "BATTERY",
                        if (hasBatt) "%.1f V".format(t.batteryVolts) else "\u2014",
                        if (hasBatt) ((t.batteryVolts - 18f) / 12f).coerceIn(0f, 1f) else null,
                        battZones, hasBatt && t.batteryVolts < 22.5f, Modifier.weight(1f).fillMaxHeight()
                    )
                }
            }
            DataCard(if (isEv) "HV BATTERY & REGEN" else "TANKS AND DAMAGE", Modifier.weight(2f).fillMaxHeight()) {
                Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
                    WaveTank(if (isEv) "HV BATT" else "FUEL", t.fuelPercent, ConnectedGreen, 15)
                    if (isEv) {
                        val regenPct = if (t.motorPowerKw < 0) ((-t.motorPowerKw) * 100 / 320).coerceIn(12, 100) else (t.retarderLevel * 25).coerceIn(0, 100)
                        WaveTank("REGEN", regenPct, VolvoIceBlue, -1)
                    } else if (!t.hasNoAdblue) {
                        WaveTank("ADBLUE", t.adbluePercent, VolvoIceBlue, 15)
                    } else {
                        val rngPct = (t.rangeKm * 100 / 900).coerceIn(0, 100)
                        WaveTank("RANGE", rngPct, VolvoIceBlue, 15)
                    }
                }
                val dmgTitle = when {
                    isEv && coachMode -> "EV COACH DAMAGE"
                    isEv -> "EV TRUCK DAMAGE"
                    coachMode -> "COACH DAMAGE"
                    else -> "TRUCK DAMAGE"
                }
                DamageBar(dmgTitle, t.truckDamagePct)
            }
        }
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Lamp("PARK LT", "low", (t.safetyFlags and (1 shl 6)) != 0, TextBright, Modifier.weight(1f))
            Lamp("LOW", "low", t.isLowBeams, ConnectedGreen, Modifier.weight(1f))
            Lamp("HIGH", "high", t.isHighBeams, VolvoIceBlue, Modifier.weight(1f))
            Lamp("BEACON", "beacon", t.isBeacons, AmberWarn, Modifier.weight(1f))
            Lamp("WIPERS", "wiper", t.isWipersActive, TextBright, Modifier.weight(1f))
            Lamp("PARK BRK", "park", t.isParkBrake, BrakePedalRed, Modifier.weight(1f))
            Lamp("DIFF", "lock", t.isDiffLock, AmberWarn, Modifier.weight(1f))
            Lamp("TRAILER", "trailer", (t.safetyFlags and 1) != 0, ConnectedGreen, Modifier.weight(1f))
        }
    }
}

@Composable
private fun ArcGauge(
    label: String,
    valueText: String,
    fraction: Float?,
    zones: List<Triple<Float, Float, Color>>,
    warn: Boolean,
    modifier: Modifier = Modifier
) {
    val reduceMotion = LocalReduceMotion.current
    val animated by animateFloatAsState(fraction ?: 0f, if (reduceMotion) tween(0) else tween(700, easing = FastOutSlowInEasing), label = "gaugeNeedle")
    val blinkAlpha = if (warn && !reduceMotion) {
        val blink = rememberInfiniteTransition(label = "gaugeWarn")
        blink.animateFloat(
            initialValue = 0.35f, targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(480, easing = FastOutSlowInEasing), RepeatMode.Reverse),
            label = "gaugeWarnAlpha"
        ).value
    } else 1f
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(CockpitTile)
            .border(1.dp, if (warn) BrakePedalRed else CockpitBorder, RoundedCornerShape(12.dp))
            .padding(6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Canvas(modifier = Modifier.size(width = 104.dp, height = 58.dp)) {
            val stroke = 7.dp.toPx()
            val r = size.width / 2f - stroke
            val c = Offset(size.width / 2f, size.height - 6.dp.toPx())
            val topLeft = Offset(c.x - r, c.y - r)
            val arcSize = Size(r * 2f, r * 2f)
            drawArc(color = CockpitBorder, startAngle = 180f, sweepAngle = 180f, useCenter = false, topLeft = topLeft, size = arcSize, style = Stroke(stroke))
            zones.forEach { (a, b, col) ->
                drawArc(color = col, startAngle = 180f + 180f * a, sweepAngle = 180f * (b - a), useCenter = false, topLeft = topLeft, size = arcSize, style = Stroke(stroke))
            }
            if (fraction != null) {
                val ang = Math.toRadians((180f + 180f * animated).toDouble())
                val len = r - 4.dp.toPx()
                val tip = Offset(c.x + len * cos(ang).toFloat(), c.y + len * sin(ang).toFloat())
                drawLine(TextBright, c, tip, 3.dp.toPx(), StrokeCap.Round)
                drawCircle(TextBright, 4.dp.toPx(), c)
            }
        }
        Text(
            text = valueText,
            color = if (warn) BrakePedalRed.copy(alpha = blinkAlpha) else TextBright,
            fontSize = 16.sp,
            fontWeight = FontWeight.Black
        )
        Text(label, color = TextMuted, fontSize = 8.5.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = 0.4.sp)
    }
}

@Composable
private fun WaveTank(label: String, percent: Int, color: Color, warnPercent: Int) {
    val reduceMotion = LocalReduceMotion.current
    val phase = if (!reduceMotion) {
        val t = rememberInfiniteTransition(label = "tankWave")
        t.animateFloat(
            initialValue = 0f,
            targetValue = (2.0 * Math.PI).toFloat(),
            animationSpec = infiniteRepeatable(tween(1400, easing = LinearEasing)),
            label = "tankPhase"
        ).value
    } else 0.7f
    val low = percent <= warnPercent
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(
            modifier = Modifier
                .size(width = 40.dp, height = 84.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(CockpitPanel)
                .border(2.dp, if (low) BrakePedalRed else CockpitBorder, RoundedCornerShape(10.dp))
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val level = size.height * (1f - percent.coerceIn(0, 100) / 100f)
                val amp = 3.dp.toPx()
                val path = Path().apply {
                    moveTo(0f, size.height)
                    lineTo(0f, level)
                    var x = 0f
                    while (x <= size.width) {
                        lineTo(x, level + amp * sin(phase + x / 12.dp.toPx()))
                        x += 2f
                    }
                    lineTo(size.width, level)
                    lineTo(size.width, size.height)
                    close()
                }
                drawPath(path, color.copy(alpha = 0.9f))
                val warnY = size.height * (1f - warnPercent / 100f)
                drawLine(AmberWarn, Offset(0f, warnY), Offset(size.width, warnY), 2.dp.toPx())
            }
        }
        Column {
            Text("$percent%", color = if (low) BrakePedalRed else TextBright, fontSize = 18.sp, fontWeight = FontWeight.Black)
            Text(label, color = TextMuted, fontSize = 9.sp, fontWeight = FontWeight.ExtraBold)
        }
    }
}

@Composable
private fun DamageBar(label: String, percent: Int) {
    val col = when {
        percent >= 50 -> BrakePedalRed
        percent >= 15 -> AmberWarn
        else -> ConnectedGreen
    }
    val grow by animateFloatAsState(percent.coerceIn(0, 100) / 100f, tween(900, easing = FastOutSlowInEasing), label = "damageGrow")
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, color = TextMuted, fontSize = 9.sp, fontWeight = FontWeight.ExtraBold)
            Text("$percent%", color = col, fontSize = 9.sp, fontWeight = FontWeight.ExtraBold)
        }
        Box(modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)).background(CockpitBorder)) {
            Box(modifier = Modifier.fillMaxWidth(grow).fillMaxHeight().background(col))
        }
        Text("Amber at 15%, red at 50%. Only total truck damage is sent today.", color = TextMuted, fontSize = 8.sp)
    }
}

@Composable
private fun Lamp(label: String, icon: String, on: Boolean, onColor: Color, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .height(36.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(if (on) onColor.copy(alpha = 0.16f) else CockpitTile)
            .border(1.dp, if (on) onColor else CockpitBorder, RoundedCornerShape(10.dp))
            .padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center
    ) {
        DIcon(icon, tint = if (on) onColor else TextMuted, modifier = Modifier.size(15.dp))
        Spacer(modifier = Modifier.width(4.dp))
        Text(label, color = if (on) onColor else TextMuted, fontSize = 8.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1)
    }
}
