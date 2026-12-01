package com.ets2controller.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import com.ets2controller.haptics.HapticCue
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ets2controller.ui.theme.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/** Ergonomic thumb-pedal mapping with bottom rest pad, top full-lock band, and optional relative drag. */
object PedalMath {
    fun mapAbsolutePosition(y: Float, height: Float, bottomPadFrac: Float = 0.10f, topSatFrac: Float = 0.12f): Float {
        if (height <= 1f) return 0f
        val normFromBottom = 1f - (y / height).coerceIn(0f, 1f)
        if (normFromBottom <= bottomPadFrac) return 0f
        if (normFromBottom >= 1f - topSatFrac) return 1f
        val activeSpan = (1f - bottomPadFrac - topSatFrac).coerceAtLeast(0.1f)
        val linear = ((normFromBottom - bottomPadFrac) / activeSpan).coerceIn(0f, 1f)
        return linear.pow(1.22f).coerceIn(0f, 1f)
    }

    fun mapRelativeDelta(startY: Float, currentY: Float, activeTravelPx: Float): Float {
        if (activeTravelPx <= 1f) return 0f
        val upDrag = (startY - currentY) / activeTravelPx
        return upDrag.coerceIn(0f, 1f).pow(1.15f)
    }
}

/** Visual state of a tile. Matches the classes used in the design canvas. */
enum class TS { NONE, BLINK, LATCHED, PULSE, GLOW, RIPPLE }

private val RoundTile = RoundedCornerShape(12.dp)

/** Breathing value shared by every blinking element. Static when Reduce Motion is enabled. */
@Composable
fun rememberBlink(): State<Float> {
    if (LocalReduceMotion.current) {
        return remember { mutableFloatStateOf(0.88f) }
    }
    val t = rememberInfiniteTransition(label = "blink")
    return t.animateFloat(
        initialValue = 0.25f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(420, easing = FastOutSlowInEasing), RepeatMode.Reverse),
        label = "blinkValue"
    )
}

/** Inward ripple that repeats while cruise is active. */
@Composable
private fun BoxScope.RippleRing(color: Color) {
    if (LocalReduceMotion.current) return
    val tr = rememberInfiniteTransition(label = "ring")
    val p by tr.animateFloat(0f, 1f, infiniteRepeatable(tween(1800, easing = LinearEasing)), label = "ringP")
    Canvas(Modifier.matchParentSize()) {
        val g = 10.dp.toPx() * p
        drawRoundRect(
            color.copy(alpha = (1f - p) * 0.8f), Offset(g, g),
            Size(size.width - 2f * g, size.height - 2f * g), CornerRadius(12.dp.toPx()), style = Stroke(2.dp.toPx())
        )
    }
}

/**
 * The design's button. Icon above a 9sp label.
 * - guarded = needs a hold of [holdMs] with a small ring in the corner (hazard, park, engine, trailer, setup)
 * - onPressChanged = momentary hold (horn)
 * - otherwise a tap that is cancelled if the thumb slides off before lifting
 */
