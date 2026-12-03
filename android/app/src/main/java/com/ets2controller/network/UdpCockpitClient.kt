package com.ets2controller.network

import android.content.Context
import android.net.wifi.WifiManager
import android.os.SystemClock
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

data class TruckTelemetryV2(
    val speedKmh: Float = 0f,
    val engineRpm: Float = 0f,
    val maxRpm: Float = 2500f,
    val airPressureBar: Float = 8.5f,
    val gear: Int = 0,
    val forwardGears: Int = 12,
    val fuelPercent: Int = 100,
    val adbluePercent: Int = 100,
    val speedLimitKmh: Float = 0f,
    val cruiseSpeedKmh: Float = 0f,
    val truckDamagePct: Int = 0,
    val retarderLevel: Int = 0,
    val accDistanceLevel: Int = 0,
    val lateralG: Float = 0f,
    val longitudinalG: Float = 0f,
    val dashboardFlags: Int = 0,
    val safetyFlags: Int = 0,
    val routeDistanceKm: Int = 0,
    val routeTimeMin: Int = 0,
    val roundTripPingMs: Int = 0,
    val oilTempC: Int = 0,
    val waterTempC: Int = 0,
    val batteryVolts: Float = 0f,
    val worldX: Float = 0f,
    val worldZ: Float = 0f,
    val headingDeg: Float = 0f,
    val gameTimeMin: Int = 0,
    val passengerSatisfactionPct: Int = 255, // 0..100, 255 = inactive
    val busStageCurrent: Int = 0,
    val busStageCount: Int = 0,
    val evFlags: Int = 0,
    val motorPowerKw: Int = 0,
    val rangeKm: Int = 0
) {
    val isLeftBlinker: Boolean get() = (dashboardFlags and (1 shl 0)) != 0
    val isRightBlinker: Boolean get() = (dashboardFlags and (1 shl 1)) != 0
    val isHazard: Boolean get() = (dashboardFlags and (1 shl 2)) != 0
    val isParkBrake: Boolean get() = (dashboardFlags and (1 shl 3)) != 0
    val isEngineRunning: Boolean get() = (dashboardFlags and (1 shl 4)) != 0
    val isLowAir: Boolean get() = (dashboardFlags and (1 shl 5)) != 0
    val isCruiseActive: Boolean get() = (dashboardFlags and (1 shl 6)) != 0
    val isRetarderActive: Boolean get() = (dashboardFlags and (1 shl 7)) != 0
    val isEngineBrakeActive: Boolean get() = (dashboardFlags and (1 shl 8)) != 0
    val isLowBeams: Boolean get() = (dashboardFlags and (1 shl 9)) != 0
    val isHighBeams: Boolean get() = (dashboardFlags and (1 shl 10)) != 0
    val isBeacons: Boolean get() = (dashboardFlags and (1 shl 11)) != 0
    val isWipersActive: Boolean get() = (dashboardFlags and (1 shl 12)) != 0
    val isDiffLock: Boolean get() = (dashboardFlags and (1 shl 13)) != 0
    val isTruckLiftAxle: Boolean get() = (dashboardFlags and (1 shl 14)) != 0
    val isTrailerLiftAxle: Boolean get() = (dashboardFlags and (1 shl 15)) != 0

    val isTrailerConnected: Boolean get() = (safetyFlags and (1 shl 0)) != 0
    val isBlindSpotLeft: Boolean get() = (safetyFlags and (1 shl 1)) != 0
    val isBlindSpotRight: Boolean get() = (safetyFlags and (1 shl 2)) != 0
    val isCollisionWarning: Boolean get() = (safetyFlags and (1 shl 3)) != 0
    val isLkaActive: Boolean get() = (safetyFlags and (1 shl 4)) != 0
    val isParkLights: Boolean get() = (safetyFlags and (1 shl 6)) != 0
    val isEts2UseMph: Boolean get() = (safetyFlags and (1 shl 7)) != 0

    val isEvPowertrainDetected: Boolean get() = (evFlags and CockpitProtocol.EV_FLAG_POWERTRAIN_BEV) != 0
    val isRegenActive: Boolean get() = (evFlags and CockpitProtocol.EV_FLAG_REGEN_ACTIVE) != 0
    val hasNoAdblue: Boolean get() = adbluePercent == 255 || (evFlags and CockpitProtocol.EV_FLAG_ADBLUE_NONE) != 0
    val isTractionMotorActive: Boolean get() = (evFlags and CockpitProtocol.EV_FLAG_MOTOR_ACTIVE) != 0 || isEngineRunning
    val isScsLowEnergyWarn: Boolean get() = (evFlags and CockpitProtocol.EV_FLAG_FUEL_LOW_SCS) != 0 || fuelPercent in 1..15
    val isCoachVehicle: Boolean get() = (evFlags and CockpitProtocol.EV_FLAG_COACH_VEHICLE) != 0
}

data class DecodedTelemetryFrame(
    val telemetry: TruckTelemetryV2,
    val rumbleLarge: Int,
    val rumbleSmall: Int
)

data class RadioStation(
    val index: Int,
    val name: String,
    val genre: String,
    val country: String,
    val bitrate: Int,
    val isFavorite: Boolean,
    val url: String
)

data class StopScheduleEntry(
    val index: Int,
    val name: String,
    val plannedArrivalMin: Int,
    val actualArrivalMin: Int,
    val plannedDepartureMin: Int,
    val actualDepartureMin: Int,
    val enteringPassengers: Int,
    val leavingPassengers: Int,
    val stopType: String
)

