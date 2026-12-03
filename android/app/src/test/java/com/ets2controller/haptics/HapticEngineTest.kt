package com.ets2controller.haptics

import com.ets2controller.config.ControllerSettings
import com.ets2controller.config.resolveCoachAutoDetect
import com.ets2controller.config.resolveIsElectricVehicle
import com.ets2controller.network.CockpitProtocol
import com.ets2controller.network.TripSchedule
import com.ets2controller.network.TruckTelemetryV2
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HapticEngineTest {
    @Test
    fun amplitudeAndFractionScaleCleanlyWithStrength() {
        assertEquals(200, HapticMath.scaleAmplitude(200, 0.8f))
        assertEquals(250, HapticMath.scaleAmplitude(200, 1.0f))
        assertTrue(HapticMath.scaleAmplitude(200, 0.2f) < 80)
        assertEquals(1.0f, HapticMath.scaleFraction(0.95f, 1.0f), 0.001f)
    }

    @Test
    fun cooldownAndPriorityProtectCriticalAndConfirmCues() {
        assertTrue(HapticMath.shouldAcceptTrigger(HapticCue.COLLISION_IMPACT, 1000L, 0L, 980L, 0))
        // Low-priority tick shortly after collision (within 220ms) should yield so impact waveform isn't clipped
        assertFalse(HapticMath.shouldAcceptTrigger(HapticCue.ROAD_SURFACE, 1180L, 800L, 1000L, HapticCue.COLLISION_IMPACT.priority))
        // Trackpad move obeys 45ms cooldown
        assertFalse(HapticMath.shouldAcceptTrigger(HapticCue.TRACKPAD_MOVE, 1020L, 1000L, 1000L, 0))
        assertTrue(HapticMath.shouldAcceptTrigger(HapticCue.TRACKPAD_MOVE, 1045L, 1000L, 1000L, 0))
        // Road surface obeys 160ms cooldown so it never buzzes continuously
        assertFalse(HapticMath.shouldAcceptTrigger(HapticCue.ROAD_SURFACE, 1100L, 1000L, 1000L, 0))
        assertTrue(HapticMath.shouldAcceptTrigger(HapticCue.ROAD_SURFACE, 1160L, 1000L, 1000L, 0))
    }

    @Test
    fun cueGatingRespectsBlinkerWarningsAndFfbToggles() {
        val base = ControllerSettings()
        assertFalse(HapticMath.isCueAllowed(HapticCue.BLINKER_RELAY, base))
        assertTrue(HapticMath.isCueAllowed(HapticCue.BLINKER_RELAY, base.copy(blinkerHapticEnabled = true)))
        assertTrue(HapticMath.isCueAllowed(HapticCue.OVERSPEED_WARN, base))
        assertFalse(HapticMath.isCueAllowed(HapticCue.OVERSPEED_WARN, base.copy(warningHapticsEnabled = false)))
        assertFalse(HapticMath.isCueAllowed(HapticCue.COLLISION_IMPACT, base.copy(forceFeedbackEnabled = false)))
        assertFalse(HapticMath.isCueAllowed(HapticCue.STEER_CENTER, base.copy(steeringHapticTension = false)))
        assertTrue(HapticMath.isCueAllowed(HapticCue.EV_MOTOR_READY, base))
        assertTrue(HapticMath.isCueAllowed(HapticCue.EV_REGEN_ENGAGE, base))
        assertTrue(HapticMath.isCueAllowed(HapticCue.LOW_BATTERY_WARN, base))
        assertFalse(HapticMath.isCueAllowed(HapticCue.LOW_BATTERY_WARN, base.copy(warningHapticsEnabled = false)))
        assertFalse(base.hapticFollowSystemTouch)
    }

    @Test
    fun powertrainResolutionSupportsAutoAndManualOverridesForTrucksAndBuses() {
        val evTelem = TruckTelemetryV2(evFlags = CockpitProtocol.EV_FLAG_POWERTRAIN_BEV)
        val dieselTelem = TruckTelemetryV2(evFlags = 0)
        val evSched = TripSchedule(flags = CockpitProtocol.SCHEDULE_FLAG_EV_POWERTRAIN)

        assertTrue(resolveIsElectricVehicle("AUTO", evTelem))
        assertTrue(resolveIsElectricVehicle("AUTO", dieselTelem, evSched))
        assertFalse(resolveIsElectricVehicle("AUTO", dieselTelem))
        assertTrue(resolveIsElectricVehicle("ELECTRIC", dieselTelem))
        assertFalse(resolveIsElectricVehicle("DIESEL", evTelem, evSched))
    }

    @Test
    fun coachAutoDetectOnlyTransitionsOnEdgesSoManualOverrideSticks() {
        // Frame 1: bus detected -> auto-enables coach mode
        val (m1, p1) = resolveCoachAutoDetect(null, currentBusDetected = true, currentCoachMode = false, autoDetectEnabled = true)
        assertTrue(m1)
        assertTrue(p1)

        // User manually switches back to TRUCK while bus job telemetry keeps arriving -> stays TRUCK!
        val (m2, p2) = resolveCoachAutoDetect(p1, currentBusDetected = true, currentCoachMode = false, autoDetectEnabled = true)
        assertFalse(m2)
        assertTrue(p2)

        // Job ends -> stays false
        val (m3, p3) = resolveCoachAutoDetect(p2, currentBusDetected = false, currentCoachMode = false, autoDetectEnabled = true)
        assertFalse(m3)
        assertFalse(p3)

        // New bus job starts (rising edge) -> auto-switches to Coach!
        val (m4, _) = resolveCoachAutoDetect(p3, currentBusDetected = true, currentCoachMode = false, autoDetectEnabled = true)
        assertTrue(m4)
    }

    @Test
    fun continuousBlinkerRelayCooldownMatchesFlashCadence() {
        assertTrue(HapticMath.shouldAcceptTrigger(HapticCue.BLINKER_RELAY, 1000L, 500L, 500L, 0))
        assertFalse(HapticMath.shouldAcceptTrigger(HapticCue.BLINKER_RELAY, 1100L, 1000L, 1000L, 0))
        assertTrue(HapticMath.shouldAcceptTrigger(HapticCue.BLINKER_RELAY, 1450L, 1000L, 1000L, 0))
    }

    @Test
    fun fixedAmplitudePulseWidthScalesContinuouslyWithStrength() {
        val lowScale = HapticMath.scaleFraction(1.0f, 0.2f)
        val highScale = HapticMath.scaleFraction(1.0f, 1.0f)
        val lowMs = HapticMath.scalePulseMs(22L, lowScale, minMs = 10L, maxMs = 40L)
        val highMs = HapticMath.scalePulseMs(22L, highScale, minMs = 10L, maxMs = 40L)
        assertTrue("High strength pulse ($highMs ms) must exceed low strength pulse ($lowMs ms)", highMs > lowMs)
    }

    @Test
    fun coachVehicleFlagsWorkIndependentlyOfActiveBusJob() {
        val coachTelem = TruckTelemetryV2(evFlags = CockpitProtocol.EV_FLAG_COACH_VEHICLE)
        val coachSched = TripSchedule(flags = CockpitProtocol.SCHEDULE_FLAG_COACH_VEHICLE)
        assertTrue(coachTelem.isCoachVehicle)
        assertTrue(coachSched.isCoachVehicle)
        assertFalse(TruckTelemetryV2().isCoachVehicle)
        assertFalse(TripSchedule().isCoachVehicle)
    }
}