@Composable
fun DTile(
    label: String,
    icon: String?,
    modifier: Modifier = Modifier,
    tint: Color = TextBright,
    borderTint: Color? = null,
    ts: TS = TS.NONE,
    guarded: Boolean = false,
    row: Boolean = false,
    iconSize: Dp = 20.dp,
    holdMs: Long = 400L,
    slideOffCancel: Boolean = true,
    onPressChanged: ((Boolean) -> Unit)? = null,
    onSwipeUp: (() -> Unit)? = null,
    onSwipeDown: (() -> Unit)? = null,
    flashKey: Any? = null,
    iconSlot: (@Composable () -> Unit)? = null,
    extra: @Composable BoxScope.() -> Unit = {},
    onTap: () -> Unit = {}
) {
    val playCue = LocalHapticCue.current
    val blink = LocalBlink.current
    val scope = rememberCoroutineScope()
    var pressed by remember { mutableStateOf(false) }
    var hold by remember { mutableFloatStateOf(0f) }
    val curTap by rememberUpdatedState(onTap)
    val curPress by rememberUpdatedState(onPressChanged)
    val curUp by rememberUpdatedState(onSwipeUp)
    val curDown by rememberUpdatedState(onSwipeDown)
    DisposableEffect(Unit) {
        onDispose {
            if (pressed) {
                pressed = false
                curPress?.invoke(false)
            }
        }
    }
    val reduceMotion = LocalReduceMotion.current
    val ripple = remember { Animatable(0f) }
    val flash: () -> Unit = {
        if (!reduceMotion) scope.launch { ripple.snapTo(0f); ripple.animateTo(1f, tween(340)) }
    }
    var firstKey by remember { mutableStateOf(true) }
    LaunchedEffect(flashKey, reduceMotion) {
        if (flashKey == null || reduceMotion) return@LaunchedEffect
        if (firstKey) { firstKey = false; return@LaunchedEffect }
        ripple.snapTo(0f)
        ripple.animateTo(1f, tween(520))
    }

    val accent = LocalAccent.current
    val live = when (ts) {
        TS.BLINK -> ConnectedGreen
        TS.LATCHED -> accent
        TS.PULSE -> BrakePedalRed
        TS.GLOW, TS.RIPPLE -> VolvoIceBlue
        TS.NONE -> null
    }
    val a = if (ts == TS.BLINK || ts == TS.PULSE || ts == TS.GLOW) blink.value else 1f
    val bg = when {
        ts == TS.PULSE -> BrakePedalRed.copy(alpha = 0.55f * blink.value)
        live != null -> live.copy(alpha = if (ts == TS.LATCHED) 0.14f else 0.18f * a + 0.04f)
        pressed -> accent.copy(alpha = 0.14f)
        else -> CockpitTile
    }
    val targetBd = when {
        pressed -> accent
        live != null -> live
        else -> borderTint ?: CockpitBorder
    }
    val bd by animateColorAsState(
        targetValue = targetBd,
        animationSpec = if (reduceMotion) tween(0) else tween(140),
        label = "tileBorderColor"
    )
    val fg = if (live != null && ts != TS.PULSE) live else tint
    val pressScale by animateFloatAsState(
        targetValue = if (pressed && !reduceMotion) 0.94f else 1f,
        animationSpec = spring(dampingRatio = 0.55f, stiffness = Spring.StiffnessMediumLow),
        label = "tilePressScale"
    )

    Box(
        modifier = modifier
            .graphicsLayer {
                scaleX = pressScale
                scaleY = pressScale
            }
            .semantics {
                contentDescription = label.ifBlank { icon ?: "Control" }
                role = Role.Button
            }
            .clip(RoundTile)
            .background(bg)
            .border(1.dp, bd, RoundTile)
            .pointerInput(guarded, holdMs, slideOffCancel) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    pressed = true
                    curPress?.invoke(true)
                    if (curPress == null) {
                        playCue(if (guarded) HapticCue.HOLD_PROGRESS else HapticCue.UI_TICK, 0.85f)
                    } else {
                        playCue(HapticCue.SWITCH_CLICK, 0.9f)
                    }
                    var fired = false
                    var cancelled = false
                    var lastProgressTick = 0
                    val job = if (guarded) scope.launch {
                        if (awaitHoldConfirm(holdMs) { prog ->
                                hold = prog
                                val step = when {
                                    prog >= 0.66f -> 2
                                    prog >= 0.33f -> 1
                                    else -> 0
                                }
                                if (step > lastProgressTick) {
                                    lastProgressTick = step
                                    playCue(HapticCue.HOLD_PROGRESS, 0.45f + step * 0.25f)
                                }
                            }) {
                            fired = true
                            playCue(HapticCue.HOLD_CONFIRM, 1.0f)
                            curTap()
                            flash()
                        }
                    } else null
                    val swipePx = 36.dp.toPx()
                    try {
                        while (true) {
                            val ev = awaitPointerEvent()
                            val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                            val p = ch.position
                            val inside = p.x >= 0f && p.y >= 0f && p.x <= size.width && p.y <= size.height
                            if (!inside && slideOffCancel && curPress == null) cancelled = true
                            if (!ch.pressed) {
                                val dy = p.y - down.position.y
                                val dx = p.x - down.position.x
                                if (!fired && !guarded && curPress == null) {
                                    when {
                                        curUp != null && dy < -swipePx && abs(dy) > abs(dx) -> { playCue(HapticCue.SWITCH_CLICK, 0.9f); curUp?.invoke(); flash() }
                                        curDown != null && dy > swipePx && abs(dy) > abs(dx) -> { playCue(HapticCue.SWITCH_CLICK, 0.9f); curDown?.invoke(); flash() }
                                        !cancelled && inside -> { curTap(); flash() }
                                        cancelled -> playCue(HapticCue.ACTION_CANCEL, 0.8f)
                                    }
                                } else if (guarded && !fired && cancelled) {
                                    playCue(HapticCue.ACTION_CANCEL, 0.8f)
                                }
                                break
                            }
                            ch.consume()
                        }
                    } finally {
                        job?.cancel()
                        hold = 0f
                        if (pressed) {
                            pressed = false
                            curPress?.invoke(false)
                        }
                    }
                }
            },
        contentAlignment = Alignment.Center
    ) {
        if (row) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (iconSlot != null) iconSlot() else if (icon != null) DIcon(icon, fg, Modifier.size(iconSize))
                Text(label.uppercase(), color = fg, fontSize = 13.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = 0.5.sp, maxLines = 1)
            }
        } else {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                if (iconSlot != null) iconSlot() else if (icon != null) DIcon(icon, fg, Modifier.size(iconSize))
                if (label.isNotEmpty()) Text(
                    label.uppercase(), color = fg, fontSize = 9.sp, lineHeight = 10.sp,
                    fontWeight = FontWeight.ExtraBold, letterSpacing = 0.4.sp, maxLines = 2, textAlign = TextAlign.Center
                )
            }
        }
        extra()
        Canvas(Modifier.matchParentSize()) {
            val r = ripple.value
            if (r > 0.001f && r < 0.999f) {
                drawCircle(fg.copy(alpha = (1f - r) * 0.30f), size.maxDimension * 0.75f * r, Offset(size.width / 2f, size.height / 2f))
            }
        }
        if (ts == TS.RIPPLE) RippleRing(fg)
        if (guarded) {
            Canvas(modifier = Modifier.align(Alignment.TopEnd).padding(5.dp).size(12.dp)) {
                val st = Stroke(width = 1.6.dp.toPx(), cap = StrokeCap.Round)
                if (hold > 0f) {
                    drawArc(CockpitBorder, 0f, 360f, false, style = st)
                    drawArc(accent, -90f, 360f * hold, false, style = st)
                } else {
                    drawArc(TextMuted, -90f, 270f, false, style = st)
                    drawCircle(TextMuted, 1.4.dp.toPx(), center)
                }
            }
        }
    }
}