data class TripSchedule(
    val mode: Int = 0, // 0 = none, 1 = job, 2 = bus
    val currentStop: Int = 0,
    val flags: Int = 0,
    val totalPassengers: Int = 0,
    val sourceCity: String = "",
    val destCity: String = "",
    val deliveryDeadlineMin: Int = 0,
    val market: String = "",
    val stops: List<StopScheduleEntry> = emptyList()
) {
    val isVersionCapsKnown: Boolean get() = (flags and CockpitProtocol.SCHEDULE_FLAG_CAPS_KNOWN) != 0
    val isCoachSupportedByGame: Boolean get() = !isVersionCapsKnown || (flags and CockpitProtocol.SCHEDULE_FLAG_COACH_SUPPORTED) != 0
    val isClassicUiGame: Boolean get() = isVersionCapsKnown && (flags and CockpitProtocol.SCHEDULE_FLAG_CLASSIC_UI) != 0
    val isEvPowertrain: Boolean get() = (flags and CockpitProtocol.SCHEDULE_FLAG_EV_POWERTRAIN) != 0
    val isCoachVehicle: Boolean get() = (flags and CockpitProtocol.SCHEDULE_FLAG_COACH_VEHICLE) != 0
}

data class TrailPoint(
    val x: Float,
    val z: Float
)

object UiNavCommand {
    const val NONE: Byte = 0
    const val UP: Byte = 1
    const val DOWN: Byte = 2
    const val LEFT: Byte = 3
    const val RIGHT: Byte = 4
    const val TAB: Byte = 5
    const val ENTER: Byte = 6
    const val ESC: Byte = 7
    const val DELIVERY_OPT_1: Byte = 8
    const val DELIVERY_OPT_2: Byte = 9
    const val DELIVERY_OPT_3: Byte = 10
    const val DELIVERY_CONFIRM: Byte = 11
    const val RADIO_LIST_REQ: Byte = 12
    const val COACH_DRIVE: Byte = 13
    const val RADIO_WAKE: Byte = 14
    const val SCHEDULE_REQ: Byte = 15
}

object MouseActions {
    const val LEFT_CLICK = 1 shl 0
    const val RIGHT_CLICK = 1 shl 1
    const val WHEEL_UP = 1 shl 2
    const val WHEEL_DOWN = 1 shl 3
}

object CockpitProtocol {
    const val MAGIC: Short = 0x4532
    const val MAGIC_UI_CMD: Short = 0x4533
    const val MAGIC_RADIO_ROW: Short = 0x4534
    const val MAGIC_MOUSE: Short = 0x4535
    const val MAGIC_SCHEDULE: Short = 0x4536
    const val VERSION: Byte = 4
    const val VERSION_V3: Byte = 3
    const val PORT_CONTROL = 5005
    const val PORT_BEACON = 5006
    const val UPLINK_SIZE = 37
    const val DOWNLINK_SIZE = 76
    const val DOWNLINK_SIZE_V4_70 = 70
    const val DOWNLINK_SIZE_V4_BASE = 66
    const val DOWNLINK_SIZE_V3 = 47
    const val UI_CMD_SIZE = 5
    const val MOUSE_CMD_SIZE = 6
    const val RADIO_HEADER_SIZE = 11
    const val SCHEDULE_HEADER_SIZE = 11
    const val SCHEDULE_FLAG_CAPS_KNOWN = 1 shl 0
    const val SCHEDULE_FLAG_COACH_SUPPORTED = 1 shl 1
    const val SCHEDULE_FLAG_CLASSIC_UI = 1 shl 2
    const val SCHEDULE_FLAG_EV_POWERTRAIN = 1 shl 3
    const val SCHEDULE_FLAG_COACH_VEHICLE = 1 shl 4

    const val EV_FLAG_POWERTRAIN_BEV = 1 shl 0
    const val EV_FLAG_REGEN_ACTIVE = 1 shl 1
    const val EV_FLAG_ADBLUE_NONE = 1 shl 2
    const val EV_FLAG_MOTOR_ACTIVE = 1 shl 3
    const val EV_FLAG_FUEL_LOW_SCS = 1 shl 4
    const val EV_FLAG_COACH_VEHICLE = 1 shl 5

    fun computeXor(buf: ByteArray, dataLen: Int, offset: Int = 0): Byte {
        var cs = 0
        for (i in 0 until dataLen) cs = cs xor (buf[offset + i].toInt() and 0xFF)
        return cs.toByte()
    }

    fun verifyXor(buf: ByteArray, totalLen: Int, offset: Int = 0): Boolean {
        if (totalLen < 2 || offset < 0 || buf.size - offset < totalLen) return false
        return computeXor(buf, totalLen - 1, offset) == buf[offset + totalLen - 1]
    }

