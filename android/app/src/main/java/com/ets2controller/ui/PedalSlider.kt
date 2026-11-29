package com.ets2controller.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ets2controller.haptics.HapticCue
import com.ets2controller.ui.theme.CockpitBorder
import com.ets2controller.ui.theme.CockpitPanel

@Composable
fun PedalSlider(
    label: String,
    activeColor: Color,
    value: Float,
    onValueChange: (Float) -> Unit,
    onDoubleTap: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val playCue = LocalHapticCue.current
    var sliderSize by remember { mutableStateOf(IntSize.Zero) }
    var lastStep by remember { mutableIntStateOf(0) }
    var hitMax by remember { mutableStateOf(false) }
    var lastTapTimeMs by remember { mutableLongStateOf(0L) }

    // Smooth visual animation
    val animatedValue by animateFloatAsState(
        targetValue = value,
        animationSpec = tween(durationMillis = 30),
        label = "pedal_anim"
    )

    fun calculateValue(y: Float) {
        if (sliderSize.height <= 0) return
        val rawNorm = 1.0f - (y / sliderSize.height.toFloat()).coerceIn(0f, 1f)
        // 6% bottom resting deadzone + 6% top full-lock margin so 100% is easy to hold
        val result = ((rawNorm - 0.06f) / 0.88f).coerceIn(0.0f, 1.0f)

        // Haptic feedback at 25%, 50%, 75%, 100%
        val step = (result * 4).toInt()
        if (step != lastStep && step > 0) {
            lastStep = step
            if (result >= 0.97f && !hitMax) {
                hitMax = true
                playCue(HapticCue.PEDAL_MAX, 0.95f)
            } else {
                playCue(HapticCue.PEDAL_NOTCH, 0.45f + step * 0.14f)
            }
        } else if (step == 0) {
            lastStep = 0
            hitMax = false
        }

        onValueChange(result)
    }

    Column(
        modifier = modifier
            .height(185.dp)
            .width(76.dp)
            .padding(vertical = 2.dp, horizontal = 2.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // Percentage readout
        Text(
            text = "${(value * 100).toInt()}%",
            color = if (value > 0.05f) activeColor else Color.Gray,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold
        )

        Spacer(modifier = Modifier.height(4.dp))

        // Vertical pedal track with atomic single-pass gesture listener
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(CockpitPanel)
                .border(2.dp, if (value > 0.05f) activeColor.copy(alpha = 0.6f) else CockpitBorder, RoundedCornerShape(12.dp))
                .onSizeChanged { sliderSize = it }
                .pointerInput(Unit) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        playCue(HapticCue.PEDAL_ENGAGE, 0.7f)
                        calculateValue(down.position.y)

                        // Check double tap (e.g. gas double tap triggers cruise control)
                        val nowMs = System.currentTimeMillis()
                        // Only trigger double-tap if tapped in the lower half of the pedal
                        if (nowMs - lastTapTimeMs < 300L && down.position.y > sliderSize.height * 0.4f) {
                            playCue(HapticCue.HOLD_CONFIRM, 0.9f)
                            onDoubleTap?.invoke()
                            lastTapTimeMs = 0L
                        } else {
                            lastTapTimeMs = nowMs
                        }

                        // Fluid single-pass drag tracking loop until finger lifts or is canceled
                        while (true) {
                            val event = awaitPointerEvent()
                            val pointerChange = event.changes.firstOrNull { it.id == down.id }
                            if (pointerChange == null || !pointerChange.pressed) {
                                break
                            }
                            pointerChange.consume()
                            calculateValue(pointerChange.position.y)
                        }

                        // Return-to-center spring back to 0.0
                        onValueChange(0.0f)
                        lastStep = 0
                    }
                }
        ) {
            // Fill level rising from bottom to top
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .fillMaxHeight(animatedValue)
                    .align(Alignment.BottomCenter)
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(activeColor, activeColor.copy(alpha = 0.5f))
                        )
                    )
            )

            // Tread grips on pedal surface (realistic ribbed texture)
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(vertical = 12.dp),
                verticalArrangement = Arrangement.SpaceEvenly,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                repeat(7) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(0.6f)
                            .height(3.dp)
                            .background(Color.White.copy(alpha = 0.15f), RoundedCornerShape(2.dp))
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(4.dp))

        // Pedal name label
        Text(
            text = label,
            color = activeColor,
            fontSize = 13.sp,
            fontWeight = FontWeight.Black
        )
    }
}
