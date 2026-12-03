#pragma once

#include <cstdint>
#include <cstddef>
#include <cstring>

constexpr uint16_t PROTOCOL_MAGIC          = 0x4532; // "E2"
constexpr uint16_t PACKET_MAGIC_UI_CMD     = 0x4533; // "E3" -> Phone -> PC UI/Radio command
constexpr uint16_t PACKET_MAGIC_RADIO_ROW  = 0x4534; // "E4" -> PC -> Phone Radio station entry
constexpr uint16_t PACKET_MAGIC_MOUSE      = 0x4535; // "E5" -> Phone -> PC Trackpad mouse/wheel
constexpr uint16_t PACKET_MAGIC_SCHEDULE   = 0x4536; // "E6" -> PC -> Phone Job/Bus stop schedule
constexpr uint8_t  PROTOCOL_VERSION        = 4;
constexpr uint8_t  PROTOCOL_VERSION_V3     = 3;

enum UiNavCommand : uint8_t {
    UI_CMD_NONE             = 0,
    UI_CMD_UP               = 1,
    UI_CMD_DOWN             = 2,
    UI_CMD_LEFT             = 3,
    UI_CMD_RIGHT            = 4,
    UI_CMD_TAB              = 5,
    UI_CMD_ENTER            = 6,
    UI_CMD_ESC              = 7,
    UI_CMD_DELIVERY_OPT_1   = 8,
    UI_CMD_DELIVERY_OPT_2   = 9,
    UI_CMD_DELIVERY_OPT_3   = 10,
    UI_CMD_DELIVERY_CONFIRM = 11,
    UI_CMD_RADIO_LIST_REQ   = 12,
    UI_CMD_COACH_DRIVE      = 13,
    UI_CMD_RADIO_WAKE       = 14,
    UI_CMD_SCHEDULE_REQ     = 15
};

constexpr uint8_t MOUSE_ACT_LEFT_CLICK  = (1 << 0);
constexpr uint8_t MOUSE_ACT_RIGHT_CLICK = (1 << 1);
constexpr uint8_t MOUSE_ACT_WHEEL_UP    = (1 << 2);
constexpr uint8_t MOUSE_ACT_WHEEL_DOWN  = (1 << 3);

constexpr uint8_t RADIO_FLAG_FAVORITE = (1 << 0);

constexpr uint8_t SCHEDULE_MODE_NONE = 0;
constexpr uint8_t SCHEDULE_MODE_JOB  = 1;
constexpr uint8_t SCHEDULE_MODE_BUS  = 2;

// TripScheduleHeader::flags capability bits (PC -> Phone)
constexpr uint16_t SCHEDULE_FLAG_CAPS_KNOWN      = (1u << 0);
constexpr uint16_t SCHEDULE_FLAG_COACH_SUPPORTED = (1u << 1);
constexpr uint16_t SCHEDULE_FLAG_CLASSIC_UI      = (1u << 2);
constexpr uint16_t SCHEDULE_FLAG_EV_POWERTRAIN   = (1u << 3);
constexpr uint16_t SCHEDULE_FLAG_COACH_VEHICLE   = (1u << 4);

// Downlink evFlags bits (PC -> Phone, byte [69])
constexpr uint8_t EV_FLAG_POWERTRAIN_BEV = (1 << 0);
constexpr uint8_t EV_FLAG_REGEN_ACTIVE   = (1 << 1);
constexpr uint8_t EV_FLAG_ADBLUE_NONE    = (1 << 2);
constexpr uint8_t EV_FLAG_MOTOR_ACTIVE   = (1 << 3);
constexpr uint8_t EV_FLAG_FUEL_LOW_SCS   = (1 << 4);
constexpr uint8_t EV_FLAG_COACH_VEHICLE  = (1 << 5);

constexpr uint16_t PORT_CONTROL     = 5005;
constexpr uint16_t PORT_BEACON      = 5006;
constexpr const char* BEACON_MSG    = "ETS2_COCKPIT_V3";

// Uplink flag bits (Phone -> PC)
constexpr uint8_t UPLINK_FLAG_COACH_SMOOTH_MODE = (1 << 0);
constexpr uint8_t UPLINK_FLAG_LOOK_AUTOCENTER   = (1 << 1);
constexpr uint8_t UPLINK_FLAG_PING_REQUEST      = (1 << 2);