/** Full-height analog pedal with zero-lag active drag, release spring, bottom rest pad, top full-lock zone & 25/50/75/100% detents. */
@Composable
fun DPedal(
    label: String,
    icon: String,
    color: Color,
    value: Float,
    modifier: Modifier = Modifier,
    dimmed: Boolean = false,
    hot: Boolean = false,
    relativeDrag: Boolean = false,
    labelSize: Int = 15,
    onChange: (Float) -> Unit
) {
    val curChange by rememberUpdatedState(onChange)
    val curRel by rememberUpdatedState(relativeDrag)
    val playCue = LocalHapticCue.current
    val blinkP = LocalBlink.current
    val reduceMotion = LocalReduceMotion.current
    var isDragging by remember { mutableStateOf(false) }
    val clampedTarget = value.coerceIn(0f, 1f)
    val releaseAnim by animateFloatAsState(
        targetValue = clampedTarget,
        animationSpec = if (reduceMotion || isDragging) tween(0) else tween(durationMillis = 65, easing = FastOutSlowInEasing),
        label = "pedalReleaseTrail"
    )
    val displayVal = if (isDragging) clampedTarget else releaseAnim
    val pct = (clampedTarget * 100f).roundToInt()

    Box(
        modifier = modifier
            .semantics { contentDescription = "$label pedal" }
            .clip(RoundedCornerShape(14.dp))
            .background(CockpitPanel)
            .border(1.dp, if (hot) Color(0xFFFF7A28).copy(alpha = 0.4f + 0.6f * blinkP.value) else if (dimmed) CockpitBorder else color, RoundedCornerShape(14.dp))
            .drawBehind {
                if (hot) drawRect(Brush.verticalGradient(listOf(Color.Transparent, Color(0xFFFF7A28).copy(alpha = 0.30f * blinkP.value))))
                // Eyes-free tactile travel scale marks (bottom rest pad, 25/50/75%, top full lock)
                val gridCol = CockpitBorderStrong.copy(alpha = 0.55f)
                listOf(0.25f, 0.50f, 0.75f).forEach { frac ->
                    val yMark = size.height * (1f - frac)
                    drawLine(gridCol, Offset(8.dp.toPx(), yMark), Offset(18.dp.toPx(), yMark), 1.2.dp.toPx(), StrokeCap.Round)
                    drawLine(gridCol, Offset(size.width - 18.dp.toPx(), yMark), Offset(size.width - 8.dp.toPx(), yMark), 1.2.dp.toPx(), StrokeCap.Round)
                }
                val h = size.height * displayVal
                if (h > 1f) {
                    drawRect(
                        Brush.verticalGradient(
                            colors = listOf(color.copy(alpha = if (dimmed) 0.16f else 0.46f), color.copy(alpha = if (dimmed) 0.06f else 0.22f)),
                            startY = size.height - h,
                            endY = size.height
                        ),
                        topLeft = Offset(0f, size.height - h),
                        size = Size(size.width, h)
                    )
                    drawLine(
                        color = color.copy(alpha = if (dimmed) 0.35f else 0.92f),
                        start = Offset(4.dp.toPx(), size.height - h),
                        end = Offset(size.width - 4.dp.toPx(), size.height - h),
                        strokeWidth = 2.dp.toPx(),
                        cap = StrokeCap.Round
                    )
                }
            }
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    isDragging = true
                    playCue(HapticCue.PEDAL_ENGAGE, 0.75f)
                    val travelPx = 88.dp.toPx().coerceAtLeast(size.height * 0.65f)
                    fun eval(y: Float): Float = if (curRel) {
                        PedalMath.mapRelativeDelta(down.position.y, y, travelPx)
                    } else {
                        PedalMath.mapAbsolutePosition(y, size.height.toFloat())
                    }
                    var lastNotch = -1
                    var hitMax = false
                    var peakSeen = 0f
                    fun emit(v: Float) {
                        if (v > peakSeen) peakSeen = v
                        curChange(v)
                        val notch = (v * 4f).toInt()
                        if (notch != lastNotch && notch > 0) {
                            lastNotch = notch
                            if (v >= 0.97f && !hitMax) {
                                hitMax = true
                                playCue(HapticCue.PEDAL_MAX, 0.95f)
                            } else {
                                playCue(HapticCue.PEDAL_NOTCH, 0.45f + notch * 0.14f)
                            }
                        } else if (notch == 0) {
                            lastNotch = 0
                            hitMax = false
                        }
                        if (hot && v > 0.35f) {
                            playCue(HapticCue.PEDAL_ABS_HOT, 0.8f)
                        }
                    }
                    emit(eval(down.position.y))
                    while (true) {
                        val ev = awaitPointerEvent()
                        val ch = ev.changes.firstOrNull { it.id == down.id }
                        if (ch == null || !ch.pressed) break
                        emit(eval(ch.position.y))
                        ch.consume()
                    }
                    isDragging = false
                    if (peakSeen > 0.25f) playCue(HapticCue.UI_TICK, 0.55f)
                    curChange(0f)
                }
            },
        contentAlignment = Alignment.BottomCenter
    ) {
        if (pct > 1 && !dimmed) {
            Text(
                text = "$pct%",
                color = color,
                fontSize = 10.sp,
                fontWeight = FontWeight.Black,
                modifier = Modifier.align(Alignment.TopEnd).padding(horizontal = 8.dp, vertical = 6.dp)
            )
        }
        Column(
            modifier = Modifier.padding(bottom = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            DIcon(icon, if (dimmed) TextMuted else color, Modifier.size(26.dp))
            Text(label, color = if (dimmed) TextMuted else color, fontSize = labelSize.sp, fontWeight = FontWeight.ExtraBold)
        }
    }
}