    fun packControlPacket(
        out: ByteArray,
        flags: Byte,
        sequenceId: Int,
        clientTimestampMs: Int,
        buttonMask: Long,
        buttonMaskHi: Long = 0L,
        steering: Float,
        throttle: Float,
        brake: Float,
        clutch: Float,
        lookX: Float,
        lookY: Float
    ) {
        val bb = ByteBuffer.wrap(out, 0, UPLINK_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        bb.putShort(MAGIC)
        bb.put(VERSION)
        bb.put(flags)
        bb.putShort((sequenceId and 0xFFFF).toShort())
        bb.putShort((clientTimestampMs and 0xFFFF).toShort())
        bb.putLong(buttonMask)
        bb.putLong(buttonMaskHi)
        bb.putShort((steering.coerceIn(-1f, 1f) * 32767f).toInt().toShort())
        bb.putShort((throttle.coerceIn(0f, 1f) * 65535f).toInt().toShort())
        bb.putShort((brake.coerceIn(0f, 1f) * 65535f).toInt().toShort())
        bb.putShort((clutch.coerceIn(0f, 1f) * 65535f).toInt().toShort())
        bb.putShort((lookX.coerceIn(-1f, 1f) * 32767f).toInt().toShort())
        bb.putShort((lookY.coerceIn(-1f, 1f) * 32767f).toInt().toShort())
        bb.put(computeXor(out, UPLINK_SIZE - 1))
    }

    fun decodeTelemetryPacket(buf: ByteArray, len: Int, nowElapsedMs: Long, offset: Int = 0): DecodedTelemetryFrame? {
        if (len != DOWNLINK_SIZE && len != DOWNLINK_SIZE_V4_70 && len != DOWNLINK_SIZE_V4_BASE && len != DOWNLINK_SIZE_V3) return null
        if (offset < 0 || buf.size - offset < len) return null
        val bb = ByteBuffer.wrap(buf, offset, len).order(ByteOrder.LITTLE_ENDIAN)
        val magic = bb.short
        val ver = bb.get()
        val expectedLen = when (ver) {
            VERSION -> when (len) {
                DOWNLINK_SIZE_V4_BASE -> DOWNLINK_SIZE_V4_BASE
                DOWNLINK_SIZE_V4_70 -> DOWNLINK_SIZE_V4_70
                else -> DOWNLINK_SIZE
            }
            VERSION_V3 -> DOWNLINK_SIZE_V3
            else -> return null
        }
        if (magic != MAGIC || len != expectedLen || !verifyXor(buf, expectedLen, offset)) return null

        val safety = bb.get().toInt() and 0xFF
        val speed = bb.float
        val rpm = bb.float
        val maxRpm = bb.float
        val air = bb.float
        val gear = bb.get().toInt()
        val fwdGears = bb.get().toInt() and 0xFF
        val fuel = bb.get().toInt() and 0xFF
        val adblue = bb.get().toInt() and 0xFF
        val limitLegacy = (bb.get().toInt() and 0xFF).toFloat()
        val cruiseLegacy = (bb.get().toInt() and 0xFF).toFloat()
        val damage = bb.get().toInt() and 0xFF
        val retarder = bb.get().toInt() and 0xFF
        val accDist = bb.get().toInt() and 0xFF
        val latG = bb.get().toInt() / 100f
        val longG = bb.get().toInt() / 100f
        val rLarge = bb.get().toInt() and 0xFF
        val rSmall = bb.get().toInt() and 0xFF
        val dashFlags = bb.short.toInt() and 0xFFFF
        val distKm = bb.short.toInt() and 0xFFFF
        val timeMin = bb.short.toInt() and 0xFFFF
        val echoTs = bb.short.toInt() and 0xFFFF
        val oilTempC = bb.short.toInt()
        val waterTempC = bb.short.toInt()
        val batteryVolts = (bb.get().toInt() and 0xFF) / 10f

        var worldX = 0f
        var worldZ = 0f
        var headingDeg = 0f
        var gameTimeMin = 0
        var paxSat = 255
        var stageCur = 0
        var stageCnt = 0
        var limitExact = limitLegacy
        var cruiseExact = cruiseLegacy
        var evFlags = 0
        var motorPowerKw = 0
        var rangeKm = 0
        if (ver == VERSION) {
            worldX = bb.float
            worldZ = bb.float
            headingDeg = bb.float
            gameTimeMin = bb.int
            paxSat = bb.get().toInt() and 0xFF
            stageCur = bb.get().toInt() and 0xFF
            stageCnt = bb.get().toInt() and 0xFF
            if (expectedLen >= DOWNLINK_SIZE_V4_70) {
                val cruise10 = bb.short.toInt() and 0xFFFF
                val limit10 = bb.short.toInt() and 0xFFFF
                cruiseExact = cruise10 / 10f
                limitExact = limit10 / 10f
            }
            if (expectedLen >= DOWNLINK_SIZE) {
                evFlags = bb.get().toInt() and 0xFF
                motorPowerKw = bb.short.toInt()
                rangeKm = bb.short.toInt() and 0xFFFF
                bb.get() // reservedEv
            }
        }

        val now16 = (nowElapsedMs and 0xFFFFL).toInt()
        val rtt = (now16 - echoTs) and 0xFFFF

        return DecodedTelemetryFrame(
            telemetry = TruckTelemetryV2(
                speedKmh = speed, engineRpm = rpm, maxRpm = maxRpm,
                airPressureBar = air, gear = gear, forwardGears = fwdGears,
                fuelPercent = fuel, adbluePercent = adblue,
                speedLimitKmh = limitExact, cruiseSpeedKmh = cruiseExact,
                truckDamagePct = damage, retarderLevel = retarder,
                accDistanceLevel = accDist, lateralG = latG, longitudinalG = longG,
                dashboardFlags = dashFlags, safetyFlags = safety,
                routeDistanceKm = distKm, routeTimeMin = timeMin,
                roundTripPingMs = rtt.coerceIn(0, 999),
                oilTempC = oilTempC, waterTempC = waterTempC, batteryVolts = batteryVolts,
                worldX = worldX, worldZ = worldZ, headingDeg = headingDeg,
                gameTimeMin = gameTimeMin,
                passengerSatisfactionPct = paxSat,
                busStageCurrent = stageCur, busStageCount = stageCnt,
                evFlags = evFlags, motorPowerKw = motorPowerKw, rangeKm = rangeKm
            ),
            rumbleLarge = rLarge,
            rumbleSmall = rSmall
        )
    }

    fun packUiCommand(cmd: Byte, arg: Byte = 0): ByteArray {
        val out = ByteArray(UI_CMD_SIZE)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        bb.putShort(MAGIC_UI_CMD)
        bb.put(cmd)
        bb.put(arg)
        out[4] = computeXor(out, 4)
        return out
    }

    fun packMouseCommand(dx: Int, dy: Int, actions: Int = 0): ByteArray {
        val out = ByteArray(MOUSE_CMD_SIZE)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        bb.putShort(MAGIC_MOUSE)
        bb.put(dx.coerceIn(-127, 127).toByte())
        bb.put(dy.coerceIn(-127, 127).toByte())
        bb.put((actions and 0xFF).toByte())
        out[5] = computeXor(out, 5)
        return out
    }

    fun decodeRadioRow(buf: ByteArray, len: Int, offset: Int = 0): Pair<Int, RadioStation>? {
        if (len < RADIO_HEADER_SIZE + 1 || offset < 0 || buf.size - offset < len) return null
        val bb = ByteBuffer.wrap(buf, offset, RADIO_HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        val magic = bb.short
        if (magic != MAGIC_RADIO_ROW) return null
        val index = bb.short.toInt() and 0xFFFF
        val total = bb.short.toInt() and 0xFFFF
        val flags = bb.get().toInt() and 0xFF
        val bitrate = bb.short.toInt() and 0xFFFF
        val payloadLen = bb.short.toInt() and 0xFFFF
        val expectedLen = RADIO_HEADER_SIZE + payloadLen + 1
        if (len != expectedLen || payloadLen > 512 || !verifyXor(buf, expectedLen, offset)) return null

        val raw = String(buf, offset + RADIO_HEADER_SIZE, payloadLen, Charsets.UTF_8)
        val parts = raw.split('\t', limit = 4)
        if (parts.size < 4) return null
        return total to RadioStation(
            index = index,
            name = parts[0],
            genre = parts[1],
            country = parts[2],
            bitrate = bitrate,
            isFavorite = (flags and 1) != 0,
            url = parts[3]
        )
    }

    fun decodeTripSchedule(buf: ByteArray, len: Int, offset: Int = 0): TripSchedule? {
        if (len < SCHEDULE_HEADER_SIZE + 1 || offset < 0 || buf.size - offset < len) return null
        val bb = ByteBuffer.wrap(buf, offset, SCHEDULE_HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        val magic = bb.short
        if (magic != MAGIC_SCHEDULE) return null
        val mode = bb.get().toInt() and 0xFF
        val stopCount = bb.get().toInt() and 0xFF
        val currentStop = bb.get().toInt() and 0xFF
        val schedFlags = bb.short.toInt() and 0xFFFF
        val totalPax = bb.short.toInt() and 0xFFFF
        val payloadLen = bb.short.toInt() and 0xFFFF
        val expectedLen = SCHEDULE_HEADER_SIZE + payloadLen + 1
        if (len != expectedLen || payloadLen > 768 || !verifyXor(buf, expectedLen, offset)) return null

        val raw = if (payloadLen > 0) String(buf, offset + SCHEDULE_HEADER_SIZE, payloadLen, Charsets.UTF_8) else ""
        val lines = if (raw.isEmpty()) emptyList() else raw.split('\n')
        val headerFields = lines.firstOrNull()?.split('\t') ?: emptyList()
        val stops = lines.drop(1).take(stopCount.coerceAtLeast(0)).mapNotNull { line ->
            val cols = line.split('\t')
            if (cols.size < 9) return@mapNotNull null
            StopScheduleEntry(
                index = cols[0].toIntOrNull() ?: 0,
                name = cols[1],
                plannedArrivalMin = cols[2].toIntOrNull() ?: 0,
                actualArrivalMin = cols[3].toIntOrNull() ?: 0,
                plannedDepartureMin = cols[4].toIntOrNull() ?: 0,
                actualDepartureMin = cols[5].toIntOrNull() ?: 0,
                enteringPassengers = cols[6].toIntOrNull() ?: 0,
                leavingPassengers = cols[7].toIntOrNull() ?: 0,
                stopType = cols[8]
            )
        }

        return TripSchedule(
            mode = mode,
            currentStop = currentStop,
            flags = schedFlags,
            totalPassengers = totalPax,
            sourceCity = headerFields.getOrNull(0) ?: "",
            destCity = headerFields.getOrNull(1) ?: "",
            deliveryDeadlineMin = headerFields.getOrNull(2)?.toIntOrNull() ?: 0,
            market = headerFields.getOrNull(3) ?: "",
            stops = stops
        )
    }
}

class UdpCockpitClient(
    context: Context,
    private val onTelemetryUpdate: (TruckTelemetryV2) -> Unit,
    private val onHapticPulse: (large: Int, small: Int) -> Unit,
    private val onConnectionState: (connected: Boolean, hostIp: String, pps: Int) -> Unit,
    private val onRadioStations: (List<RadioStation>) -> Unit = {},
    private val onTripSchedule: (TripSchedule) -> Unit = {},
    private val onTrailUpdate: (List<TrailPoint>) -> Unit = {}
) {
    companion object {
        const val MAGIC: Short = CockpitProtocol.MAGIC
        const val VERSION: Byte = CockpitProtocol.VERSION
        const val PORT_CONTROL = CockpitProtocol.PORT_CONTROL
        const val PORT_BEACON = CockpitProtocol.PORT_BEACON
        const val UPLINK_SIZE = CockpitProtocol.UPLINK_SIZE
        const val DOWNLINK_SIZE = CockpitProtocol.DOWNLINK_SIZE
    }

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("ets2_cockpit_net", Context.MODE_PRIVATE)
    private var multicastLock: WifiManager.MulticastLock? = null

    private val running = AtomicBoolean(false)
    private val targetHost = AtomicReference<InetAddress?>(null)
    private val lastTelemetryRxMs = AtomicLong(0L)

    private val heldButtonsLo = AtomicLong(0L)
    private val heldButtonsHi = AtomicLong(0L)
    private val pulseExpiryMap = ConcurrentHashMap<Int, Long>()
    private val pendingUiCmds = ConcurrentLinkedQueue<ByteArray>()
    private val radioMap = ConcurrentHashMap<Int, RadioStation>()
    private val radioTotal = AtomicInteger(0)
    @Volatile private var lastRadioNotifyMs = 0L

    private val trailLock = Any()
    private val trailBuffer = ArrayDeque<TrailPoint>(2000)
    @Volatile private var lastTrailEmitMs = 0L

    @Volatile var steeringProvider: () -> Float = { 0f }
    @Volatile var throttle: Float = 0f
    @Volatile var brake: Float = 0f
    @Volatile var clutch: Float = 0f
    @Volatile var lookX: Float = 0f
    @Volatile var lookY: Float = 0f
    @Volatile var coachSmoothMode: Boolean = false
    @Volatile var controlPort: Int = CockpitProtocol.PORT_CONTROL

    private var smoothedThrottle = 0f
    private var smoothedBrake = 0f

    private var txThread: Thread? = null
    private var rxThread: Thread? = null
    private var tcpRxThread: Thread? = null
    private var beaconThread: Thread? = null
    private val activeTcpSocket = AtomicReference<Socket?>(null)
    private val udpSocketRef = AtomicReference<DatagramSocket?>(null)

    init {
        val savedIp = prefs.getString("last_pc_ip", null)
        if (!savedIp.isNullOrBlank()) {
            parseIpv4Literal(savedIp)?.let { targetHost.set(it) }
        }
    }

    private fun parseIpv4Literal(ip: String): InetAddress? {
        val parts = ip.trim().split('.')
        if (parts.size != 4) return null
        val bytes = ByteArray(4)
        for (i in 0..3) {
            val v = parts[i].toIntOrNull() ?: return null
            if (v !in 0..255) return null
            bytes[i] = v.toByte()
        }
        return try {
            InetAddress.getByAddress(bytes)
        } catch (_: Exception) {
            null
        }
    }

    fun getSavedIp(): String = prefs.getString("last_pc_ip", "") ?: ""

    fun setManualHost(ip: String) {
        val trimmed = ip.trim()
        if (trimmed.isEmpty()) {
            prefs.edit().remove("last_pc_ip").apply()
            targetHost.set(null)
            activeTcpSocket.get()?.let { closeTcpSocket(it) }
            onConnectionState(false, "", 0)
            return
        }
        val addr = parseIpv4Literal(trimmed) ?: return
        targetHost.set(addr)
        activeTcpSocket.get()?.let { closeTcpSocket(it) }
        prefs.edit().putString("last_pc_ip", trimmed).apply()
        val alive = (SystemClock.elapsedRealtime() - lastTelemetryRxMs.get()) < 2000L
        onConnectionState(alive, trimmed, 0)
    }

    fun setButtonHeld(bitIndex: Int, pressed: Boolean) {
        if (bitIndex !in 0..127) return
        if (bitIndex < 64) {
            val mask = 1L shl bitIndex
            while (true) {
                val cur = heldButtonsLo.get()
                val next = if (pressed) (cur or mask) else (cur and mask.inv())
                if (heldButtonsLo.compareAndSet(cur, next)) break
            }
        } else {
            val mask = 1L shl (bitIndex - 64)
            while (true) {
                val cur = heldButtonsHi.get()
                val next = if (pressed) (cur or mask) else (cur and mask.inv())
                if (heldButtonsHi.compareAndSet(cur, next)) break
            }
        }
        triggerUrgentFlush()
    }

    fun clearHeldButtons() {
        heldButtonsLo.set(0L)
        heldButtonsHi.set(0L)
        pulseExpiryMap.clear()
        triggerUrgentFlush()
    }

    fun triggerPulse(bitIndex: Int, durationMs: Long = 150L) {
        if (bitIndex !in 0..127) return
        pulseExpiryMap[bitIndex] = SystemClock.elapsedRealtime() + durationMs
        triggerUrgentFlush()
    }

    fun triggerUrgentFlush() {
        txThread?.let { LockSupport.unpark(it) }
    }

    private fun enqueueUiPacket(pkt: ByteArray) {
        if (!running.get() || targetHost.get() == null) return
        while (pendingUiCmds.size >= 32) {
            pendingUiCmds.poll() ?: break
        }
        pendingUiCmds.offer(pkt)
        triggerUrgentFlush()
    }

    fun sendUiCommand(cmd: Byte, arg: Byte = 0) {
        enqueueUiPacket(CockpitProtocol.packUiCommand(cmd, arg))
    }

    fun sendMouseCommand(dx: Int, dy: Int, actions: Int = 0) {
        enqueueUiPacket(CockpitProtocol.packMouseCommand(dx, dy, actions))
    }

    fun requestRadioList() {
        radioMap.clear()
        radioTotal.set(0)
        sendUiCommand(UiNavCommand.RADIO_LIST_REQ)
    }

    fun requestSchedule() {
        sendUiCommand(UiNavCommand.SCHEDULE_REQ)
    }

    fun clearTrail() {
        synchronized(trailLock) {
            trailBuffer.clear()
        }
        onTrailUpdate(emptyList())
    }

    private fun handleRadioRow(total: Int, station: RadioStation) {
        radioTotal.set(total)
        radioMap[station.index] = station
        val now = SystemClock.elapsedRealtime()
        if (radioMap.size >= total || (now - lastRadioNotifyMs) > 180L) {
            lastRadioNotifyMs = now
            onRadioStations(radioMap.values.sortedBy { it.index })
        }
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return

        try {
            val wifi = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            multicastLock = wifi?.createMulticastLock("ets2_cockpit_beacon")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {}

        val socket = DatagramSocket().apply {
            soTimeout = 250
            reuseAddress = true
            broadcast = true
        }
        udpSocketRef.set(socket)

        beaconThread = Thread({
            var bSock: DatagramSocket? = null
            try {
                bSock = DatagramSocket(null).apply {
                    reuseAddress = true
                    bind(InetSocketAddress(PORT_BEACON))
                    soTimeout = 400
                }
                val buf = ByteArray(64)
                val pkt = DatagramPacket(buf, buf.size)
                while (running.get()) {
                    try {
                        bSock.receive(pkt)
                        val msg = String(pkt.data, 0, pkt.length, Charsets.UTF_8)
                        if (msg.startsWith("ETS2_COCKPIT_V")) {
                            val current = targetHost.get()
                            val rxAlive = (SystemClock.elapsedRealtime() - lastTelemetryRxMs.get()) < 1500L
                            if (current == null || !rxAlive) {
                                targetHost.set(pkt.address)
                                pkt.address.hostAddress?.let {
                                    prefs.edit().putString("last_pc_ip", it).apply()
                                }
                            }
                        }
                    } catch (_: SocketTimeoutException) {}
                }
            } catch (_: Exception) {
            } finally {
                bSock?.close()
            }
        }, "CockpitBeaconThread").apply { start() }

        rxThread = Thread({
            val buf = ByteArray(1536)
            val pkt = DatagramPacket(buf, buf.size)

            while (running.get()) {
                try {
                    socket.receive(pkt)
                    if (pkt.length < 2) continue
                    val magic = ((buf[0].toInt() and 0xFF) or ((buf[1].toInt() and 0xFF) shl 8)).toShort()
                    when (magic) {
                        CockpitProtocol.MAGIC -> {
                            val decoded = CockpitProtocol.decodeTelemetryPacket(buf, pkt.length, SystemClock.elapsedRealtime())
                            if (decoded != null) {
                                markTelemetryAlive()
                                val prev = targetHost.getAndSet(pkt.address)
                                if (prev?.hostAddress != pkt.address.hostAddress) {
                                    pkt.address.hostAddress?.let {
                                        prefs.edit().putString("last_pc_ip", it).apply()
                                    }
                                }
                                dispatchDecodedFrame(decoded)
                            }
                        }
                        CockpitProtocol.MAGIC_RADIO_ROW -> {
                            CockpitProtocol.decodeRadioRow(buf, pkt.length)?.let { (total, st) ->
                                handleRadioRow(total, st)
                            }
                        }
                        CockpitProtocol.MAGIC_SCHEDULE -> {
                            CockpitProtocol.decodeTripSchedule(buf, pkt.length)?.let(onTripSchedule)
                        }
                    }
                } catch (_: SocketTimeoutException) {
                } catch (_: Exception) {}
            }
        }, "CockpitRxThread").apply { start() }

        tcpRxThread = Thread({
            val streamBuf = ByteArray(4096)
            var streamLen = 0
            while (running.get()) {
                val tcp = activeTcpSocket.get()
                if (tcp == null || tcp.isClosed) {
                    streamLen = 0
                    try { Thread.sleep(50L) } catch (_: InterruptedException) {}
                    continue
                }
                try {
                    val input: InputStream = tcp.getInputStream()
                    val r = input.read(streamBuf, streamLen, streamBuf.size - streamLen)
                    if (r < 0) {
                        closeTcpSocket(tcp)
                        streamLen = 0
                        continue
                    }
                    streamLen += r
                    var cursor = 0
                    while (cursor + 3 <= streamLen) {
                        val magic = ((streamBuf[cursor].toInt() and 0xFF) or ((streamBuf[cursor + 1].toInt() and 0xFF) shl 8)).toShort()
                        if (magic == CockpitProtocol.MAGIC) {
                            val ver = streamBuf[cursor + 2]
                            val pktSize = when {
                                ver == CockpitProtocol.VERSION_V3 -> {
                                    if (cursor + CockpitProtocol.DOWNLINK_SIZE_V3 > streamLen) -1
                                    else CockpitProtocol.DOWNLINK_SIZE_V3
                                }
                                cursor + CockpitProtocol.DOWNLINK_SIZE <= streamLen &&
                                    CockpitProtocol.verifyXor(streamBuf, CockpitProtocol.DOWNLINK_SIZE, cursor) ->
                                    CockpitProtocol.DOWNLINK_SIZE
                                cursor + CockpitProtocol.DOWNLINK_SIZE_V4_70 <= streamLen &&
                                    CockpitProtocol.verifyXor(streamBuf, CockpitProtocol.DOWNLINK_SIZE_V4_70, cursor) ->
                                    CockpitProtocol.DOWNLINK_SIZE_V4_70
                                cursor + CockpitProtocol.DOWNLINK_SIZE_V4_BASE <= streamLen &&
                                    CockpitProtocol.verifyXor(streamBuf, CockpitProtocol.DOWNLINK_SIZE_V4_BASE, cursor) ->
                                    CockpitProtocol.DOWNLINK_SIZE_V4_BASE
                                streamLen - cursor < CockpitProtocol.DOWNLINK_SIZE -> -1
                                else -> 0
                            }
                            if (pktSize < 0) break
                            if (pktSize == 0) {
                                cursor++
                            } else {
                                val decoded = CockpitProtocol.decodeTelemetryPacket(
                                    streamBuf, pktSize, SystemClock.elapsedRealtime(), cursor
                                )
                                if (decoded != null) {
                                    markTelemetryAlive()
                                    dispatchDecodedFrame(decoded)
                                    cursor += pktSize
                                } else {
                                    cursor++
                                }
                            }
                        } else if (magic == CockpitProtocol.MAGIC_RADIO_ROW) {
                            if (cursor + CockpitProtocol.RADIO_HEADER_SIZE > streamLen) break
                            val plen = (streamBuf[cursor + 9].toInt() and 0xFF) or ((streamBuf[cursor + 10].toInt() and 0xFF) shl 8)
                            if (plen > 512) { cursor++; continue }
                            val expected = CockpitProtocol.RADIO_HEADER_SIZE + plen + 1
                            if (cursor + expected > streamLen) break
                            val row = CockpitProtocol.decodeRadioRow(streamBuf, expected, cursor)
                            if (row != null) {
                                handleRadioRow(row.first, row.second)
                                cursor += expected
                            } else {
                                cursor++
                            }
                        } else if (magic == CockpitProtocol.MAGIC_SCHEDULE) {
                            if (cursor + CockpitProtocol.SCHEDULE_HEADER_SIZE > streamLen) break
                            val plen = (streamBuf[cursor + 9].toInt() and 0xFF) or ((streamBuf[cursor + 10].toInt() and 0xFF) shl 8)
                            if (plen > 768) { cursor++; continue }
                            val expected = CockpitProtocol.SCHEDULE_HEADER_SIZE + plen + 1
                            if (cursor + expected > streamLen) break
                            val sched = CockpitProtocol.decodeTripSchedule(streamBuf, expected, cursor)
                            if (sched != null) {
                                onTripSchedule(sched)
                                cursor += expected
                            } else {
                                cursor++
                            }
                        } else {
                            cursor++
                        }
                    }
                    if (cursor > 0) {
                        val rem = streamLen - cursor
                        if (rem > 0) System.arraycopy(streamBuf, cursor, streamBuf, 0, rem)
                        streamLen = rem
                    }
                } catch (_: SocketTimeoutException) {
                } catch (_: Exception) {
                    closeTcpSocket(tcp)
                    streamLen = 0
                }
            }
        }, "CockpitTcpRxThread").apply { start() }

        txThread = Thread({
            val txArray = ByteArray(CockpitProtocol.UPLINK_SIZE)
            val pkt = DatagramPacket(txArray, CockpitProtocol.UPLINK_SIZE)
            var seq = 0
            var ppsCounter = 0
            var lastStatsMs = SystemClock.elapsedRealtime()
            var lastProbeMs = 0L
            var lastTcpConnectAttemptMs = 0L
            var prevLoopHost: String? = null
            var hostStableSinceMs = SystemClock.elapsedRealtime()

            while (running.get()) {
                val loopStart = SystemClock.elapsedRealtime()
                val host = targetHost.get()
                val hostStrNow = host?.hostAddress
                if (hostStrNow != prevLoopHost) {
                    prevLoopHost = hostStrNow
                    hostStableSinceMs = loopStart
                }
                val telemetryAlive = (loopStart - lastTelemetryRxMs.get()) < 2000L
                if (telemetryAlive && activeTcpSocket.get() == null) {
                    hostStableSinceMs = loopStart
                }

                var maskLo = heldButtonsLo.get()
                var maskHi = heldButtonsHi.get()
                val iter = pulseExpiryMap.entries.iterator()
                while (iter.hasNext()) {
                    val entry = iter.next()
                    if (loopStart < entry.value) {
                        if (entry.key < 64) maskLo = maskLo or (1L shl entry.key)
                        else maskHi = maskHi or (1L shl (entry.key - 64))
                    } else {
                        iter.remove()
                    }
                }

                val rawGas = throttle.coerceIn(0f, 1f)
                val rawBrk = brake.coerceIn(0f, 1f)
                if (coachSmoothMode) {
                    // Passenger-smooth throttle launch, fast pedal release & responsive emergency braking
                    val gasStep = if (rawGas > smoothedThrottle) 0.035f else 0.22f
                    val brkStep = if (rawBrk > smoothedBrake) 0.09f else 0.24f
                    smoothedThrottle += (rawGas - smoothedThrottle).coerceIn(-gasStep, gasStep)
                    smoothedBrake += (rawBrk - smoothedBrake).coerceIn(-brkStep, brkStep)
                } else {
                    smoothedThrottle = rawGas
                    smoothedBrake = rawBrk
                }

                val uplinkFlags = ((if (coachSmoothMode) 1 else 0) or (1 shl 1)).toByte()
                CockpitProtocol.packControlPacket(
                    out = txArray,
                    flags = uplinkFlags,
                    sequenceId = seq++,
                    clientTimestampMs = (loopStart and 0xFFFFL).toInt(),
                    buttonMask = maskLo,
                    buttonMaskHi = maskHi,
                    steering = steeringProvider(),
                    throttle = smoothedThrottle,
                    brake = smoothedBrake,
                    clutch = clutch,
                    lookX = lookX,
                    lookY = lookY
                )

                val currentTcp = activeTcpSocket.get()
                val useTcp = host != null && (
                    host.isLoopbackAddress ||
                    (currentTcp != null && !currentTcp.isClosed) ||
                    (!telemetryAlive && (loopStart - hostStableSinceMs) > 1500L)
                )

                if (useTcp) {
                    val target = checkNotNull(host)
                    var tcp = currentTcp
                    if ((tcp == null || tcp.isClosed) && (loopStart - lastTcpConnectAttemptMs) > 800L) {
                        lastTcpConnectAttemptMs = loopStart
                        try {
                            tcp = Socket().apply {
                                tcpNoDelay = true
                                soTimeout = 250
                                connect(InetSocketAddress(target, controlPort.coerceIn(1024, 65535)), 250)
                            }
                            activeTcpSocket.set(tcp)
                        } catch (_: Exception) {
                            tcp = null
                        }
                    }
                    if (tcp != null && !tcp.isClosed) {
                        try {
                            val outStream = tcp.getOutputStream()
                            outStream.write(txArray, 0, CockpitProtocol.UPLINK_SIZE)
                            while (true) {
                                val cmdBytes = pendingUiCmds.poll() ?: break
                                outStream.write(cmdBytes, 0, cmdBytes.size)
                            }
                            outStream.flush()
                            ppsCounter++
                        } catch (_: Exception) {
                            closeTcpSocket(tcp)
                        }
                    }
                } else {
                    activeTcpSocket.get()?.let { closeTcpSocket(it) }
                    if (host != null) {
                        val destPort = controlPort.coerceIn(1024, 65535)
                        try {
                            pkt.address = host
                            pkt.port = destPort
                            socket.send(pkt)
                            while (true) {
                                val cmdBytes = pendingUiCmds.poll() ?: break
                                socket.send(DatagramPacket(cmdBytes, cmdBytes.size, host, destPort))
                            }
                            ppsCounter++
                        } catch (_: Exception) {}
                    }

                    if (!telemetryAlive && (loopStart - lastProbeMs) > 1200L) {
                        lastProbeMs = loopStart
                        val probePort = controlPort.coerceIn(1024, 65535)
                        for (candidate in getDiscoveryCandidates()) {
                            try {
                                pkt.address = candidate
                                pkt.port = probePort
                                socket.send(pkt)
                            } catch (_: Exception) {}
                        }
                    }
                }

                if (loopStart - lastStatsMs >= 400L) {
                    val hostStr = host?.hostAddress ?: ""
                    onConnectionState(telemetryAlive, hostStr, (ppsCounter * 1000L / 400L).toInt())
                    ppsCounter = 0
                    lastStatsMs = loopStart
                }

                val elapsed = SystemClock.elapsedRealtime() - loopStart
                if (elapsed < 10L) {
                    LockSupport.parkNanos((10L - elapsed) * 1_000_000L)
                }
            }
            activeTcpSocket.get()?.let { closeTcpSocket(it) }
            socket.close()
        }, "CockpitTxThread").apply { start() }
    }

    private fun markTelemetryAlive() {
        val now = SystemClock.elapsedRealtime()
        val prev = lastTelemetryRxMs.getAndSet(now)
        if (prev == 0L || (now - prev) > 2500L) {
            if (radioMap.isEmpty()) sendUiCommand(UiNavCommand.RADIO_LIST_REQ)
            sendUiCommand(UiNavCommand.SCHEDULE_REQ)
        }
    }

    private fun dispatchDecodedFrame(decoded: DecodedTelemetryFrame) {
        val t = decoded.telemetry
        onTelemetryUpdate(t)
        recordTrailIfNeeded(t.worldX, t.worldZ)
        val coachJerkAlert = if (coachSmoothMode && (abs(t.lateralG) > 0.25f || abs(t.longitudinalG) > 0.30f)) 140 else 0
        onHapticPulse(max(decoded.rumbleLarge, coachJerkAlert), decoded.rumbleSmall)
    }

    private fun recordTrailIfNeeded(wx: Float, wz: Float) {
        if (wx == 0f && wz == 0f) return
        val snapshot: List<TrailPoint>? = synchronized(trailLock) {
            val last = trailBuffer.lastOrNull()
            val shouldAdd = if (last == null) {
                true
            } else {
                val dx = wx - last.x
                val dz = wz - last.z
                sqrt(dx * dx + dz * dz) >= 25f
            }
            if (shouldAdd) {
                if (trailBuffer.size >= 2000) trailBuffer.removeFirst()
                trailBuffer.addLast(TrailPoint(wx, wz))
            }
            val now = SystemClock.elapsedRealtime()
            if (shouldAdd && (trailBuffer.size == 1 || (now - lastTrailEmitMs) > 500L)) {
                lastTrailEmitMs = now
                trailBuffer.toList()
            } else {
                null
            }
        }
        if (snapshot != null) onTrailUpdate(snapshot)
    }

    private fun closeTcpSocket(tcp: Socket) {
        activeTcpSocket.compareAndSet(tcp, null)
        try { tcp.close() } catch (_: Exception) {}
    }

    private fun getDiscoveryCandidates(): List<InetAddress> {
        val list = linkedSetOf<InetAddress>()
        try {
            list.add(InetAddress.getByName("255.255.255.255"))
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return list.toList()
            while (interfaces.hasMoreElements()) {
                val nif = interfaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                for (ia in nif.interfaceAddresses) {
                    if (ia.address is Inet4Address) {
                        ia.broadcast?.let { list.add(it) }
                    }
                }
            }
        } catch (_: Exception) {}
        return list.toList()
    }

    fun stop() {
        running.set(false)
        activeTcpSocket.get()?.let { closeTcpSocket(it) }
        udpSocketRef.getAndSet(null)?.let { sock ->
            try { sock.close() } catch (_: Exception) {}
        }
        pulseExpiryMap.clear()
        pendingUiCmds.clear()
        txThread?.join(300)
        rxThread?.join(300)
        tcpRxThread?.join(300)
        beaconThread?.join(300)
        txThread = null
        rxThread = null
        tcpRxThread = null
        beaconThread = null
        try {
            if (multicastLock?.isHeld == true) multicastLock?.release()
        } catch (_: Exception) {}
    }
}
