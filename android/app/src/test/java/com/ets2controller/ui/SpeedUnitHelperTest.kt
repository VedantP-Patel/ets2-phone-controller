package com.ets2controller.ui

import com.ets2controller.network.TruckTelemetryV2
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeedUnitHelperTest {

    @Test
    fun autoModeDetectsUkAreaAndImperialLimitsVsEuMetricLimits() {
        // Exact UK 60 mph limit = 96.56 km/h, 50 mph cruise = 80.47 km/h
        val ukTelem = TruckTelemetryV2(
            speedKmh = 96.5f,
            speedLimitKmh = 96.6f,
            cruiseSpeedKmh = 80.5f,
            worldX = -39300f,
            worldZ = -7000f,
            dashboardFlags = 1 shl 6 // DASH_CRUISE_ACTIVE
        )
        val ukState = resolveSpeedDisplay("AUTO", ukTelem)
        assertTrue(ukState.useMph)
        assertEquals("mph", ukState.unitLabel)
        assertEquals(60, ukState.limit)
        assertEquals(50, ukState.cruise)
        assertEquals(60, ukState.speed)
        assertNull(ukState.roadSignSubLabel)

        // Mainland Europe 80 km/h limit & 80 km/h cruise
        val euTelem = TruckTelemetryV2(
            speedKmh = 80f,
            speedLimitKmh = 80f,
            cruiseSpeedKmh = 80f,
            worldX = 12300f,
            worldZ = -8900f
        )
        val euState = resolveSpeedDisplay("AUTO", euTelem)
        assertFalse(euState.useMph)
        assertEquals("km/h", euState.unitLabel)
        assertEquals(80, euState.limit)
        assertEquals(80, euState.cruise)
    }

    @Test
    fun manualUnitOverridePreservesCruiseAndShowsMixedAreaSubLabel() {
        // User forced KM/H while driving inside UK 60 mph road
        val ukTelem = TruckTelemetryV2(
            speedKmh = 80.5f,
            speedLimitKmh = 96.6f,
            cruiseSpeedKmh = 80.5f,
            worldX = -39300f,
            worldZ = -7000f
        )
        val forcedKm = resolveSpeedDisplay("KMH", ukTelem)
        assertFalse(forcedKm.useMph)
        assertEquals(81, forcedKm.cruise)
        assertEquals(97, forcedKm.limit)
        assertEquals("60 mph", forcedKm.roadSignSubLabel)

        // Switching to MPH updates both cruise and limit without losing 50 mph exact value
        val forcedMph = resolveSpeedDisplay("MPH", ukTelem)
        assertTrue(forcedMph.useMph)
        assertEquals(50, forcedMph.cruise)
        assertEquals(60, forcedMph.limit)
    }

    @Test
    fun ets2UseMphFlagActivatesMphInAutoModeEvenOnEuRoads() {
        val flagTelem = TruckTelemetryV2(
            speedKmh = 80.5f,
            speedLimitKmh = 80f,
            cruiseSpeedKmh = 80.5f,
            safetyFlags = 1 shl 7 // SAFETY_ETS2_USE_MPH
        )
        val state = resolveSpeedDisplay("AUTO", flagTelem)
        assertTrue(state.useMph)
        assertEquals("ETS2 MPH", state.autoReason)
        assertEquals(50, state.cruise)
        assertEquals("80 km/h", state.roadSignSubLabel)
    }
}