@Composable
fun DCard(modifier: Modifier = Modifier, borderColor: Color = CockpitBorder, content: @Composable BoxScope.() -> Unit) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(CockpitPanel)
            .border(1.dp, borderColor, RoundedCornerShape(14.dp)),
        content = content
    )
}

/** Four pips for the retarder level; animates glow and bounce-pop on activation. */
@Composable
fun DPips(level: Int, count: Int = 4, pipW: Dp = 10.dp) {
    val accent = LocalAccent.current
    val reduceMotion = LocalReduceMotion.current
    val glow = if (level > 0 && !reduceMotion) {
        val t = rememberInfiniteTransition(label = "pips")
        t.animateFloat(
            initialValue = 0f, targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(700, easing = LinearEasing), RepeatMode.Reverse),
            label = "pipGlow"
        ).value
    } else 1f

    Row(horizontalArrangement = Arrangement.spacedBy(if (pipW < 9.dp) 3.dp else 4.dp)) {
        for (i in 1..count) {
            val on = i <= level
            val pipScale by animateFloatAsState(
                targetValue = if (on) 1.0f else 0.86f,
                animationSpec = if (reduceMotion) tween(0) else spring(dampingRatio = 0.48f, stiffness = Spring.StiffnessMedium),
                label = "pipScale$i"
            )
            Box(
                modifier = Modifier
                    .graphicsLayer { scaleX = pipScale; scaleY = pipScale }
                    .size(width = pipW, height = 14.dp)
                    .clip(RoundedCornerShape(3.dp))
                    .background(if (on) accent.copy(alpha = 0.75f + 0.25f * glow) else CockpitBorder)
            )
        }
    }
}

