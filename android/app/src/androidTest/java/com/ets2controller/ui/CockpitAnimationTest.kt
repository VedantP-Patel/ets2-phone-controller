package com.ets2controller.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.down
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.test.up
import androidx.compose.ui.unit.dp
import com.ets2controller.config.ControllerSettings
import com.ets2controller.config.DEFAULT_QUICK_DOCK_BITS
import com.ets2controller.network.CockpitProtocol
import com.ets2controller.network.MouseActions
import com.ets2controller.network.RadioStation
import com.ets2controller.network.StopScheduleEntry
import com.ets2controller.network.TripSchedule
import com.ets2controller.network.TruckTelemetryV2
import com.ets2controller.network.UiNavCommand
import com.ets2controller.ui.theme.GasPedalGreen
import com.ets2controller.ui.theme.ScaniaAmber
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class CockpitAnimationTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun guardedTileRequiresFullHoldDurationBeforeFiring() {
        composeRule.mainClock.autoAdvance = false
        var engineTriggered = false

        composeRule.setContent {
            CompositionLocalProvider(LocalAccent provides ScaniaAmber) {
                DTile(
                    label = "Engine",
                    icon = "engine",
                    modifier = Modifier.size(100.dp, 60.dp),
                    guarded = true,
                    holdMs = 400L,
                    onTap = { engineTriggered = true }
                )
            }
        }

        composeRule.onNodeWithContentDescription("Engine").performTouchInput {
            down(center)
        }
        composeRule.mainClock.advanceTimeBy(200L)
        assertFalse("Guarded tile must NOT fire before holdMs", engineTriggered)

        composeRule.mainClock.advanceTimeBy(260L)
        assertTrue("Guarded tile should fire after holdMs completes", engineTriggered)

        composeRule.onNodeWithContentDescription("Engine").performTouchInput { up() }
        composeRule.mainClock.advanceTimeBy(200L)
    }

    @Test
    fun pedalDragUpdatesLivePercentageAndResetsOnRelease() {
        composeRule.mainClock.autoAdvance = false
        var latestGas by mutableFloatStateOf(0f)

        composeRule.setContent {
            DPedal(
                label = "GAS",
                icon = "gas",
                color = GasPedalGreen,
                value = latestGas,
                modifier = Modifier.size(120.dp, 220.dp),
                onChange = { latestGas = it }
            )
        }

        composeRule.onNodeWithContentDescription("GAS pedal").performTouchInput {
            swipeUp(startY = bottom * 0.85f, endY = top + 10f, durationMillis = 120L)
        }
        composeRule.mainClock.advanceTimeBy(80L)
        // After swipeUp finishes, release zeroes out the pedal
        assertEquals(0f, latestGas, 1e-4f)

        // Holding near top shows live percentage badge
        composeRule.onNodeWithContentDescription("GAS pedal").performTouchInput {
            down(Offset(center.x, top + 12f))
        }
        composeRule.mainClock.advanceTimeBy(80L)
        assertTrue("GAS should saturate near 1.0 near top: $latestGas", latestGas > 0.95f)
        composeRule.onNodeWithText("100%").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("GAS pedal").performTouchInput { up() }
        composeRule.mainClock.advanceTimeBy(80L)
        assertEquals(0f, latestGas, 1e-4f)
    }

    @Test
    fun slideSteeringBarSpringsBackToZeroAfterRelease() {
        composeRule.mainClock.autoAdvance = false
        var steerValue = 0f

        composeRule.setContent {
            SlideSteeringBar(
                accentColor = ScaniaAmber,
                onSteerChange = { steerValue = it },
                modifier = Modifier.fillMaxWidth().height(72.dp)
            )
        }

        composeRule.onNodeWithText("+0\u00B0").assertIsDisplayed()
        composeRule.onNodeWithText("+0\u00B0").performTouchInput {
            swipeLeft(startX = centerX, endX = centerX - 180f, durationMillis = 100L)
        }
        assertTrue("Steering should move negative on left swipe: $steerValue", steerValue < -0.2f)

        // Advance spring animation so handle returns cleanly to center
        composeRule.mainClock.advanceTimeBy(600L)
        composeRule.onNodeWithText("+0\u00B0").assertIsDisplayed()
    }

    @Test
    fun overlayTransitionsAndGearShiftAnimationStepCleanly() {
        composeRule.mainClock.autoAdvance = false
        var telem by mutableStateOf(TruckTelemetryV2(gear = 0, engineRpm = 650f, maxRpm = 2200f))

        composeRule.setContent {
            DesignCockpitScreen(
                isConnected = true,
                connectedIp = "127.0.0.1",
                packetsPerSec = 100,
                savedManualIp = "127.0.0.1",
                onSetManualIp = {},
                rawAngleProvider = { 0f },
                sensorModeLabel = "ACCEL",
                throttle = 0f,
                brake = 0f,
                clutch = 0f,
                buttonMask = 0L,
                settings = ControllerSettings(),
                telemetry = telem,
                onThrottleChange = {},
                onBrakeChange = {},
                onClutchChange = {},
                onButtonStateChange = { _, _ -> },
                onPulseBit = {},
                onCalibrateClick = {},
                onSaveSettings = {},
                onLookChange = { _, _ -> },
                onTouchSteerChange = {}
            )
        }

        composeRule.mainClock.advanceTimeBy(100L)
        composeRule.onNodeWithText("N").assertIsDisplayed()

        // Step gear + RPM upward (triggers gear pop & RPM peak-hold animation)
        telem = telem.copy(gear = 3, engineRpm = 1950f)
        composeRule.mainClock.advanceTimeBy(400L)
        composeRule.onNodeWithText("3").assertIsDisplayed()

        // Open More overlay via AnimatedVisibility and close
        composeRule.onNodeWithContentDescription("more").performTouchInput { click(center) }
        composeRule.mainClock.advanceTimeBy(300L)
        composeRule.onNodeWithText("ACC GAP").assertIsDisplayed()
        composeRule.onNodeWithText("\u2715 Close").performClick()
        composeRule.mainClock.advanceTimeBy(300L)
    }

    @Test
    fun radioBrowserAndDeliveryUiNavWorkCleanly() {
        composeRule.mainClock.autoAdvance = false
        val cmds = mutableListOf<Byte>()
        var pickedStation: RadioStation? = null
        var phoneStream by mutableStateOf(false)
        val sampleStations = listOf(
            RadioStation(0, "TruckersFM", "Sim radio", "EN", 320, true, "https://radio.truckers.fm/"),
            RadioStation(1, "Simulator Radio", "Sim radio", "EN", 128, false, "http://radio.simulatorradio.com:8002/stream.mp3")
        )

        composeRule.setContent {
            DesignCockpitScreen(
                isConnected = true,
                connectedIp = "127.0.0.1",
                packetsPerSec = 100,
                savedManualIp = "127.0.0.1",
                onSetManualIp = {},
                rawAngleProvider = { 0f },
                sensorModeLabel = "ACCEL",
                throttle = 0f,
                brake = 0f,
                clutch = 0f,
                buttonMask = 0L,
                settings = ControllerSettings(),
                telemetry = TruckTelemetryV2(gear = 5, safetyFlags = 1 shl 5),
                onThrottleChange = {},
                onBrakeChange = {},
                onClutchChange = {},
                onButtonStateChange = { _, _ -> },
                onPulseBit = {},
                onCalibrateClick = {},
                onSaveSettings = {},
                onLookChange = { _, _ -> },
                onTouchSteerChange = {},
                radioStations = sampleStations,
                usePhoneStream = phoneStream,
                onToggleRadioMode = { phoneStream = it },
                onPlayStreamStation = { pickedStation = it },
                onUiCommand = { cmds.add(it) }
            )
        }

        composeRule.mainClock.advanceTimeBy(150L)
        // Top bar shows real station name instead of hardcoded CAB RADIO
        composeRule.onNodeWithText("TRUCKERSFM").assertIsDisplayed()
        // Auto gear displayed cleanly
        composeRule.onNodeWithText("D5").assertIsDisplayed()

        // Open Radio Browser, switch to PHONE STREAM, pick Simulator Radio, and close
        composeRule.onNodeWithContentDescription("Open radio browser").performClick()
        composeRule.mainClock.advanceTimeBy(250L)
        composeRule.onNodeWithText("PHONE STREAM").performClick()
        composeRule.mainClock.advanceTimeBy(100L)
        composeRule.onNodeWithText("Simulator Radio").performClick()
        composeRule.mainClock.advanceTimeBy(100L)
        assertEquals("Simulator Radio", pickedStation?.name)
        composeRule.onNodeWithText("\u2715 Close").performClick()
        composeRule.mainClock.advanceTimeBy(250L)

        // Open Trailer Delivery & UI Nav Pad, pick Option 1 and Confirm
        composeRule.onNodeWithContentDescription("dpad").performTouchInput { click(center) }
        composeRule.mainClock.advanceTimeBy(250L)
        composeRule.onNodeWithText("Where do you need it?").performClick()
        composeRule.mainClock.advanceTimeBy(100L)
        composeRule.onNodeWithText("\u2713  CONFIRM DELIVERY").performClick()
        composeRule.mainClock.advanceTimeBy(100L)
        assertTrue(cmds.contains(UiNavCommand.DELIVERY_OPT_1))
        assertTrue(cmds.contains(UiNavCommand.DELIVERY_CONFIRM))
    }

    @Test
    fun editableQuickDockMorePinAndOrientationControlsWorkCleanly() {
        composeRule.mainClock.autoAdvance = false
        var activeSettings by mutableStateOf(ControllerSettings())

        composeRule.setContent {
            DesignCockpitScreen(
                isConnected = true,
                connectedIp = "127.0.0.1",
                packetsPerSec = 100,
                savedManualIp = "127.0.0.1",
                onSetManualIp = {},
                rawAngleProvider = { 0f },
                sensorModeLabel = "ACCEL",
                throttle = 0f,
                brake = 0f,
                clutch = 0f,
                buttonMask = 0L,
                settings = activeSettings,
                telemetry = TruckTelemetryV2(),
                onThrottleChange = {},
                onBrakeChange = {},
                onClutchChange = {},
                onButtonStateChange = { _, _ -> },
                onPulseBit = {},
                onCalibrateClick = {},
                onSaveSettings = { activeSettings = it },
                onLookChange = { _, _ -> },
                onTouchSteerChange = {}
            )
        }

        // Open Quick Dock -> enter Edit mode -> reorder slot 1 right -> swap slot 1 with Wipers -> Reset -> Done
        composeRule.onNodeWithContentDescription("Open quick dock").performTouchInput { click(center) }
        composeRule.mainClock.advanceTimeBy(300L)
        composeRule.onNodeWithText("Edit").performClick()
        composeRule.mainClock.advanceTimeBy(200L)
        composeRule.onNodeWithContentDescription("Move slot 1 right").performClick()
        composeRule.mainClock.advanceTimeBy(250L)
        assertEquals(listOf(2, 1, 22, 58, 54, 55, 32, 59), activeSettings.quickDockBits)

        composeRule.onNodeWithText("#1").performClick()
        composeRule.mainClock.advanceTimeBy(250L)
        composeRule.onNodeWithText("REPLACE SLOT #1").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Pick Wipers").performScrollTo().performClick()
        composeRule.mainClock.advanceTimeBy(250L)
        assertEquals(12, activeSettings.quickDockBits[0])

        composeRule.onNodeWithText("Reset").performClick()
        composeRule.mainClock.advanceTimeBy(250L)
        assertEquals(DEFAULT_QUICK_DOCK_BITS, activeSettings.quickDockBits)

        composeRule.onNodeWithText("Done").performClick()
        composeRule.mainClock.advanceTimeBy(150L)
        composeRule.onNodeWithContentDescription("Dismiss quick dock").performTouchInput { click(Offset(20f, 20f)) }
        composeRule.mainClock.advanceTimeBy(300L)

        // Open More -> enter Pin to Dock mode -> pin Diff Lock into slot #3 -> Close
        composeRule.onNodeWithContentDescription("more").performTouchInput { click(center) }
        composeRule.mainClock.advanceTimeBy(300L)
        composeRule.onNodeWithText("Pin to Dock").performClick()
        composeRule.mainClock.advanceTimeBy(250L)
        composeRule.onNodeWithContentDescription("Pin Diff lock").performScrollTo().performClick()
        composeRule.mainClock.advanceTimeBy(100L)
        composeRule.onNodeWithContentDescription("Quick dock slot 3").performClick()
        composeRule.mainClock.advanceTimeBy(150L)
        assertEquals(18, activeSettings.quickDockBits[2])
        composeRule.onNodeWithText("\u2715 Close").performClick()
        composeRule.mainClock.advanceTimeBy(300L)

        // Hold Tuning (gear) tile to open Tuning -> Cockpit -> select Lock R -> Save & apply
        composeRule.onNodeWithContentDescription("gear").performTouchInput {
            down(center)
            advanceEventTime(480L)
            up()
        }
        composeRule.mainClock.advanceTimeBy(350L)
        composeRule.onNodeWithText("COCKPIT").performClick()
        composeRule.mainClock.advanceTimeBy(400L)
        composeRule.onNodeWithText("VEHICLE PROFILE").assertIsDisplayed()
        composeRule.onNodeWithText("RADIO OUTPUT").assertIsDisplayed()
        composeRule.onNodeWithText("SCREEN ORIENTATION").assertIsDisplayed()
        composeRule.onNodeWithText("Lock R").performClick()
        composeRule.mainClock.advanceTimeBy(100L)
        composeRule.onNodeWithText("Save & apply").performClick()
        composeRule.mainClock.advanceTimeBy(250L)
        assertEquals("REVERSE", activeSettings.orientationMode)
    }

    @Test
    fun coachModeToggleBusStopTrackpadAndTripMapTimetableWorkCleanly() {
        composeRule.mainClock.autoAdvance = false
        var activeSettings by mutableStateOf(ControllerSettings())
        val uiCmds = mutableListOf<Byte>()
        val mouseActions = mutableListOf<Int>()
        val sampleSchedule = TripSchedule(
            mode = 2,
            currentStop = 1,
            totalPassengers = 44,
            sourceCity = "Rotterdam",
            destCity = "Paris",
            stops = listOf(
                StopScheduleEntry(0, "Rotterdam", 7390, 7390, 7410, 7410, 44, 0, "start"),
                StopScheduleEntry(1, "Antwerp", 7695, 7712, 7705, 0, 0, 12, "stop")
            )
        )
        val sampleTelem = TruckTelemetryV2(
            speedKmh = 72f,
            cruiseSpeedKmh = 80.5f,
            speedLimitKmh = 96.6f,
            worldX = -22200f,
            worldZ = -2900f,
            headingDeg = 180f,
            gameTimeMin = 7715,
            passengerSatisfactionPct = 64,
            busStageCurrent = 1,
            busStageCount = 2
        )

        composeRule.setContent {
            DesignCockpitScreen(
                isConnected = true,
                connectedIp = "127.0.0.1",
                packetsPerSec = 100,
                savedManualIp = "127.0.0.1",
                onSetManualIp = {},
                rawAngleProvider = { 0f },
                sensorModeLabel = "ACCEL",
                throttle = 0f,
                brake = 0f,
                clutch = 0f,
                buttonMask = 0L,
                settings = activeSettings,
                telemetry = sampleTelem,
                onThrottleChange = {},
                onBrakeChange = {},
                onClutchChange = {},
                onButtonStateChange = { _, _ -> },
                onPulseBit = {},
                onCalibrateClick = {},
                onSaveSettings = { activeSettings = it },
                onLookChange = { _, _ -> },
                onTouchSteerChange = {},
                onUiCommand = { uiCmds.add(it) },
                tripSchedule = sampleSchedule,
                onMouseCommand = { _, _, act -> mouseActions.add(act) }
            )
        }

        // Open Quick Dock -> switch TRUCK to COACH -> verify Coach preset 'DOORS' & 'ENTER / ACT'
        composeRule.onNodeWithContentDescription("Open quick dock").performTouchInput { click(center) }
        composeRule.mainClock.advanceTimeBy(300L)
        composeRule.onNodeWithText("COACH").performClick()
        composeRule.mainClock.advanceTimeBy(250L)
        assertTrue(activeSettings.coachMode)
        composeRule.onNodeWithText("DOORS").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("ENTER / ACT").performClick()
        composeRule.mainClock.advanceTimeBy(150L)
        assertTrue(uiCmds.contains(UiNavCommand.ENTER))
        composeRule.onNodeWithContentDescription("Dismiss quick dock").performTouchInput { click(Offset(20f, 20f)) }
        composeRule.mainClock.advanceTimeBy(300L)

        // Open Menu & Trackpad -> Coach mode shows ONLY Bus Stop & hides Trailer Delivery
        composeRule.onNodeWithContentDescription("dpad").performTouchInput { click(center) }
        composeRule.mainClock.advanceTimeBy(300L)
        composeRule.onNodeWithText("BUS STOP: DROP OFF / DRIVE").assertIsDisplayed().performClick()
        composeRule.mainClock.advanceTimeBy(120L)
        assertTrue(uiCmds.contains(UiNavCommand.COACH_DRIVE))
        composeRule.onNodeWithText("TRAILER DELIVERY OPTIONS").assertDoesNotExist()
        // Switch to TRUCK -> hides Bus Stop & shows Trailer Delivery even when hasBusJob is true
        composeRule.onNodeWithText("TRUCK").performClick()
        composeRule.mainClock.advanceTimeBy(250L)
        composeRule.onNodeWithText("TRAILER DELIVERY OPTIONS").assertIsDisplayed()
        composeRule.onNodeWithText("BUS STOP: DROP OFF / DRIVE").assertDoesNotExist()
        // Switch back to COACH -> verify TRACKPAD L CLICK -> close
        composeRule.onNodeWithText("COACH").performClick()
        composeRule.mainClock.advanceTimeBy(250L)
        composeRule.onNodeWithText("TRACKPAD").performClick()
        composeRule.mainClock.advanceTimeBy(150L)
        composeRule.onNodeWithText("L CLICK").performClick()
        composeRule.mainClock.advanceTimeBy(120L)
        assertTrue(mouseActions.contains(MouseActions.LEFT_CLICK))
        composeRule.onNodeWithText("\u2715 Close").performClick()
        composeRule.mainClock.advanceTimeBy(300L)

        // Open Data Overlay -> verify LIVE MAP, TIMETABLE & STOPS (+17 min Antwerp), and 64% Satisfaction
        composeRule.onNodeWithContentDescription("data").performTouchInput { click(center) }
        composeRule.mainClock.advanceTimeBy(300L)
        composeRule.onNodeWithText("LIVE MAP").assertIsDisplayed()
        composeRule.onNodeWithText("TIMETABLE & STOPS").assertIsDisplayed()
        composeRule.onNodeWithText("Antwerp").assertIsDisplayed()
        composeRule.onNodeWithText("+17 min").assertIsDisplayed()
        composeRule.onNodeWithText("64%").assertIsDisplayed()

        // Switch unit pill to MPH -> switch to COACH systems tab -> CRUISE SET shows exact 50 mph
        composeRule.onNodeWithText("MPH").performClick()
        composeRule.mainClock.advanceTimeBy(150L)
        composeRule.onAllNodesWithText("COACH").onFirst().performClick()
        composeRule.mainClock.advanceTimeBy(250L)
        composeRule.onNodeWithText("50 mph").assertIsDisplayed()
    }

    @Test
    fun electricTruckAndCoachModesRenderPowerRegenRangeAndTuningSelector() {
        composeRule.mainClock.autoAdvance = false
        var activeSettings by mutableStateOf(ControllerSettings(coachMode = true))
        val evTelem = TruckTelemetryV2(
            speedKmh = 64f,
            gear = 2,
            forwardGears = 2,
            fuelPercent = 76,
            adbluePercent = 255,
            evFlags = CockpitProtocol.EV_FLAG_POWERTRAIN_BEV or
                CockpitProtocol.EV_FLAG_REGEN_ACTIVE or
                CockpitProtocol.EV_FLAG_ADBLUE_NONE or
                CockpitProtocol.EV_FLAG_MOTOR_ACTIVE,
            motorPowerKw = -145,
            rangeKm = 290
        )

        composeRule.setContent {
            DesignCockpitScreen(
                isConnected = true,
                connectedIp = "127.0.0.1",
                packetsPerSec = 100,
                savedManualIp = "127.0.0.1",
                onSetManualIp = {},
                rawAngleProvider = { 0f },
                sensorModeLabel = "GAME ROT + GYRO",
                throttle = 0f,
                brake = 0.25f,
                clutch = 0f,
                buttonMask = 0L,
                settings = activeSettings,
                telemetry = evTelem,
                onThrottleChange = {},
                onBrakeChange = {},
                onClutchChange = {},
                onButtonStateChange = { _, _ -> },
                onPulseBit = {},
                onCalibrateClick = {},
                onSaveSettings = { activeSettings = it },
                onLookChange = { _, _ -> },
                onTouchSteerChange = {}
            )
        }

        // Main dash renders EV regen power bar, battery SoC, range, and REGEN stepper label
        composeRule.onNodeWithText("REGEN RECOVERY").assertIsDisplayed()
        composeRule.onNodeWithText("-145 kW").assertIsDisplayed()
        composeRule.onNodeWithText("76%").assertIsDisplayed()
        composeRule.onNodeWithText("290 km").assertIsDisplayed()
        composeRule.onNodeWithText("REGEN").assertIsDisplayed()

        // Data overlay renders EV COACH badge, HV BATTERY & REGEN, and RANGE EST.
        composeRule.onNodeWithContentDescription("data").performTouchInput { click(center) }
        composeRule.mainClock.advanceTimeBy(300L)
        composeRule.onAllNodesWithText("EV COACH").onFirst().performClick()
        composeRule.mainClock.advanceTimeBy(250L)
        composeRule.onNodeWithText("HV BATTERY & REGEN").assertIsDisplayed()
        composeRule.onNodeWithText("RANGE EST.").assertIsDisplayed()
        composeRule.onNodeWithText("\u2715 Close").performClick()
        composeRule.mainClock.advanceTimeBy(300L)

        // Open Tuning -> Cockpit -> switch Powertrain to Diesel and save
        composeRule.onNodeWithContentDescription("gear").performTouchInput {
            down(center)
            advanceEventTime(480L)
            up()
        }
        composeRule.mainClock.advanceTimeBy(350L)
        composeRule.onNodeWithText("COCKPIT").performClick()
        composeRule.mainClock.advanceTimeBy(350L)
        composeRule.onNodeWithText("POWERTRAIN (TRUCK & COACH)").assertIsDisplayed()
        composeRule.onNodeWithText("Diesel").performClick()
        composeRule.mainClock.advanceTimeBy(100L)
        composeRule.onNodeWithText("Save & apply").performClick()
        composeRule.mainClock.advanceTimeBy(250L)
        assertEquals("DIESEL", activeSettings.powertrainMode)
    }

    @Test
    fun leftHandedPreservesBlinkerSidesLowRangeWarningAndVolumeKeyTuning() {
        composeRule.mainClock.autoAdvance = false
        var activeSettings by mutableStateOf(ControllerSettings(leftHanded = true))
        val telem = TruckTelemetryV2(
            speedKmh = 58f,
            routeDistanceKm = 420,
            rangeKm = 210,
            evFlags = CockpitProtocol.EV_FLAG_POWERTRAIN_BEV or CockpitProtocol.EV_FLAG_ADBLUE_NONE
        )

        composeRule.setContent {
            DesignCockpitScreen(
                isConnected = true,
                connectedIp = "127.0.0.1",
                packetsPerSec = 100,
                savedManualIp = "127.0.0.1",
                onSetManualIp = {},
                rawAngleProvider = { 0f },
                throttle = 0f,
                brake = 0f,
                clutch = 0f,
                buttonMask = 0L,
                settings = activeSettings,
                telemetry = telem,
                onThrottleChange = {},
                onBrakeChange = {},
                onClutchChange = {},
                onButtonStateChange = { _, _ -> },
                onPulseBit = {},
                onCalibrateClick = {},
                onSaveSettings = { activeSettings = it },
                onLookChange = { _, _ -> },
                onTouchSteerChange = {}
            )
        }

        // Physical LEFT blinker stays left of RIGHT blinker even when left-handed mirrors pedals!
        val leftBounds = composeRule.onNodeWithContentDescription("Left").getUnclippedBoundsInRoot()
        val rightBounds = composeRule.onNodeWithContentDescription("Right").getUnclippedBoundsInRoot()
        assertTrue("Left blinker must remain on physical left side", leftBounds.left < rightBounds.left)

        val gasBounds = composeRule.onNodeWithContentDescription("GAS pedal").getUnclippedBoundsInRoot()
        val brakeBounds = composeRule.onNodeWithContentDescription("BRAKE pedal").getUnclippedBoundsInRoot()
        assertTrue("Left-handed mode mirrors GAS to physical left of BRAKE", gasBounds.left < brakeBounds.left)

        // Range vs Route warning badge renders when remaining range < route distance
        composeRule.onNodeWithText("LOW 210 km").assertIsDisplayed()

        // Open Tuning -> Controls & safety -> select Zero/Regrip volume key mode & save
        composeRule.onNodeWithContentDescription("gear").performTouchInput {
            down(center)
            advanceEventTime(480L)
            up()
        }
        composeRule.mainClock.advanceTimeBy(350L)
        composeRule.onNodeWithText("CONTROLS & SAFETY").performClick()
        composeRule.mainClock.advanceTimeBy(300L)
        composeRule.onNodeWithText("VOLUME KEYS SHORTCUT").assertIsDisplayed()
        composeRule.onNodeWithText("Zero/Regrip").performClick()
        composeRule.mainClock.advanceTimeBy(100L)
        composeRule.onNodeWithText("Save & apply").performClick()
        composeRule.mainClock.advanceTimeBy(250L)
        assertEquals("ZERO_REGRIP", activeSettings.volumeKeyMode)
    }

    @Test
    fun wheelCenterRendersMultiTurnAnglesWithoutModuloWrapOrHoldBadge() {
        composeRule.mainClock.autoAdvance = false
        var zeroCalled = false
        composeRule.setContent {
            DWheelCenter(
                holdMs = 400L,
                onCenter = { zeroCalled = true },
                modifier = Modifier.size(84.dp),
                angleProvider = { 270.0f },
                steerNormProvider = { 0.6f }
            )
        }
        composeRule.mainClock.advanceTimeBy(40L)
        composeRule.onNodeWithText("+270.0\u00B0").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Steering angle +270.0 degrees, tap to zero, hold for regrip clutch").performClick()
        composeRule.mainClock.advanceTimeBy(40L)
        assertTrue("Tap on DWheelCenter must trigger instant zero center", zeroCalled)
    }
}