// Downlink dashboardFlags bits (PC -> Phone)
constexpr uint16_t DASH_LEFT_BLINKER      = (1 << 0);
constexpr uint16_t DASH_RIGHT_BLINKER     = (1 << 1);
constexpr uint16_t DASH_HAZARD            = (1 << 2);
constexpr uint16_t DASH_PARK_BRAKE        = (1 << 3);
constexpr uint16_t DASH_ENGINE_RUNNING    = (1 << 4);
constexpr uint16_t DASH_LOW_AIR_WARN      = (1 << 5);
constexpr uint16_t DASH_CRUISE_ACTIVE     = (1 << 6);
constexpr uint16_t DASH_RETARDER_ACTIVE   = (1 << 7);
constexpr uint16_t DASH_ENGINE_BRK_ACTIVE = (1 << 8);
constexpr uint16_t DASH_LOW_BEAMS         = (1 << 9);
constexpr uint16_t DASH_HIGH_BEAMS        = (1 << 10);
constexpr uint16_t DASH_BEACONS           = (1 << 11);
constexpr uint16_t DASH_WIPERS_ACTIVE     = (1 << 12);
constexpr uint16_t DASH_DIFF_LOCK         = (1 << 13);
constexpr uint16_t DASH_TRUCK_LIFT_AXLE   = (1 << 14);
constexpr uint16_t DASH_TRAILER_LIFT_AXLE = (1 << 15);

// Downlink safetyFlags bits (PC -> Phone)
constexpr uint8_t SAFETY_TRAILER_CONNECTED = (1 << 0);
constexpr uint8_t SAFETY_BLIND_SPOT_LEFT   = (1 << 1);
constexpr uint8_t SAFETY_BLIND_SPOT_RIGHT  = (1 << 2);
constexpr uint8_t SAFETY_COLLISION_WARN    = (1 << 3);
constexpr uint8_t SAFETY_LKA_ACTIVE        = (1 << 4);
constexpr uint8_t SAFETY_AUTO_TRANSMISSION = (1 << 5); // Populated via SCS_TELEMETRY_CONFIG_controls ("shifter.type")
constexpr uint8_t SAFETY_PARK_LIGHTS       = (1 << 6);
constexpr uint8_t SAFETY_ETS2_USE_MPH      = (1 << 7); // Populated via active ETS2 profile g_mph

#pragma pack(push, 1)

// Legacy 29-byte Phone -> PC Control Packet (v3)
struct PhoneControlPacketV3 {
    uint16_t magic;             // 0x4532 (2)
    uint8_t  version;           // 3      (1)
    uint8_t  flags;             //        (1)
    uint16_t sequenceId;        //        (2)
    uint16_t clientTimestampMs; //        (2)
    uint64_t buttonMask;        //        (8) -> 64 buttons
    int16_t  steering;          //        (2)
    uint16_t throttle;          //        (2)
    uint16_t brake;             //        (2)
    uint16_t clutch;            //        (2)
    int16_t  lookX;             //        (2)
    int16_t  lookY;             //        (2)
    uint8_t  checksum;          //        (1) -> XOR of bytes [0..27]
};

// 37-byte Phone -> PC Control Packet (v4)
struct PhoneControlPacket {
    uint16_t magic;             // 0x4532 (2)
    uint8_t  version;           // 4      (1)
    uint8_t  flags;             //        (1)
    uint16_t sequenceId;        //        (2)
    uint16_t clientTimestampMs; //        (2)
    uint64_t buttonMask;        //        (8) -> buttons 0..63
    uint64_t buttonMaskHi;      //        (8) -> buttons 64..127
    int16_t  steering;          //        (2) -> -32767 .. +32767
    uint16_t throttle;          //        (2) -> 0 .. 65535
    uint16_t brake;             //        (2) -> 0 .. 65535
    uint16_t clutch;            //        (2) -> 0 .. 65535
    int16_t  lookX;             //        (2) -> -32767 .. +32767
    int16_t  lookY;             //        (2) -> -32767 .. +32767
    uint8_t  checksum;          //        (1) -> XOR of bytes [0..35]
};