/** Bouncing equalizer bars for the radio strip; animates only when radio is active. */
@Composable
fun DEq(active: Boolean) {
    val accent = LocalAccent.current
    val reduceMotion = LocalReduceMotion.current
    val phases: List<Float> = if (active && !reduceMotion) {
        val t = rememberInfiniteTransition(label = "eq")
        (0 until 5).map { i ->
            t.animateFloat(
                initialValue = 0.25f, targetValue = 1f,
                animationSpec = infiniteRepeatable(tween(520 + i * 70, easing = FastOutSlowInEasing), RepeatMode.Reverse),
                label = "eq$i"
            ).value
        }
    } else {
        listOf(0.28f, 0.45f, 0.32f, 0.50f, 0.28f)
    }

    Row(horizontalArrangement = Arrangement.spacedBy(3.dp), verticalAlignment = Alignment.Bottom, modifier = Modifier.height(20.dp)) {
        phases.forEach { p ->
            Box(
                modifier = Modifier
                    .width(4.dp)
                    .height((20f * (if (active) p else 0.25f)).dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(accent)
            )
        }
    }
}

@Composable
private fun rememberPeakHold(current: Float, reduceMotion: Boolean): Float {
    var peak by remember { mutableFloatStateOf(0f) }
    var holdUntilMs by remember { mutableLongStateOf(0L) }
    val curVal by rememberUpdatedState(current)
    SideEffect {
        val now = System.currentTimeMillis()
        if (current >= peak) {
            peak = current
            holdUntilMs = now + 650L
        } else if (now >= holdUntilMs) {
            peak = current
        }
    }
    LaunchedEffect(Unit) {
        while (true) {
            delay(80L)
            val now = System.currentTimeMillis()
            if (peak > curVal && now >= holdUntilMs) {
                peak = curVal
            }
        }
    }
    return animateFloatAsState(
        targetValue = peak,
        animationSpec = if (reduceMotion) tween(0) else tween(200, easing = FastOutSlowInEasing),
        label = "peakHold"
    ).value
}

/** Segmented LED RPM bar: 18 crisp cells (blue -> accent -> red) with 650ms peak-hold LED and shift flash. */
@Composable
fun DRpmBar(ratio: Float, modifier: Modifier = Modifier) {
    val accent = LocalAccent.current
    val blink = LocalBlink.current
    val reduceMotion = LocalReduceMotion.current
    val clamped = ratio.coerceIn(0f, 1f)
    val peakDisplay = rememberPeakHold(clamped, reduceMotion)

    Canvas(modifier = modifier.height(10.dp)) {
        val segCount = 18
        val gap = 3.dp.toPx()
        val segW = ((size.width - gap * (segCount - 1)) / segCount).coerceAtLeast(2f)
        val litCount = (clamped * segCount + 0.2f).toInt().coerceIn(0, segCount)
        val peakIdx = ((peakDisplay * segCount).toInt() - 1).coerceIn(-1, segCount - 1)
        val shiftFlash = if (clamped > 0.86f) (0.55f + 0.45f * blink.value) else 1f
        val r = CornerRadius(2.5.dp.toPx(), 2.5.dp.toPx())

        for (i in 0 until segCount) {
            val frac = (i + 1) / segCount.toFloat()
            val segColor = when {
                frac <= 0.70f -> VolvoIceBlue
                frac <= 0.86f -> accent
                else -> BrakePedalRed
            }
            val isLit = i < litCount
            val isPeak = !isLit && i == peakIdx && peakDisplay > 0.12f
            drawRoundRect(
                color = when {
                    isLit -> segColor.copy(alpha = if (frac > 0.86f) shiftFlash else 1f)
                    isPeak -> segColor.copy(alpha = 0.80f)
                    else -> CockpitDeep
                },
                topLeft = Offset(i * (segW + gap), 0f),
                size = Size(segW, size.height),
                cornerRadius = r
            )
        }
    }
}

/** Bidirectional EV power/regen bar with peak hold & directional regen shimmer. */
@Composable
fun DEvPowerBar(powerKw: Int, isRegen: Boolean, modifier: Modifier = Modifier) {
    val accent = LocalAccent.current
    val blink = LocalBlink.current
    val reduceMotion = LocalReduceMotion.current
    val regenFrac = if (powerKw < 0) ((-powerKw) / 320f).coerceIn(0f, 1f) else 0f
    val driveFrac = if (powerKw > 0) (powerKw / 550f).coerceIn(0f, 1f) else 0f
    val peakDisplay = rememberPeakHold(driveFrac, reduceMotion)
    val regenWaveIdx = if (isRegen && !reduceMotion) {
        val tr = rememberInfiniteTransition(label = "regenWave")
        tr.animateFloat(0f, 6f, infiniteRepeatable(tween(520, easing = LinearEasing)), label = "regenStep").value.toInt()
    } else -1

    Canvas(modifier = modifier.height(10.dp)) {
        val leftCells = 6
        val rightCells = 12
        val totalCells = leftCells + rightCells
        val gap = 3.dp.toPx()
        val segW = ((size.width - gap * (totalCells - 1)) / totalCells).coerceAtLeast(2f)
        val r = CornerRadius(2.5.dp.toPx(), 2.5.dp.toPx())
        val litLeft = (regenFrac * leftCells + 0.15f).toInt().coerceIn(0, leftCells)
        val litRight = (driveFrac * rightCells + 0.15f).toInt().coerceIn(0, rightCells)
        val peakRightIdx = ((peakDisplay * rightCells).toInt() - 1).coerceIn(-1, rightCells - 1)

        for (i in 0 until leftCells) {
            val distFromZero = leftCells - 1 - i
            val isLit = distFromZero < litLeft
            val waveLit = isLit && regenWaveIdx >= 0 && (distFromZero == regenWaveIdx % leftCells)
            val pulseAlpha = if (waveLit) 1.0f else if (isRegen) (0.72f + 0.28f * blink.value) else 0.9f
            drawRoundRect(
                color = if (isLit) ConnectedGreen.copy(alpha = pulseAlpha) else CockpitDeep,
                topLeft = Offset(i * (segW + gap), 0f),
                size = Size(segW, size.height),
                cornerRadius = r
            )
        }
        val dividerX = leftCells * (segW + gap) - gap * 0.5f
        drawLine(TextMuted.copy(alpha = 0.7f), Offset(dividerX, -1f), Offset(dividerX, size.height + 1f), 1.5.dp.toPx())

        for (j in 0 until rightCells) {
            val idx = leftCells + j
            val frac = (j + 1) / rightCells.toFloat()
            val col = when {
                frac <= 0.65f -> VolvoIceBlue
                frac <= 0.88f -> accent
                else -> ScaniaAmber
            }
            val isLit = j < litRight
            val isPeak = !isLit && j == peakRightIdx && peakDisplay > 0.12f
            drawRoundRect(
                color = when {
                    isLit -> col
                    isPeak -> col.copy(alpha = 0.78f)
                    else -> CockpitDeep
                },
                topLeft = Offset(idx * (segW + gap), 0f),
                size = Size(segW, size.height),
                cornerRadius = r
            )
        }
    }
}

/** Full-screen peripheral edge glows for eyes-free awareness: blinkers, redline/overspeed vignette, cruise line, active brake bloom. */
@Composable
fun DAlertOverlays(
    left: Boolean,
    right: Boolean,
    redline: Boolean,
    cruise: Boolean,
    emergency: Boolean,
    brake: Float = 0f,
    brakeProvider: () -> Float = { brake },
    overspeed: Boolean = false,
    lowEnergyWarn: Boolean = false
) {
    val blink = LocalBlink.current
    val a = blink.value
    val reduceMotion = LocalReduceMotion.current
    val stripe = if (emergency && !reduceMotion) {
        val stripeTr = rememberInfiniteTransition(label = "stripes")
        stripeTr.animateFloat(0f, 1f, infiniteRepeatable(tween(800, easing = LinearEasing)), label = "stripePhase").value
    } else 0f

    Canvas(modifier = Modifier.fillMaxSize()) {
        val brk = brakeProvider()
        val w = 96.dp.toPx()
        if (left) drawRect(Brush.horizontalGradient(listOf(ConnectedGreen.copy(alpha = 0.60f * a), Color.Transparent), 0f, w), size = Size(w, size.height))
        if (right) drawRect(
            Brush.horizontalGradient(listOf(Color.Transparent, ConnectedGreen.copy(alpha = 0.60f * a)), size.width - w, size.width),
            topLeft = Offset(size.width - w, 0f), size = Size(w, size.height)
        )
        if (redline || overspeed) {
            val e = 74.dp.toPx()
            val c = (if (redline) BrakePedalRed else ScaniaAmber).copy(alpha = if (redline) 0.62f * a else 0.42f * a)
            drawRect(Brush.verticalGradient(listOf(c, Color.Transparent), 0f, e), size = Size(size.width, e))
            drawRect(Brush.verticalGradient(listOf(Color.Transparent, c), size.height - e, size.height), topLeft = Offset(0f, size.height - e), size = Size(size.width, e))
            drawRect(Brush.horizontalGradient(listOf(c, Color.Transparent), 0f, e), size = Size(e, size.height))
            drawRect(Brush.horizontalGradient(listOf(Color.Transparent, c), size.width - e, size.width), topLeft = Offset(size.width - e, 0f), size = Size(e, size.height))
        }
        if (lowEnergyWarn) {
            val e = 46.dp.toPx()
            drawRect(Brush.verticalGradient(listOf(ScaniaAmber.copy(alpha = 0.35f * a), Color.Transparent), 0f, e), size = Size(size.width, e))
        }
        if (brk > 0.20f) {
            val bh = 74.dp.toPx()
            drawRect(
                Brush.verticalGradient(listOf(Color.Transparent, BrakePedalRed.copy(alpha = 0.34f * brk)), size.height - bh, size.height),
                topLeft = Offset(0f, size.height - bh), size = Size(size.width, bh)
            )
        }
        if (cruise) drawRect(VolvoIceBlue.copy(alpha = 0.60f + 0.40f * a), size = Size(size.width, 3.5.dp.toPx()))
        if (emergency) {
            val h = 14.dp.toPx()
            var x = -h + stripe * h
            while (x < size.width) {
                drawRect(BrakePedalRed.copy(alpha = 0.9f), Offset(x, size.height - h), Size(h / 2f, h))
                x += h
            }
        }
    }
}

/** Thin pill used for the dash banner. */
@Composable
fun DChip(text: String, icon: String?, color: Color, pulse: Boolean) {
    val blink = LocalBlink.current
    val bg = if (pulse) color.copy(alpha = 0.55f * blink.value) else color.copy(alpha = 0.16f)
    Row(
        modifier = Modifier
            .height(24.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(bg)
            .border(1.dp, color, RoundedCornerShape(12.dp))
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        if (icon != null) DIcon(icon, if (pulse) TextBright else color, Modifier.size(13.dp), 2f)
        Text(text.uppercase(), color = if (pulse) TextBright else color, fontSize = 9.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = 0.5.sp, maxLines = 1)
    }
}

private suspend fun awaitHoldConfirm(holdMs: Long, onProgress: (Float) -> Unit): Boolean {
    val duration = holdMs.coerceAtLeast(1L).toFloat()
    val startMs = withFrameMillis { it }
    while (true) {
        val dt = withFrameMillis { it } - startMs
        onProgress((dt / duration).coerceIn(0f, 1f))
        if (dt >= holdMs) {
            onProgress(0f)
            return true
        }
    }
}

/** Wheel angle button in the dash: tap to zero immediately, hold to charge & engage Regrip Clutch. */
@Composable
fun DWheelCenter(
    angleDeg: Float = 0f,
    centered: Boolean = false,
    drift: Boolean = false,
    stageLabel: String = "CENTER",
    holdMs: Long,
    onCenter: () -> Unit,
    modifier: Modifier = Modifier,
    isClutchActive: Boolean = false,
    onRegripClutch: (Boolean) -> Unit = {},
    angleProvider: (() -> Float)? = null,
    steerNorm: Float = 0f,
    steerNormProvider: (() -> Float)? = null,
    isGyroMode: Boolean = true,
    speedKmh: Float = 0f
) {
    val playCue = LocalHapticCue.current
    val blink = LocalBlink.current
    val accent = LocalAccent.current
    val scope = rememberCoroutineScope()
    val curCenter by rememberUpdatedState(onCenter)
    val curClutch by rememberUpdatedState(onRegripClutch)

    var polledAngle by remember { mutableFloatStateOf(angleProvider?.invoke() ?: angleDeg) }
    var polledNorm by remember { mutableFloatStateOf(steerNormProvider?.invoke() ?: steerNorm) }
    LaunchedEffect(angleProvider, steerNormProvider) {
        if (angleProvider == null && steerNormProvider == null) return@LaunchedEffect
        while (true) {
            withFrameMillis {
                angleProvider?.let {
                    val v = it()
                    if (abs(v - polledAngle) >= 0.15f) polledAngle = v
                }
                steerNormProvider?.let {
                    val n = it()
                    if (abs(n - polledNorm) >= 0.004f) polledNorm = n
                }
            }
        }
    }

    val liveAngle = if (angleProvider != null) polledAngle else angleDeg
    val liveNorm = if (steerNormProvider != null) polledNorm else if (steerNorm != 0f) steerNorm else (liveAngle / 45f).coerceIn(-1f, 1f)
    val isCenteredNow = if (angleProvider != null) abs(liveAngle) < 1.2f else centered
    val isDriftNow = if (angleProvider != null) {
        isGyroMode && speedKmh > 35f && abs(liveAngle) in 4f..14f && stageLabel == "CENTER"
    } else drift
    val effectiveLabel = if (isDriftNow) "DRIFT?" else stageLabel
    val regripDelayMs = (holdMs * 0.65f).roundToLong().coerceIn(160L, 420L)
    var regripHoldProgress by remember { mutableFloatStateOf(0f) }

    val ringColor = when {
        isClutchActive -> VolvoIceBlue
        isDriftNow -> accent
        isCenteredNow -> ConnectedGreen
        else -> CockpitBorder
    }
    Box(
        modifier = modifier
            .semantics {
                contentDescription = "Steering angle %+.1f degrees, tap to zero, hold for regrip clutch".format(liveAngle)
                role = Role.Button
            }
            .clip(RoundedCornerShape(14.dp))
            .background(if (isClutchActive) VolvoIceBlue.copy(alpha = 0.16f) else CockpitDeep)
            .border(1.dp, if (isClutchActive) VolvoIceBlue else CockpitBorder, RoundedCornerShape(14.dp))
            .pointerInput(regripDelayMs) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    var clutchEngaged = false
                    val clutchJob = scope.launch {
                        val startMs = withFrameMillis { it }
                        while (true) {
                            val dt = withFrameMillis { it } - startMs
                            if (dt > 55L) {
                                regripHoldProgress = ((dt - 55L) / (regripDelayMs - 55L).coerceAtLeast(1L).toFloat()).coerceIn(0f, 1f)
                            }
                            if (dt >= regripDelayMs) break
                        }
                        regripHoldProgress = 0f
                        clutchEngaged = true
                        playCue(HapticCue.SWITCH_CLICK, 0.95f)
                        curClutch(true)
                    }
                    while (true) {
                        val ev = awaitPointerEvent()
                        val ch = ev.changes.firstOrNull { it.id == down.id }
                        if (ch == null || !ch.pressed) break
                        ch.consume()
                    }
                    clutchJob.cancel()
                    regripHoldProgress = 0f
                    if (clutchEngaged) {
                        playCue(HapticCue.HOLD_CONFIRM, 0.9f)
                        curClutch(false)
                    } else {
                        playCue(HapticCue.STEER_CENTER, 1.0f)
                        curCenter()
                    }
                }
            },
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically)
        ) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .border(2.dp, if (isDriftNow || isCenteredNow) ringColor.copy(alpha = 0.4f + 0.6f * blink.value) else ringColor, CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Canvas(modifier = Modifier.size(32.dp)) {
                    val arcSweep = (liveNorm.coerceIn(-1f, 1f) * 135f)
                    if (abs(arcSweep) > 1.5f) {
                        val pad = 2.dp.toPx()
                        drawArc(
                            color = accent.copy(alpha = 0.90f),
                            startAngle = -90f,
                            sweepAngle = arcSweep,
                            useCenter = false,
                            topLeft = Offset(pad, pad),
                            size = Size(size.width - pad * 2f, size.height - pad * 2f),
                            style = Stroke(width = 2.5.dp.toPx(), cap = StrokeCap.Round)
                        )
                    }
                    rotate(liveAngle.coerceIn(-540f, 540f)) {
                        val c = Offset(size.width / 2f, size.height / 2f)
                        val st = Stroke(width = 2.4.dp.toPx(), cap = StrokeCap.Round)
                        drawCircle(TextMuted, size.width * 0.29f, c, style = st)
                        drawLine(TextMuted, Offset(size.width * 0.22f, c.y), Offset(size.width * 0.78f, c.y), 2.4.dp.toPx(), StrokeCap.Round)
                        drawLine(TextMuted, c, Offset(c.x, size.height * 0.78f), 2.4.dp.toPx(), StrokeCap.Round)
                        drawCircle(accent, 2.2.dp.toPx(), Offset(c.x, size.height * 0.21f))
                    }
                }
            }
            Text("%+.1f\u00B0".format(liveAngle), color = TextBright, fontSize = 10.sp, lineHeight = 11.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                val activeCol = if (isClutchActive) VolvoIceBlue else if (isDriftNow) accent else TextMuted
                DIcon("center", activeCol, Modifier.size(10.dp), 2f)
                Text(if (isClutchActive) "REGRIP" else effectiveLabel, color = activeCol, fontSize = 8.5.sp, lineHeight = 10.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1)
            }
        }
        // Only show Regrip Clutch hold/latched ring while holding or engaged — never an idle hold-not-tap badge on tap-to-zero CENTER.
        if (isClutchActive || regripHoldProgress > 0f) {
            Canvas(modifier = Modifier.align(Alignment.TopEnd).padding(5.dp).size(10.dp)) {
                val st = Stroke(width = 1.6.dp.toPx(), cap = StrokeCap.Round)
                if (isClutchActive) {
                    drawArc(VolvoIceBlue, 0f, 360f, false, style = st)
                } else {
                    drawArc(CockpitBorder, 0f, 360f, false, style = st)
                    drawArc(VolvoIceBlue, -90f, 360f * regripHoldProgress, false, style = st)
                }
            }
        }
    }
}
