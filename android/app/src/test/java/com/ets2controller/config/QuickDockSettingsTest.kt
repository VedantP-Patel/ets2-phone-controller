package com.ets2controller.config

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class QuickDockSettingsTest {

    @Test
    fun normalizeQuickDockBitsPadsDeduplicatesAndAcceptsCoachBits64To83() {
        assertEquals(DEFAULT_QUICK_DOCK_BITS, normalizeQuickDockBits(emptyList()))
        assertEquals(COACH_QUICK_DOCK_BITS, normalizeQuickDockBits(emptyList(), COACH_QUICK_DOCK_BITS))
        assertEquals(
            listOf(64, 83, 22, 1, 2, 58, 54, 55),
            normalizeQuickDockBits(listOf(64, 64, 83, 999, -5, 22))
        )
        val trimmed = normalizeQuickDockBits(listOf(10, 11, 12, 13, 14, 15, 16, 17, 18, 19))
        assertEquals(listOf(10, 11, 12, 13, 14, 15, 16, 17), trimmed)
    }

    @Test
    fun swapQuickDockSlotsExchangesValidNeighborsAndIgnoresInvalid() {
        val base = listOf(1, 2, 22, 58, 54, 55, 32, 59)
        assertEquals(listOf(2, 1, 22, 58, 54, 55, 32, 59), swapQuickDockSlots(base, 0, 1))
        assertEquals(base, swapQuickDockSlots(base, 0, -1))
        assertEquals(base, swapQuickDockSlots(base, 0, 8))
        assertEquals(base, swapQuickDockSlots(base, 3, 3))
    }

    @Test
    fun placeInQuickDockSlotSupportsBitsUpToMaxControlBitAndModePresets() {
        val base = listOf(1, 2, 22, 58, 54, 55, 32, 59)
        assertEquals(
            listOf(64, 2, 22, 58, 54, 55, 32, 59),
            placeInQuickDockSlot(base, 0, 64)
        )
        assertEquals(
            listOf(22, 2, 1, 58, 54, 55, 32, 59),
            placeInQuickDockSlot(base, 0, 22)
        )
        val s = ControllerSettings(coachMode = true, radioUsePhoneStream = true)
        assertEquals(COACH_QUICK_DOCK_BITS, s.activeQuickDockBits)
        assertTrue(s.radioUsePhoneStream)
        assertEquals(DEFAULT_QUICK_DOCK_BITS, s.copy(coachMode = false).activeQuickDockBits)
    }
}