// 76-byte PC -> Phone Telemetry + Haptic + Coaches/Map/Exact-Unit + EV Power/Regen Packet (v4)
struct TruckTelemetryPacket {
    uint16_t magic;                  // 0x4532 (2) [0..1]
    uint8_t  version;                // 4      (1) [2]
    uint8_t  safetyFlags;            //        (1) [3]
    float    speedKmh;               //        (4) [4..7]
    float    engineRpm;              //        (4) [8..11]
    float    maxRpm;                 //        (4) [12..15]
    float    airPressureBar;         //        (4) [16..19]
    int8_t   gear;                   //        (1) [20]
    uint8_t  forwardGears;           //        (1) [21]
    uint8_t  fuelPercent;            //        (1) [22]
    uint8_t  adbluePercent;          //        (1) [23] -> 0..100, 255 = N/A (EV / no tank)
    uint8_t  speedLimitKmh;          //        (1) [24]
    uint8_t  cruiseSpeedKmh;         //        (1) [25]
    uint8_t  truckDamagePct;         //        (1) [26]
    uint8_t  retarderLevel;          //        (1) [27]
    uint8_t  accDistanceLevel;       //        (1) [28]
    int8_t   lateralG100;            //        (1) [29]
    int8_t   longitudinalG100;       //        (1) [30]
    uint8_t  rumbleLarge;            //        (1) [31]
    uint8_t  rumbleSmall;            //        (1) [32]
    uint16_t dashboardFlags;         //        (2) [33..34]
    uint16_t routeDistanceKm;        //        (2) [35..36]
    uint16_t routeTimeMin;           //        (2) [37..38]
    uint16_t echoTimestampMs;        //        (2) [39..40]
    int16_t  oilTempC;               //        (2) [41..42]
    int16_t  waterTempC;             //        (2) [43..44]
    uint8_t  batteryVolts10;         //        (1) [45]
    float    worldX;                 //        (4) [46..49]
    float    worldZ;                 //        (4) [50..53]
    float    headingDeg;             //        (4) [54..57] -> 0=N, 90=E, 180=S, 270=W
    uint32_t gameTimeMin;            //        (4) [58..61] -> In-game minutes since day 0 00:00
    uint8_t  passengerSatisfactionPct;//       (1) [62] -> 0..100, 255 = inactive
    uint8_t  busStageCurrent;        //        (1) [63]
    uint8_t  busStageCount;          //        (1) [64]
    uint16_t cruiseSpeed10;          //        (2) [65..66] -> Exact km/h * 10
    uint16_t speedLimit10;           //        (2) [67..68] -> Exact km/h * 10
    uint8_t  evFlags;                //        (1) [69] -> EV_FLAG_*
    int16_t  motorPowerKw;           //        (2) [70..71] -> +kW drive / -kW regen
    uint16_t rangeKm;                //        (2) [72..73] -> Remaining range (km)
    uint8_t  reservedEv;             //        (1) [74] -> Reserved 0
    uint8_t  checksum;               //        (1) [75] -> XOR of bytes [0..74]
};

// 5-byte Phone -> PC UI Navigation / Radio Sync Command
struct UiCommandPacket {
    uint16_t magic;             // 0x4533 (2)
    uint8_t  cmd;               // UiNavCommand (1)
    uint8_t  arg;               // optional arg (1)
    uint8_t  checksum;          // XOR of bytes [0..3] (1)
};

// 6-byte Phone -> PC Trackpad Mouse / Scroll Command
struct MouseCommandPacket {
    uint16_t magic;             // 0x4535 (2)
    int8_t   dx;                // -127..+127 (1)
    int8_t   dy;                // -127..+127 (1)
    uint8_t  actions;           // bit 0: LClick, 1: RClick, 2: WheelUp, 3: WheelDn (1)
    uint8_t  checksum;          // XOR of bytes [0..4] (1)
};

// 11-byte header + UTF-8 payload ("name\tgenre\tcountry\turl") + 1-byte XOR checksum
struct RadioRowHeader {
    uint16_t magic;             // 0x4534 (2)
    uint16_t index;             // 0-based index (2)
    uint16_t totalCount;        // total station count (2)
    uint8_t  flags;             // bit 0: favorite (1)
    uint16_t bitrate;           // kbps (2)
    uint16_t payloadLen;        // byte length of UTF-8 payload <= 512 (2)
};

// 11-byte header + UTF-8 payload (line 0: job meta, lines 1..N: bus stops) + 1-byte XOR checksum
struct TripScheduleHeader {
    uint16_t magic;             // 0x4536 (2)
    uint8_t  mode;              // SCHEDULE_MODE_* (1)
    uint8_t  stopCount;         // 0..12 (1)
    uint8_t  currentStop;       // 0..11 (1)
    uint16_t flags;             // reserved (2)
    uint16_t totalPassengers;   // passenger count (2)
    uint16_t payloadLen;        // byte length <= 768 (2)
};

