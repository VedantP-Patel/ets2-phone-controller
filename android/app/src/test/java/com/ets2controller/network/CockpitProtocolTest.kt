package com.ets2controller.network

import com.ets2controller.ui.Ets2MapAtlas
import com.ets2controller.ui.computeScheduleDelta
import com.ets2controller.ui.formatEts2GameClock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class CockpitProtocolTest {

    @Test
    fun packControlPacketProducesValid37ByteV4FrameWithHiMaskAndChecksum() {
        val buf = ByteArray(CockpitProtocol.UPLINK_SIZE)
        val lo = (1L shl 5) or (1L shl 40)
        val hi = (1L shl 0) or (1L shl 19) // bits 64 & 83
        CockpitProtocol.packControlPacket(
            out = buf,
            flags = 0x03,
            sequenceId = 42,
            clientTimestampMs = 1234,
            buttonMask = lo,
            buttonMaskHi = hi,
            steering = -0.5f,
            throttle = 1.0f,
            brake = 0.25f,
            clutch = 0.0f,
            lookX = 0.5f,
            lookY = -0.25f
        )

        assertEquals(37, buf.size)
        assertTrue(CockpitProtocol.verifyXor(buf, CockpitProtocol.UPLINK_SIZE))
        val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(CockpitProtocol.MAGIC, bb.short)
        assertEquals(CockpitProtocol.VERSION, bb.get())
        assertEquals(0x03.toByte(), bb.get())
        assertEquals(42.toShort(), bb.short)
        assertEquals(1234.toShort(), bb.short)
        assertEquals(lo, bb.long)
        assertEquals(hi, bb.long)
    }

    @Test
    fun decodeTelemetryPacketV4AndLegacyV3ValidateChecksumAndFields() {
        // V4 76-byte EV + exact-unit packet check
        val buf = ByteArray(CockpitProtocol.DOWNLINK_SIZE)
        val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
        bb.putShort(CockpitProtocol.MAGIC)
        bb.put(CockpitProtocol.VERSION)
        bb.put((1 shl 5).toByte()) // SAFETY_AUTO_TRANSMISSION
        bb.putFloat(82.5f)         // speedKmh
        bb.putFloat(1450f)         // engineRpm
        bb.putFloat(2200f)         // maxRpm
        bb.putFloat(8.2f)          // airPressureBar
        bb.put(12.toByte())        // gear
        bb.put(12.toByte())        // forwardGears
        bb.put(78.toByte())        // fuelPercent
        bb.put(91.toByte())        // adbluePercent
        bb.put(80.toByte())        // speedLimitKmh
        bb.put(80.toByte())        // cruiseSpeedKmh
        bb.put(3.toByte())         // truckDamagePct
        bb.put(2.toByte())         // retarderLevel
        bb.put(1.toByte())         // accDistanceLevel
        bb.put(15.toByte())        // lateralG100 -> 0.15
        bb.put((-20).toByte())     // longitudinalG100 -> -0.20
        bb.put(180.toByte())       // rumbleLarge
        bb.put(45.toByte())        // rumbleSmall
        bb.putShort(0x0041)        // dashboardFlags
        bb.putShort(320)           // routeDistanceKm
        bb.putShort(240)           // routeTimeMin
        bb.putShort(65530.toShort()) // echoTimestampMs (near 16-bit wrap)
        bb.putShort(92)            // oilTempC
        bb.putShort(84)            // waterTempC
        bb.put(244.toByte())       // batteryVolts10 -> 24.4V
        bb.putFloat(-22200.5f)     // worldX
        bb.putFloat(-2900.25f)     // worldZ
        bb.putFloat(135.5f)        // headingDeg
        bb.putInt(5 * 1440 + 8 * 60 + 15) // gameTimeMin -> Sat 8:15
        bb.put(64.toByte())        // passengerSatisfactionPct
        bb.put(1.toByte())         // busStageCurrent
        bb.put(4.toByte())         // busStageCount
        bb.putShort(805.toShort()) // cruiseSpeed10 -> 80.5 km/h (50.0 mph exact)
        bb.putShort(966.toShort()) // speedLimit10 -> 96.6 km/h (60.0 mph exact)
        val evMask = CockpitProtocol.EV_FLAG_POWERTRAIN_BEV or CockpitProtocol.EV_FLAG_REGEN_ACTIVE or CockpitProtocol.EV_FLAG_ADBLUE_NONE or CockpitProtocol.EV_FLAG_MOTOR_ACTIVE
        bb.put(evMask.toByte())
        bb.putShort((-165).toShort()) // motorPowerKw (-165 kW regen)
        bb.putShort(312.toShort())    // rangeKm (312 km)
        bb.put(0.toByte())            // reservedEv
        buf[CockpitProtocol.DOWNLINK_SIZE - 1] =
            CockpitProtocol.computeXor(buf, CockpitProtocol.DOWNLINK_SIZE - 1)

        val decoded = CockpitProtocol.decodeTelemetryPacket(buf, CockpitProtocol.DOWNLINK_SIZE, 65542L)
        assertNotNull(decoded)
        assertEquals(82.5f, decoded!!.telemetry.speedKmh, 0.01f)
        assertEquals(80.5f, decoded.telemetry.cruiseSpeedKmh, 0.05f)
        assertEquals(96.6f, decoded.telemetry.speedLimitKmh, 0.05f)
        assertEquals(12, decoded.telemetry.roundTripPingMs)
        assertEquals(180, decoded.rumbleLarge)
        assertEquals(45, decoded.rumbleSmall)
        assertEquals(92, decoded.telemetry.oilTempC)
        assertEquals(84, decoded.telemetry.waterTempC)
        assertEquals(24.4f, decoded.telemetry.batteryVolts, 0.05f)
        assertEquals(-22200.5f, decoded.telemetry.worldX, 0.01f)
        assertEquals(-2900.25f, decoded.telemetry.worldZ, 0.01f)
        assertEquals(135.5f, decoded.telemetry.headingDeg, 0.01f)
        assertEquals(64, decoded.telemetry.passengerSatisfactionPct)
        assertEquals(1, decoded.telemetry.busStageCurrent)
        assertEquals(4, decoded.telemetry.busStageCount)
        assertTrue(decoded.telemetry.isEvPowertrainDetected)
        assertTrue(decoded.telemetry.isRegenActive)
        assertTrue(decoded.telemetry.hasNoAdblue)
        assertTrue(decoded.telemetry.isTractionMotorActive)
        assertEquals(-165, decoded.telemetry.motorPowerKw)
        assertEquals(312, decoded.telemetry.rangeKm)
        assertEquals("Sat 8:15", formatEts2GameClock(decoded.telemetry.gameTimeMin))
        assertTrue((decoded.telemetry.safetyFlags and (1 shl 5)) != 0)

        // Legacy V4 70-byte compatibility
        val v4_70 = buf.copyOfRange(0, CockpitProtocol.DOWNLINK_SIZE_V4_70)
        v4_70[CockpitProtocol.DOWNLINK_SIZE_V4_70 - 1] =
            CockpitProtocol.computeXor(v4_70, CockpitProtocol.DOWNLINK_SIZE_V4_70 - 1)
        val dec70 = CockpitProtocol.decodeTelemetryPacket(v4_70, CockpitProtocol.DOWNLINK_SIZE_V4_70, 65542L)
        assertNotNull(dec70)
        assertEquals(96.6f, dec70!!.telemetry.speedLimitKmh, 0.05f)
        assertFalse(dec70.telemetry.isEvPowertrainDetected)

        // Legacy V3 47-byte compatibility
        val v3 = buf.copyOfRange(0, CockpitProtocol.DOWNLINK_SIZE_V3)
        v3[2] = CockpitProtocol.VERSION_V3
        v3[CockpitProtocol.DOWNLINK_SIZE_V3 - 1] =
            CockpitProtocol.computeXor(v3, CockpitProtocol.DOWNLINK_SIZE_V3 - 1)
        val decV3 = CockpitProtocol.decodeTelemetryPacket(v3, CockpitProtocol.DOWNLINK_SIZE_V3, 65542L)
        assertNotNull(decV3)
        assertEquals(82.5f, decV3!!.telemetry.speedKmh, 0.01f)
        assertEquals(255, decV3.telemetry.passengerSatisfactionPct)

        // Corrupt a byte -> checksum should reject
        buf[10] = (buf[10].toInt() xor 0xFF).toByte()
        assertNull(CockpitProtocol.decodeTelemetryPacket(buf, CockpitProtocol.DOWNLINK_SIZE, 65542L))
    }

    @Test
    fun packUiMouseAndDecodeScheduleAndRadioValidateChecksums() {
        val cmdPkt = CockpitProtocol.packUiCommand(UiNavCommand.COACH_DRIVE, 0)
        assertEquals(CockpitProtocol.UI_CMD_SIZE, cmdPkt.size)
        assertTrue(CockpitProtocol.verifyXor(cmdPkt, cmdPkt.size))

        val mousePkt = CockpitProtocol.packMouseCommand(-18, 24, MouseActions.LEFT_CLICK or MouseActions.WHEEL_UP)
        assertEquals(CockpitProtocol.MOUSE_CMD_SIZE, mousePkt.size)
        assertTrue(CockpitProtocol.verifyXor(mousePkt, mousePkt.size))
        val mbb = ByteBuffer.wrap(mousePkt).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(CockpitProtocol.MAGIC_MOUSE, mbb.short)
        assertEquals((-18).toByte(), mbb.get())
        assertEquals(24.toByte(), mbb.get())
        assertEquals((MouseActions.LEFT_CLICK or MouseActions.WHEEL_UP).toByte(), mbb.get())

        val radioPayload = "TruckersFM\tSim radio\tEN\thttps://radio.truckers.fm/".toByteArray(Charsets.UTF_8)
        val radioBuf = ByteArray(CockpitProtocol.RADIO_HEADER_SIZE + radioPayload.size + 1)
        val rbb = ByteBuffer.wrap(radioBuf).order(ByteOrder.LITTLE_ENDIAN)
        rbb.putShort(CockpitProtocol.MAGIC_RADIO_ROW)
        rbb.putShort(0)
        rbb.putShort(329)
        rbb.put(1)
        rbb.putShort(320)
        rbb.putShort(radioPayload.size.toShort())
        System.arraycopy(radioPayload, 0, radioBuf, CockpitProtocol.RADIO_HEADER_SIZE, radioPayload.size)
        radioBuf[radioBuf.size - 1] = CockpitProtocol.computeXor(radioBuf, radioBuf.size - 1)

        val decodedRadio = CockpitProtocol.decodeRadioRow(radioBuf, radioBuf.size)
        assertNotNull(decodedRadio)
        assertEquals(329, decodedRadio!!.first)
        assertEquals("TruckersFM", decodedRadio.second.name)

        // TripSchedule 0x4536
        val schedStr = "Rotterdam\tParis\t8000\tbus_market\n" +
            "0\tRotterdam\t7390\t7390\t7410\t7410\t44\t0\tstart\n" +
            "1\tAntwerp\t7695\t7712\t7705\t0\t0\t12\tstop"
        val schedPayload = schedStr.toByteArray(Charsets.UTF_8)
        val schedBuf = ByteArray(CockpitProtocol.SCHEDULE_HEADER_SIZE + schedPayload.size + 1)
        val sbb = ByteBuffer.wrap(schedBuf).order(ByteOrder.LITTLE_ENDIAN)
        sbb.putShort(CockpitProtocol.MAGIC_SCHEDULE)
        sbb.put(2) // bus
        sbb.put(2) // stopCount
        sbb.put(1) // currentStop
        sbb.putShort(0) // flags
        sbb.putShort(44) // totalPax
        sbb.putShort(schedPayload.size.toShort())
        System.arraycopy(schedPayload, 0, schedBuf, CockpitProtocol.SCHEDULE_HEADER_SIZE, schedPayload.size)
        schedBuf[schedBuf.size - 1] = CockpitProtocol.computeXor(schedBuf, schedBuf.size - 1)

        val decodedSched = CockpitProtocol.decodeTripSchedule(schedBuf, schedBuf.size)
        assertNotNull(decodedSched)
        assertEquals(2, decodedSched!!.mode)
        assertFalse(decodedSched.isVersionCapsKnown)
        assertTrue(decodedSched.isCoachSupportedByGame)
        assertFalse(decodedSched.isClassicUiGame)
        assertEquals("Rotterdam", decodedSched.sourceCity)
        assertEquals("Paris", decodedSched.destCity)
        assertEquals(44, decodedSched.totalPassengers)
        assertEquals(2, decodedSched.stops.size)
        assertEquals("Antwerp", decodedSched.stops[1].name)

        // Zero-copy offset decode check for TripSchedule & RadioRow + Classic <=1.57 + EV powertrain flags
        val padded = ByteArray(16 + schedBuf.size)
        val classicFlags = CockpitProtocol.SCHEDULE_FLAG_CAPS_KNOWN or CockpitProtocol.SCHEDULE_FLAG_CLASSIC_UI or CockpitProtocol.SCHEDULE_FLAG_EV_POWERTRAIN
        sbb.putShort(5, classicFlags.toShort())
        schedBuf[schedBuf.size - 1] = CockpitProtocol.computeXor(schedBuf, schedBuf.size - 1)
        System.arraycopy(schedBuf, 0, padded, 16, schedBuf.size)
        val classicSched = CockpitProtocol.decodeTripSchedule(padded, schedBuf.size, offset = 16)
        assertNotNull(classicSched)
        assertTrue(classicSched!!.isVersionCapsKnown)
        assertFalse(classicSched.isCoachSupportedByGame)
        assertTrue(classicSched.isClassicUiGame)
        assertTrue(classicSched.isEvPowertrain)

        val paddedRadio = ByteArray(10 + radioBuf.size)
        System.arraycopy(radioBuf, 0, paddedRadio, 10, radioBuf.size)
        val offsetRadio = CockpitProtocol.decodeRadioRow(paddedRadio, radioBuf.size, offset = 10)
        assertNotNull(offsetRadio)
        assertEquals("TruckersFM", offsetRadio!!.second.name)

        // Base v4 66-byte telemetry packet check + offset check
        val v4Base = ByteArray(CockpitProtocol.DOWNLINK_SIZE_V4_BASE)
        val b4 = ByteBuffer.wrap(v4Base).order(ByteOrder.LITTLE_ENDIAN)
        b4.putShort(CockpitProtocol.MAGIC)
        b4.put(CockpitProtocol.VERSION)
        b4.put(0) // safetyFlags
        b4.putFloat(72.0f) // speedKmh
        b4.putFloat(1300f) // engineRpm
        b4.putFloat(2200f) // maxRpm
        b4.putFloat(8.0f)  // airPressureBar
        v4Base[62] = 75.toByte() // passengerSatisfactionPct
        v4Base[CockpitProtocol.DOWNLINK_SIZE_V4_BASE - 1] =
            CockpitProtocol.computeXor(v4Base, CockpitProtocol.DOWNLINK_SIZE_V4_BASE - 1)
        val paddedBase = ByteArray(8 + v4Base.size)
        System.arraycopy(v4Base, 0, paddedBase, 8, v4Base.size)
        val decBase = CockpitProtocol.decodeTelemetryPacket(paddedBase, CockpitProtocol.DOWNLINK_SIZE_V4_BASE, 65542L, offset = 8)
        assertNotNull(decBase)
        assertEquals(72.0f, decBase!!.telemetry.speedKmh, 0.01f)
        assertEquals(75, decBase.telemetry.passengerSatisfactionPct)

        val lateDelta = computeScheduleDelta(7695, 7712)!!
        assertTrue(lateDelta.isLate)
        assertEquals("+17 min", lateDelta.label)
        val onTimeDelta = computeScheduleDelta(7390, 7391)!!
        assertFalse(onTimeDelta.isLate)
        assertEquals("on time", onTimeDelta.label)
        assertEquals("Antwerp", Ets2MapAtlas.findByName("Antwerp")?.name)
    }
}
