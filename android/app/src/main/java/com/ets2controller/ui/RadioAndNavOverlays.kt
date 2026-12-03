package com.ets2controller.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ets2controller.haptics.HapticCue
import com.ets2controller.network.MouseActions
import com.ets2controller.network.RadioStation
import com.ets2controller.network.UiNavCommand
import com.ets2controller.ui.theme.*
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Scrollable Cab Radio browser backed by ETS2's live_streams.sii catalog.
 * Supports both in-drive ETS2 radio controls (WAKE + holdable VOL +/- + step) and
 * Media3 ExoPlayer direct phone streaming with ICY track metadata.
 */
@Composable
fun DRadioOverlay(
    stations: List<RadioStation>,
    accent: Color,
    usePhoneStream: Boolean,
    ets2Playing: Boolean,
    ets2Index: Int,
    streamPlaying: Boolean,
    streamBuffering: Boolean,
    streamStation: RadioStation?,
    streamError: String?,
    streamVolume: Float,
    onToggleMode: (Boolean) -> Unit,
    onSelectStation: (RadioStation) -> Unit,
    onPrev: () -> Unit,
    onPlayPause: () -> Unit,
    onNext: () -> Unit,
    onEts2VolDown: () -> Unit,
    onEts2VolUp: () -> Unit,
    onEts2Fav: () -> Unit,
    onOpenEts2RadioScreen: () -> Unit,
    onStreamVolumeChange: (Float) -> Unit,
    onRequestSync: () -> Unit,
    onDismiss: () -> Unit,
    streamNowPlaying: String? = null,
    onHoldVolume: (Int, Boolean) -> Unit = { _, _ -> },
    onWakeEts2Radio: () -> Unit = {}
) {
    val layoutDir = LocalLayoutDirection.current
    val safe = WindowInsets.safeDrawing.asPaddingValues()
    val hPad = maxOf(14.dp, safe.calculateLeftPadding(layoutDir), safe.calculateRightPadding(layoutDir))
    val vPad = maxOf(8.dp, safe.calculateTopPadding(), safe.calculateBottomPadding())

    var query by remember { mutableStateOf("") }
    var favOnly by remember { mutableStateOf(false) }

    val filtered = remember(stations, query, favOnly) {
        val q = query.trim().lowercase()
        stations.filter { st ->
            (!favOnly || st.isFavorite) &&
                (q.isEmpty() || st.name.lowercase().contains(q) || st.genre.lowercase().contains(q) || st.country.lowercase().contains(q))
        }
    }
    val activeIdx = if (usePhoneStream) streamStation?.index ?: -1 else ets2Index
    val isPlayingNow = if (usePhoneStream) streamPlaying else ets2Playing

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(DarkBackground)
            .pointerInput(Unit) { detectTapGestures { } }
            .padding(start = hPad, end = hPad, top = vPad, bottom = vPad),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text("Cab Radio", color = TextBright, fontSize = 17.sp, fontWeight = FontWeight.Bold)
            ModePillPair(
                left = "ETS2 RADIO",
                right = "PHONE STREAM",
                rightSelected = usePhoneStream,
                accent = accent,
                onSelect = onToggleMode
            )
            Box(
                modifier = Modifier
                    .height(30.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(if (favOnly) accent else CockpitPanel)
                    .border(1.dp, if (favOnly) accent else CockpitBorder, RoundedCornerShape(8.dp))
                    .clickable { favOnly = !favOnly }
                    .padding(horizontal = 10.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    if (favOnly) "\u2605 Favs" else "${stations.size} synced",
                    color = if (favOnly) DarkBackground else TextBright,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold
                )
            }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(30.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(CockpitDeep)
                    .border(1.dp, CockpitBorder, RoundedCornerShape(8.dp))
                    .padding(horizontal = 10.dp),
                contentAlignment = Alignment.CenterStart
            ) {
                if (query.isEmpty()) {
                    Text("Search station, genre, country...", color = TextMuted, fontSize = 11.sp, maxLines = 1)
                }
                BasicTextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    textStyle = TextStyle(color = TextBright, fontSize = 11.sp, fontWeight = FontWeight.Medium),
                    cursorBrush = SolidColor(accent),
                    modifier = Modifier.fillMaxWidth()
                )
            }
            Box(
                modifier = Modifier
                    .height(30.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(CockpitPanel)
                    .border(1.dp, CockpitBorder, RoundedCornerShape(8.dp))
                    .clickable { onRequestSync() }
                    .padding(horizontal = 10.dp),
                contentAlignment = Alignment.Center
            ) {
                Text("Sync", color = TextBright, fontSize = 10.sp, fontWeight = FontWeight.Bold)
            }
            Text(
                "\u2715 Close",
                color = BrakePedalRed,
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .clickable { onDismiss() }
                    .padding(horizontal = 10.dp, vertical = 6.dp)
            )
        }

        // Station list
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(CockpitDeep)
                .border(1.dp, CockpitBorder, RoundedCornerShape(12.dp))
                .padding(6.dp)
        ) {
            if (filtered.isEmpty()) {
                Column(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        if (stations.isEmpty()) "No stations synced yet from ETS2 live_streams.sii"
                        else "No matching stations for \"$query\"",
                        color = TextMuted,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium
                    )
                    if (stations.isEmpty()) {
                        Spacer(Modifier.height(8.dp))
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(accent)
                                .clickable { onRequestSync() }
                                .padding(horizontal = 14.dp, vertical = 7.dp)
                        ) {
                            Text("Sync ETS2 Stations", color = DarkBackground, fontSize = 11.sp, fontWeight = FontWeight.ExtraBold)
                        }
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    items(filtered, key = { it.index }) { st ->
                        val active = st.index == activeIdx
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(40.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (active) accent.copy(alpha = 0.16f) else CockpitPanel)
                                .border(1.dp, if (active) accent else CockpitBorder, RoundedCornerShape(8.dp))
                                .clickable { onSelectStation(st) }
                                .padding(horizontal = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text(
                                "${st.index + 1}",
                                color = if (active) accent else TextMuted,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.width(28.dp)
                            )
                            Text(
                                st.name,
                                color = if (active) TextBright else TextBright.copy(alpha = 0.92f),
                                fontSize = 12.sp,
                                fontWeight = if (active) FontWeight.ExtraBold else FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            Text(
                                "${st.genre} \u00B7 ${st.country} \u00B7 ${st.bitrate}k",
                                color = TextMuted,
                                fontSize = 10.sp,
                                maxLines = 1
                            )
                            if (st.isFavorite) {
                                Text("\u2605", color = accent, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                            }
                            if (active) {
                                DEq(isPlayingNow)
                            }
                        }
                    }
                }
            }
        }

        if (usePhoneStream && !streamNowPlaying.isNullOrBlank()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(CockpitPanel)
                    .border(1.dp, accent.copy(alpha = 0.35f), RoundedCornerShape(8.dp))
                    .padding(horizontal = 10.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                DIcon("volume", accent, Modifier.size(13.dp))
                Text("NOW PLAYING:", color = accent, fontSize = 9.5.sp, fontWeight = FontWeight.ExtraBold)
                Text(streamNowPlaying, color = TextBright, fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }

        // Bottom player & volume controls bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(CockpitPanel)
                .border(1.dp, CockpitBorder, RoundedCornerShape(12.dp))
                .padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            SmallActionPill(icon = "prev", label = "", tint = TextBright, onClick = onPrev)
            SmallActionPill(
                icon = if (isPlayingNow) "pause" else "play",
                label = if (streamBuffering && usePhoneStream) "BUFF..." else if (isPlayingNow) "PAUSE" else "PLAY",
                tint = DarkBackground,
                bg = accent,
                onClick = onPlayPause
            )
            SmallActionPill(icon = "next", label = "", tint = TextBright, onClick = onNext)

            if (usePhoneStream) {
                DIcon("volume", accent, Modifier.size(16.dp))
                Slider(
                    value = streamVolume,
                    onValueChange = onStreamVolumeChange,
                    modifier = Modifier.weight(1f),
                    colors = SliderDefaults.colors(
                        thumbColor = accent,
                        activeTrackColor = accent,
                        inactiveTrackColor = CockpitDeep
                    )
                )
                Text("${(streamVolume * 100).roundToInt()}%", color = accent, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                if (streamError != null) {
                    Text(streamError, color = BrakePedalRed, fontSize = 10.sp, maxLines = 1)
                }
            } else {
                Spacer(Modifier.width(2.dp))
                HoldActionPill(icon = "minus", label = "VOL -", tint = TextBright, onHold = { h -> onHoldVolume(62, h) }, onTap = onEts2VolDown)
                HoldActionPill(icon = "plus", label = "VOL +", tint = TextBright, onHold = { h -> onHoldVolume(61, h) }, onTap = onEts2VolUp)
                SmallActionPill(icon = "star", label = "FAV", tint = accent, onClick = onEts2Fav)
                Text(
                    "PREV/NEXT: \u2605 FAVS \u00B7 TAP ANY: PHONE",
                    color = TextMuted,
                    fontSize = 8.5.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1
                )
                Spacer(Modifier.weight(1f))
                SmallActionPill(icon = "play", label = "WAKE ETS2", tint = DarkBackground, bg = ConnectedGreen, onClick = onWakeEts2Radio)
                SmallActionPill(icon = "list", label = "ETS2 UI", tint = TextMuted, onClick = onOpenEts2RadioScreen)
            }
        }
    }
}

/**
 * UI Navigation & Trackpad modal:
 * - Adapts layout order to TRUCK vs COACH toggle (1-tap toggle in header)
 * - Prominent BUS STOP: DROP OFF / DRIVE button (16:9 calibrated)
 * - Trailer Delivery Options 1-3 + Confirm
 * - D-PAD <-> TRACKPAD switcher (relative cursor move, tap-to-click, L/R click, wheel scroll)
 */
@Composable
fun DUiNavOverlay(
    accent: Color,
    onUiCommand: (Byte) -> Unit,
    onDismiss: () -> Unit,
    coachMode: Boolean = false,
    hasBusJob: Boolean = false,
    isCoachSupportedByGame: Boolean = true,
    isClassicUiGame: Boolean = false,
    onToggleCoachMode: (Boolean) -> Unit = {},
    onMouseCommand: (dx: Int, dy: Int, actions: Int) -> Unit = { _, _, _ -> },
    onQuickBit: (Int) -> Unit = {}
) {
    val playCue = LocalHapticCue.current
    val reduceMotion = LocalReduceMotion.current
    val layoutDir = LocalLayoutDirection.current
    val safe = WindowInsets.safeDrawing.asPaddingValues()
    val hPad = maxOf(14.dp, safe.calculateLeftPadding(layoutDir), safe.calculateRightPadding(layoutDir))
    val vPad = maxOf(8.dp, safe.calculateTopPadding(), safe.calculateBottomPadding())
    var selectedDelivery by remember { mutableIntStateOf(0) }
    var useTrackpad by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(DarkBackground)
            .pointerInput(Unit) { detectTapGestures { } }
            .padding(start = hPad, end = hPad, top = vPad, bottom = vPad),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Menu & Trackpad", color = TextBright, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                ModePillPair(
                    left = "TRUCK",
                    right = "COACH",
                    rightSelected = coachMode,
                    accent = accent,
                    onSelect = onToggleCoachMode
                )
                if (!isCoachSupportedByGame) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(ScaniaAmber.copy(alpha = 0.16f))
                            .border(1.dp, ScaniaAmber.copy(alpha = 0.55f), RoundedCornerShape(6.dp))
                            .padding(horizontal = 6.dp, vertical = 3.dp)
                    ) {
                        Text(
                            text = if (isClassicUiGame) "ETS2 \u22641.57" else "FREIGHT",
                            color = ScaniaAmber,
                            fontSize = 8.5.sp,
                            fontWeight = FontWeight.Black
                        )
                    }
                }
            }
            Text(
                if (coachMode) "COACH OPS \u00B7 KEEP ETS2 FOCUSED ON PC" else "TRUCK FREIGHT \u00B7 KEEP ETS2 FOCUSED ON PC",
                color = TextMuted,
                fontSize = 10.sp,
                fontWeight = FontWeight.Medium,
                letterSpacing = 0.5.sp
            )
            Text(
                "\u2715 Close",
                color = BrakePedalRed,
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .clickable {
                        playCue(HapticCue.UI_TICK, 0.7f)
                        onDismiss()
                    }
                    .padding(horizontal = 10.dp, vertical = 6.dp)
            )
        }

        Row(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Left: Strictly separated COACH Operations vs TRUCK Delivery & Trailer Actions
            DCard(modifier = Modifier.weight(1.05f).fillMaxHeight()) {
                AnimatedContent(
                    targetState = coachMode,
                    modifier = Modifier.fillMaxSize(),
                    transitionSpec = {
                        if (reduceMotion) EnterTransition.None togetherWith ExitTransition.None
                        else fadeIn(tween(150)) togetherWith fadeOut(tween(110))
                    },
                    label = "uiNavLeftMode"
                ) { isCoach ->
                    Column(
                        modifier = Modifier.fillMaxSize().padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(7.dp)
                    ) {
                        if (isCoach) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("COACH BUS STOP ACTION", color = accent, fontSize = 9.5.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = 0.7.sp)
                                if (hasBusJob) {
                                    Text("ACTIVE ROUTE", color = ConnectedGreen, fontSize = 8.5.sp, fontWeight = FontWeight.Black)
                                }
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(64.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(accent)
                                    .border(1.dp, accent, RoundedCornerShape(10.dp))
                                    .clickable {
                                        playCue(HapticCue.SWITCH_CLICK, 1.0f)
                                        onUiCommand(UiNavCommand.COACH_DRIVE)
                                    }
                                    .padding(horizontal = 14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column {
                                    Text(
                                        "BUS STOP: DROP OFF / DRIVE",
                                        color = DarkBackground,
                                        fontSize = 12.5.sp,
                                        fontWeight = FontWeight.Black
                                    )
                                    Text(
                                        "Clicks ETS2 bottom-right coach stop button",
                                        color = DarkBackground.copy(alpha = 0.78f),
                                        fontSize = 9.5.sp,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                }
                                DIcon("doors", DarkBackground, Modifier.size(20.dp))
                            }

                            Text("COACH CABIN & ROUTE CONTROLS", color = TextMuted, fontSize = 9.5.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.7.sp)
                            Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                NavQuickBtn("DOORS", "doors", Modifier.weight(1f).fillMaxHeight(), accent) {
                                    playCue(HapticCue.SWITCH_CLICK, 0.9f)
                                    onQuickBit(64)
                                }
                                NavQuickBtn("PARK CAM", "cam_top", Modifier.weight(1f).fillMaxHeight(), CruiseSkyBlue) {
                                    playCue(HapticCue.SWITCH_CLICK, 0.85f)
                                    onQuickBit(65)
                                }
                                NavQuickBtn("INFOTAIN", "infotainment", Modifier.weight(1f).fillMaxHeight(), TextBright) {
                                    playCue(HapticCue.UI_TICK, 0.9f)
                                    onQuickBit(66)
                                }
                                NavQuickBtn("CAB LIGHT", "sun", Modifier.weight(1f).fillMaxHeight(), TextBright) {
                                    playCue(HapticCue.SWITCH_CLICK, 0.8f)
                                    onQuickBit(58)
                                }
                            }
                            Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                NavQuickBtn("ROUTE HUD", "map", Modifier.weight(1f).fillMaxHeight(), CruiseSkyBlue) {
                                    playCue(HapticCue.SWITCH_CLICK, 0.85f)
                                    onQuickBit(83)
                                }
                                NavQuickBtn("ADVISOR", "route", Modifier.weight(1f).fillMaxHeight(), TextBright) {
                                    playCue(HapticCue.UI_TICK, 0.85f)
                                    onQuickBit(8)
                                }
                                NavQuickBtn("SERVICE", "clock", Modifier.weight(1f).fillMaxHeight(), ScaniaAmber) {
                                    playCue(HapticCue.UI_TICK, 0.85f)
                                    onQuickBit(32)
                                }
                                NavQuickBtn("ENTER / ACT", "check", Modifier.weight(1f).fillMaxHeight(), ConnectedGreen) {
                                    playCue(HapticCue.SWITCH_CLICK, 0.95f)
                                    onUiCommand(UiNavCommand.ENTER)
                                }
                            }
                        } else {
                            Text("TRAILER DELIVERY OPTIONS", color = TextMuted, fontSize = 9.5.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.7.sp)
                            listOf(
                                Triple(1, "Where do you need it?", "+90 XP \u00B7 Skilled Reverse"),
                                Triple(2, "Let's play it safe", "+15 XP \u00B7 Easy Pull-In"),
                                Triple(3, "Sorry, in a hurry (Skip)", "+0 XP \u00B7 Instant Finish")
                            ).forEach { (opt, title, sub) ->
                                val picked = selectedDelivery == opt
                                Row(
                                    modifier = Modifier
                                        .weight(1f)
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(if (picked) accent.copy(alpha = 0.16f) else CockpitDeep)
                                        .border(1.dp, if (picked) accent else CockpitBorder, RoundedCornerShape(10.dp))
                                        .clickable {
                                            playCue(HapticCue.SWITCH_CLICK, 0.9f)
                                            selectedDelivery = opt
                                            val cmd = when (opt) {
                                                1 -> UiNavCommand.DELIVERY_OPT_1
                                                2 -> UiNavCommand.DELIVERY_OPT_2
                                                else -> UiNavCommand.DELIVERY_OPT_3
                                            }
                                            onUiCommand(cmd)
                                        }
                                        .padding(horizontal = 12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Column {
                                        Text(title, color = TextBright, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                        Text(sub, color = if (picked) accent else TextMuted, fontSize = 9.5.sp, fontWeight = FontWeight.SemiBold)
                                    }
                                    Text(if (picked) "SELECTED" else "SELECT", color = if (picked) accent else TextMuted, fontSize = 9.5.sp, fontWeight = FontWeight.ExtraBold)
                                }
                            }
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(40.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(ConnectedGreen)
                                    .clickable {
                                        playCue(HapticCue.HOLD_CONFIRM, 0.95f)
                                        onUiCommand(UiNavCommand.DELIVERY_CONFIRM)
                                    },
                                contentAlignment = Alignment.Center
                            ) {
                                Text("\u2713  CONFIRM DELIVERY", color = DarkBackground, fontSize = 12.sp, fontWeight = FontWeight.Black)
                            }
                            Text("TRUCK TRAILER & DOCK HELPERS", color = TextMuted, fontSize = 9.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.7.sp)
                            Row(Modifier.height(44.dp).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                NavQuickBtn("COUPLE", "link", Modifier.weight(1f).fillMaxHeight(), accent) {
                                    playCue(HapticCue.SWITCH_CLICK, 0.9f)
                                    onQuickBit(20)
                                }
                                NavQuickBtn("QUICK PARK", "park", Modifier.weight(1f).fillMaxHeight(), ConnectedGreen) {
                                    playCue(HapticCue.SWITCH_CLICK, 0.9f)
                                    onQuickBit(82)
                                }
                                NavQuickBtn("TRK AXLE", "axle_truck", Modifier.weight(1f).fillMaxHeight(), TextBright) {
                                    playCue(HapticCue.UI_TICK, 0.85f)
                                    onQuickBit(19)
                                }
                                NavQuickBtn("TRL AXLE", "axle_trailer", Modifier.weight(1f).fillMaxHeight(), TextBright) {
                                    playCue(HapticCue.UI_TICK, 0.85f)
                                    onQuickBit(44)
                                }
                            }
                        }
                    }
                }
            }

            // Right: D-Pad <-> Trackpad Switcher
            DCard(modifier = Modifier.weight(0.95f).fillMaxHeight()) {
                Column(
                    modifier = Modifier.fillMaxSize().padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            if (useTrackpad) "PC MOUSE TRACKPAD" else "UNIVERSAL MENU D-PAD",
                            color = TextMuted,
                            fontSize = 9.5.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 0.7.sp
                        )
                        ModePillPair(
                            left = "D-PAD",
                            right = "TRACKPAD",
                            rightSelected = useTrackpad,
                            accent = accent,
                            onSelect = { useTrackpad = it }
                        )
                    }

                    if (!useTrackpad) {
                        Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            NavPadBtn("TAB", Modifier.weight(1f).fillMaxHeight()) { playCue(HapticCue.UI_TICK, 0.9f); onUiCommand(UiNavCommand.TAB) }
                            NavPadBtn("\u25B2 UP", Modifier.weight(1f).fillMaxHeight(), accent) { playCue(HapticCue.UI_TICK, 0.85f); onUiCommand(UiNavCommand.UP) }
                            NavPadBtn("ESC", Modifier.weight(1f).fillMaxHeight(), SoftRed) { playCue(HapticCue.ACTION_CANCEL, 0.9f); onUiCommand(UiNavCommand.ESC) }
                        }
                        Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            NavPadBtn("\u25C0 LEFT", Modifier.weight(1f).fillMaxHeight(), accent) { playCue(HapticCue.UI_TICK, 0.85f); onUiCommand(UiNavCommand.LEFT) }
                            NavPadBtn("\u2713 ENTER", Modifier.weight(1.1f).fillMaxHeight(), DarkBackground, accent) { playCue(HapticCue.SWITCH_CLICK, 1.0f); onUiCommand(UiNavCommand.ENTER) }
                            NavPadBtn("RIGHT \u25B6", Modifier.weight(1f).fillMaxHeight(), accent) { playCue(HapticCue.UI_TICK, 0.85f); onUiCommand(UiNavCommand.RIGHT) }
                        }
                        Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Spacer(Modifier.weight(1f))
                            NavPadBtn("\u25BC DOWN", Modifier.weight(1f).fillMaxHeight(), accent) { playCue(HapticCue.UI_TICK, 0.85f); onUiCommand(UiNavCommand.DOWN) }
                            Spacer(Modifier.weight(1f))
                        }
                    } else {
                        var accumX by remember { mutableFloatStateOf(0f) }
                        var accumY by remember { mutableFloatStateOf(0f) }
                        var hapticDistPx by remember { mutableFloatStateOf(0f) }
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(CockpitDeep)
                                .border(1.dp, accent.copy(alpha = 0.5f), RoundedCornerShape(12.dp))
                                .pointerInput(Unit) {
                                    detectTapGestures {
                                        playCue(HapticCue.TRACKPAD_LCLICK, 0.9f)
                                        onMouseCommand(0, 0, MouseActions.LEFT_CLICK)
                                    }
                                }
                                .pointerInput(Unit) {
                                    detectDragGestures { change, dragAmount ->
                                        change.consume()
                                        accumX += dragAmount.x
                                        accumY += dragAmount.y
                                        hapticDistPx += hypot(dragAmount.x, dragAmount.y)
                                        if (hapticDistPx >= 28f) {
                                            hapticDistPx = 0f
                                            playCue(HapticCue.TRACKPAD_MOVE, 0.65f)
                                        }
                                        val ix = accumX.toInt()
                                        val iy = accumY.toInt()
                                        if (abs(ix) >= 1 || abs(iy) >= 1) {
                                            accumX -= ix
                                            accumY -= iy
                                            onMouseCommand(ix.coerceIn(-127, 127), iy.coerceIn(-127, 127), 0)
                                        }
                                    }
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                DIcon("cursor", accent.copy(alpha = 0.7f), Modifier.size(26.dp))
                                Text("DRAG TO MOVE CURSOR \u00B7 TAP TO CLICK", color = TextMuted, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth().height(42.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            NavPadBtn("L CLICK", Modifier.weight(1.2f).fillMaxHeight(), DarkBackground, accent) {
                                playCue(HapticCue.TRACKPAD_LCLICK, 0.95f)
                                onMouseCommand(0, 0, MouseActions.LEFT_CLICK)
                            }
                            NavPadBtn("R CLICK", Modifier.weight(1f).fillMaxHeight()) {
                                playCue(HapticCue.TRACKPAD_RCLICK, 0.95f)
                                onMouseCommand(0, 0, MouseActions.RIGHT_CLICK)
                            }
                            NavPadBtn("\u25B2 SCRL", Modifier.weight(0.9f).fillMaxHeight()) {
                                playCue(HapticCue.TRACKPAD_SCROLL, 0.8f)
                                onMouseCommand(0, 0, MouseActions.WHEEL_UP)
                            }
                            NavPadBtn("\u25BC SCRL", Modifier.weight(0.9f).fillMaxHeight()) {
                                playCue(HapticCue.TRACKPAD_SCROLL, 0.8f)
                                onMouseCommand(0, 0, MouseActions.WHEEL_DOWN)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun NavQuickBtn(
    label: String,
    icon: String,
    modifier: Modifier,
    tint: Color,
    onClick: () -> Unit
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(9.dp))
            .background(CockpitDeep)
            .border(1.dp, CockpitBorder, RoundedCornerShape(9.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 4.dp, vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically)
    ) {
        DIcon(icon, tint, Modifier.size(16.dp))
        Text(label, color = TextBright, fontSize = 8.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun ModePillPair(left: String, right: String, rightSelected: Boolean, accent: Color, onSelect: (Boolean) -> Unit) {
    val playCue = LocalHapticCue.current
    Row(
        modifier = Modifier
            .height(30.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(CockpitPanel)
            .border(1.dp, CockpitBorder, RoundedCornerShape(8.dp))
    ) {
        listOf(false to left, true to right).forEach { (isRight, label) ->
            val on = rightSelected == isRight
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .background(if (on) accent else Color.Transparent)
                    .clickable {
                        playCue(HapticCue.SWITCH_CLICK, 0.85f)
                        onSelect(isRight)
                    }
                    .padding(horizontal = 10.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(label, color = if (on) DarkBackground else TextMuted, fontSize = 9.5.sp, fontWeight = FontWeight.ExtraBold)
            }
        }
    }
}

@Composable
private fun HoldActionPill(
    icon: String,
    label: String,
    tint: Color,
    onHold: (Boolean) -> Unit,
    onTap: () -> Unit
) {
    var pressed by remember { mutableStateOf(false) }
    val curHold by rememberUpdatedState(onHold)
    val curTap by rememberUpdatedState(onTap)
    DisposableEffect(Unit) {
        onDispose {
            if (pressed) {
                pressed = false
                curHold(false)
            }
        }
    }
    Row(
        modifier = Modifier
            .height(36.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(if (pressed) CockpitPanel else CockpitDeep)
            .border(1.dp, if (pressed) TextBright else CockpitBorder, RoundedCornerShape(8.dp))
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val downTimeMs = System.currentTimeMillis()
                    pressed = true
                    curHold(true)
                    var releasedCleanly = false
                    try {
                        while (true) {
                            val ev = awaitPointerEvent()
                            val ch = ev.changes.firstOrNull { it.id == down.id }
                            if (ch == null || !ch.pressed) {
                                releasedCleanly = ev.changes.all { !it.pressed }
                                break
                            }
                            ch.consume()
                        }
                    } finally {
                        if (pressed) {
                            pressed = false
                            curHold(false)
                        }
                    }
                    if (releasedCleanly && (System.currentTimeMillis() - downTimeMs) < 220L) {
                        curTap()
                    }
                }
            }
            .padding(horizontal = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        DIcon(icon, tint, Modifier.size(15.dp))
        Text(label, color = tint, fontSize = 10.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1)
    }
}

@Composable
private fun SmallActionPill(
    icon: String,
    label: String,
    tint: Color,
    bg: Color = CockpitDeep,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .height(36.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(bg)
            .border(1.dp, if (bg == CockpitDeep) CockpitBorder else bg, RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = if (label.isEmpty()) 12.dp else 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        DIcon(icon, tint, Modifier.size(15.dp))
        if (label.isNotEmpty()) {
            Text(label, color = tint, fontSize = 10.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1)
        }
    }
}

@Composable
private fun NavPadBtn(
    label: String,
    modifier: Modifier,
    fg: Color = TextBright,
    bg: Color = CockpitDeep,
    onClick: () -> Unit
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(bg)
            .border(1.dp, if (bg == CockpitDeep) CockpitBorder else bg, RoundedCornerShape(10.dp))
            .semantics { contentDescription = label }
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Text(label, color = fg, fontSize = 12.sp, fontWeight = FontWeight.ExtraBold)
    }
}