#pragma pack(pop)

static_assert(sizeof(PhoneControlPacketV3) == 29, "PhoneControlPacketV3 must be 29 bytes");
static_assert(sizeof(PhoneControlPacket) == 37, "PhoneControlPacket must be 37 bytes");
static_assert(sizeof(TruckTelemetryPacket) == 76, "TruckTelemetryPacket must be 76 bytes");
static_assert(sizeof(UiCommandPacket) == 5, "UiCommandPacket must be 5 bytes");
static_assert(sizeof(MouseCommandPacket) == 6, "MouseCommandPacket must be 6 bytes");
static_assert(sizeof(RadioRowHeader) == 11, "RadioRowHeader must be 11 bytes");
static_assert(sizeof(TripScheduleHeader) == 11, "TripScheduleHeader must be 11 bytes");

inline uint8_t computeXorChecksum(const uint8_t* data, size_t len) {
    uint8_t cs = 0;
    for (size_t i = 0; i < len; ++i) cs ^= data[i];
    return cs;
}

inline bool validateControlPacket(const uint8_t* buf, size_t len, PhoneControlPacket* out, size_t* outConsumed = nullptr) {
    if (!buf || !out || len < 3) return false;
    const uint16_t magic = static_cast<uint16_t>(buf[0]) | (static_cast<uint16_t>(buf[1]) << 8);
    if (magic != PROTOCOL_MAGIC) return false;
    const uint8_t ver = buf[2];
    if (ver == PROTOCOL_VERSION) {
        if (len < sizeof(PhoneControlPacket)) return false;
        const auto* pkt = reinterpret_cast<const PhoneControlPacket*>(buf);
        if (computeXorChecksum(buf, sizeof(PhoneControlPacket) - 1) != pkt->checksum) return false;
        *out = *pkt;
        if (outConsumed) *outConsumed = sizeof(PhoneControlPacket);
        return true;
    }
    if (ver == PROTOCOL_VERSION_V3) {
        if (len < sizeof(PhoneControlPacketV3)) return false;
        const auto* v3 = reinterpret_cast<const PhoneControlPacketV3*>(buf);
        if (computeXorChecksum(buf, sizeof(PhoneControlPacketV3) - 1) != v3->checksum) return false;
        out->magic = v3->magic;
        out->version = PROTOCOL_VERSION;
        out->flags = v3->flags;
        out->sequenceId = v3->sequenceId;
        out->clientTimestampMs = v3->clientTimestampMs;
        out->buttonMask = v3->buttonMask;
        out->buttonMaskHi = 0ULL;
        out->steering = v3->steering;
        out->throttle = v3->throttle;
        out->brake = v3->brake;
        out->clutch = v3->clutch;
        out->lookX = v3->lookX;
        out->lookY = v3->lookY;
        out->checksum = v3->checksum;
        if (outConsumed) *outConsumed = sizeof(PhoneControlPacketV3);
        return true;
    }
    return false;
}

inline void finalizeTelemetryPacket(TruckTelemetryPacket* pkt) {
    pkt->magic = PROTOCOL_MAGIC;
    pkt->version = PROTOCOL_VERSION;
    pkt->checksum = computeXorChecksum(reinterpret_cast<const uint8_t*>(pkt), sizeof(TruckTelemetryPacket) - 1);
}

inline bool validateUiCommandPacket(const uint8_t* buf, size_t len, UiCommandPacket* out) {
    if (len != sizeof(UiCommandPacket) || !buf || !out) return false;
    const auto* pkt = reinterpret_cast<const UiCommandPacket*>(buf);
    if (pkt->magic != PACKET_MAGIC_UI_CMD) return false;
    if (computeXorChecksum(buf, sizeof(UiCommandPacket) - 1) != pkt->checksum) return false;
    *out = *pkt;
    return true;
}

inline bool validateMouseCommandPacket(const uint8_t* buf, size_t len, MouseCommandPacket* out) {
    if (len != sizeof(MouseCommandPacket) || !buf || !out) return false;
    const auto* pkt = reinterpret_cast<const MouseCommandPacket*>(buf);
    if (pkt->magic != PACKET_MAGIC_MOUSE) return false;
    if (computeXorChecksum(buf, sizeof(MouseCommandPacket) - 1) != pkt->checksum) return false;
    *out = *pkt;
    return true;
}
