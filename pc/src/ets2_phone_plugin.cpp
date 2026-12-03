#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef NOMINMAX
#define NOMINMAX
#endif

#include <windows.h>
#include <winsock2.h>
#include <ws2tcpip.h>
#include <iphlpapi.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <condition_variable>
#include <cstdio>
#include <cstring>
#include <deque>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#include "scssdk_telemetry.h"
#include "scssdk_input.h"
#include "eurotrucks2/scssdk_eut2.h"
#include "eurotrucks2/scssdk_telemetry_eut2.h"

#include "protocol.h"

#ifdef _MSC_VER
#pragma comment(lib, "ws2_32.lib")
#pragma comment(lib, "iphlpapi.lib")
#pragma comment(lib, "user32.lib")
#endif

namespace {

constexpr size_t NUM_ANALOG_AXES      = 6;
constexpr size_t NUM_BUTTON_CHANS     = 84;
constexpr size_t TOTAL_INPUT_CHANS    = NUM_ANALOG_AXES + NUM_BUTTON_CHANS;
constexpr size_t MAX_MONITORED_WHEELS = 8;
constexpr size_t MAX_SCHEDULE_STOPS   = 12;

enum class ActiveTransport { NONE, UDP, TCP };

struct SharedControlState {
    std::atomic<float>    axes[NUM_ANALOG_AXES]{};
    std::atomic<uint64_t> buttonMaskLo{0};
    std::atomic<uint64_t> buttonMaskHi{0};
    std::atomic<uint64_t> latchedPressLo{0};
    std::atomic<uint64_t> latchedPressHi{0};
    std::atomic<uint16_t> lastClientTs{0};
    std::atomic<bool>     hasClient{false};
    std::atomic<bool>     coachSmoothMode{false};
};

struct StopScheduleEntry {
    std::string name;
    std::string city;
    std::string stopType;
    uint32_t    plannedArrMin  = 0;
    uint32_t    actualArrMin   = 0;
    uint32_t    plannedDepMin  = 0;
    uint32_t    actualDepMin   = 0;
    uint16_t    enteringPax    = 0;
    uint16_t    leavingPax     = 0;
    bool        present        = false;
};

struct LiveTelemetryCache {
    std::mutex mtx;
    TruckTelemetryPacket pkt{};
    float    fuelCapacityLiters   = 0.0f;
    bool     fuelCapacityReported = false;
    float    observedMaxFuel      = 0.0f;
    float    adblueCapacityLiters = 0.0f;
    bool     adblueCapacityReported = false;
    bool     hasAdblueTank        = true;
    bool     configEvMatched      = false;
    bool     physicsEvConfirmed   = false;
    bool     configCoachMatched   = false;
    float    oilPressurePsi       = 0.0f;
    float    effThrottle          = 0.0f;
    float    effBrake             = 0.0f;
    float    longAccelMps2        = 0.0f;
    float    wearValues[5]{};
    uint32_t wheelCount           = 4;
    float    prevSuspDefl[MAX_MONITORED_WHEELS]{};
    bool     hasPrevSusp[MAX_MONITORED_WHEELS]{};
    bool     wheelOnGround[MAX_MONITORED_WHEELS]{};
    uint32_t wheelSubstance[MAX_MONITORED_WHEELS]{};
    float    suspRumblePeak       = 0.0f;
    float    surfaceRumbleLevel   = 0.0f;
    float    collisionShockPeak   = 0.0f;
    float    prevSpeedKmh         = 0.0f;
    uint8_t  prevDamagePct        = 0;

    // Job / Bus schedule state
    uint8_t           scheduleMode        = SCHEDULE_MODE_NONE;
    std::string       sourceCity;
    std::string       destCity;
    std::string       jobMarket;
    uint32_t          deliveryDeadlineMin = 0;
    uint16_t          totalPassengers     = 0;
    uint8_t           busStopCount        = 0;
    StopScheduleEntry stops[MAX_SCHEDULE_STOPS]{};
    bool              scheduleDirty       = true;

    bool isEvLocked() const { return configEvMatched || physicsEvConfirmed; }
};

SharedControlState g_ctrl;
LiveTelemetryCache g_telem;
scs_log_t          g_scsLog = nullptr;

std::atomic<bool>  g_netRunning{false};
std::thread        g_netThread;
std::thread        g_beaconThread;
std::thread        g_uiThread;

std::mutex         g_clientAddrMtx;
sockaddr_in        g_clientAddr{};
SOCKET             g_udpSocket = INVALID_SOCKET;

std::atomic<bool>  g_capsKnown{false};
std::atomic<bool>  g_coachSupported{true};
std::atomic<bool>  g_classicUi{false};

void updateGameVersionCapabilities(scs_u32_t gameVersion) {
    if (gameVersion == 0) return;
    // ETS2 1.57.2.2s reports 1.18; Route Advisor rework landed in 1.19 (1.60), Coaches in 1.20+ (1.61+).
    g_classicUi.store(gameVersion <= SCS_TELEMETRY_EUT2_GAME_VERSION_1_18, std::memory_order_relaxed);
    g_coachSupported.store(gameVersion >= SCS_TELEMETRY_EUT2_GAME_VERSION_1_20, std::memory_order_relaxed);
    g_capsKnown.store(true, std::memory_order_relaxed);
}

void logInfo(const char* msg) {
    if (g_scsLog) g_scsLog(SCS_LOG_TYPE_message, msg);
}

void logWarn(const char* msg) {
    if (g_scsLog) g_scsLog(SCS_LOG_TYPE_warning, msg);
}

struct ChannelSpec {
    const char* name;
    const char* displayName;
    scs_value_type_t type;
};

constexpr ChannelSpec kChannels[TOTAL_INPUT_CHANS] = {
    // 6 Analog Axes (Indices 0..5)
    {"steering",            "Phone Steering Axis",              SCS_VALUE_TYPE_float},
    {"throttle",            "Phone Throttle Axis",              SCS_VALUE_TYPE_float},
    {"brake",               "Phone Brake Axis",                 SCS_VALUE_TYPE_float},
    {"clutch",              "Phone Clutch Axis",                SCS_VALUE_TYPE_float},
    {"look_x",              "Phone Cabin Look Left Right",      SCS_VALUE_TYPE_float},
    {"look_y",              "Phone Cabin Look Up Down",         SCS_VALUE_TYPE_float},

    // Digital Buttons Lo: bits 0..63 (Indices 6..69)
    {"horn",                "Phone Horn",                       SCS_VALUE_TYPE_bool}, // 0
    {"engine_toggle",       "Phone Engine Start Stop",          SCS_VALUE_TYPE_bool}, // 1
    {"lights_cycle",        "Phone Lights Cycle",               SCS_VALUE_TYPE_bool}, // 2
    {"hazard_lights",       "Phone Hazard Flashers",            SCS_VALUE_TYPE_bool}, // 3
    {"blinker_left",        "Phone Left Turn Indicator",        SCS_VALUE_TYPE_bool}, // 4
    {"blinker_right",       "Phone Right Turn Indicator",       SCS_VALUE_TYPE_bool}, // 5
    {"park_brake",          "Phone Parking Brake",              SCS_VALUE_TYPE_bool}, // 6
    {"engine_brake",        "Phone Engine Brake Toggle",        SCS_VALUE_TYPE_bool}, // 7
    {"advisor_map",         "Phone Advisor GPS Page",           SCS_VALUE_TYPE_bool}, // 8
    {"cruise_toggle",       "Phone Cruise Control Toggle",      SCS_VALUE_TYPE_bool}, // 9
    {"shift_up",            "Phone Shift Up",                   SCS_VALUE_TYPE_bool}, // 10
    {"shift_down",          "Phone Shift Down",                 SCS_VALUE_TYPE_bool}, // 11
    {"wipers_up",           "Phone Wipers Forward",             SCS_VALUE_TYPE_bool}, // 12
    {"cam_interior",        "Phone Interior Camera",            SCS_VALUE_TYPE_bool}, // 13
    {"radio_toggle",        "Phone Audio Player Toggle",        SCS_VALUE_TYPE_bool}, // 14
    {"radio_next",          "Phone Radio Next Favorite",        SCS_VALUE_TYPE_bool}, // 15
    {"radio_prev",          "Phone Radio Prev Favorite",        SCS_VALUE_TYPE_bool}, // 16
    {"shift_neutral",       "Phone Shift to Neutral",           SCS_VALUE_TYPE_bool}, // 17
    {"diff_lock",           "Phone Differential Lock",          SCS_VALUE_TYPE_bool}, // 18
    {"lift_axle",           "Phone Truck Lift Axle",            SCS_VALUE_TYPE_bool}, // 19
    {"trailer_couple",      "Phone Trailer Attach Detach",      SCS_VALUE_TYPE_bool}, // 20
    {"high_beams",          "Phone High Beam Headlights",       SCS_VALUE_TYPE_bool}, // 21
    {"beacons",             "Phone Roof Warning Beacons",       SCS_VALUE_TYPE_bool}, // 22
    {"air_horn",            "Phone Roof Air Horn",              SCS_VALUE_TYPE_bool}, // 23
    {"retarder_up",         "Phone Retarder Increase",          SCS_VALUE_TYPE_bool}, // 24
    {"retarder_down",       "Phone Retarder Decrease",          SCS_VALUE_TYPE_bool}, // 25
    {"cruise_up",           "Phone Cruise Speed Up",            SCS_VALUE_TYPE_bool}, // 26
    {"cruise_down",         "Phone Cruise Speed Down",          SCS_VALUE_TYPE_bool}, // 27
    {"cruise_resume",       "Phone Cruise Control Resume",      SCS_VALUE_TYPE_bool}, // 28
    {"dash_info",           "Phone Dashboard Info Mode",        SCS_VALUE_TYPE_bool}, // 29
    {"activate",            "Phone Activate Enter",             SCS_VALUE_TYPE_bool}, // 30
    {"advisor_job",         "Phone Advisor Job Info",           SCS_VALUE_TYPE_bool}, // 31
    {"advisor_service",     "Phone Advisor Damage Service",     SCS_VALUE_TYPE_bool}, // 32
    {"cam_window_lean",     "Phone Lean Out Window Camera",     SCS_VALUE_TYPE_bool}, // 33
    {"cam_chase",           "Phone Exterior Chase Camera",      SCS_VALUE_TYPE_bool}, // 34
    {"light_horn",          "Phone Light Horn Flash",           SCS_VALUE_TYPE_bool}, // 35
    {"wipers_down",         "Phone Wipers Back",                SCS_VALUE_TYPE_bool}, // 36
    {"cam_top",             "Phone Top Down Parking Camera",    SCS_VALUE_TYPE_bool}, // 37
    {"look_left_snap",      "Phone Quick Look Left",            SCS_VALUE_TYPE_bool}, // 38
    {"look_right_snap",     "Phone Quick Look Right",           SCS_VALUE_TYPE_bool}, // 39
    {"mirrors_toggle",      "Phone Side Mirrors Toggle",        SCS_VALUE_TYPE_bool}, // 40
    {"advisor_rest",        "Phone Advisor Rest Messages",      SCS_VALUE_TYPE_bool}, // 41
    {"world_map",           "Phone World Map",                  SCS_VALUE_TYPE_bool}, // 42
    {"esc_menu",            "Phone Pause Menu",                 SCS_VALUE_TYPE_bool}, // 43
    {"trailer_lift_axle",   "Phone Trailer Lift Axle",          SCS_VALUE_TYPE_bool}, // 44
    {"trailer_brake",       "Phone Trailer Brake",              SCS_VALUE_TYPE_bool}, // 45
    {"acc_distance",        "Phone ACC Following Distance",     SCS_VALUE_TYPE_bool}, // 46
    {"lka_toggle",          "Phone Lane Keeping Assistant",     SCS_VALUE_TYPE_bool}, // 47
    {"aebs_toggle",         "Phone Emergency Brake Mode",       SCS_VALUE_TYPE_bool}, // 48
    {"susp_front_up",       "Phone Front Suspension Up",        SCS_VALUE_TYPE_bool}, // 49
    {"susp_front_down",     "Phone Front Suspension Down",      SCS_VALUE_TYPE_bool}, // 50
    {"susp_rear_up",        "Phone Rear Suspension Up",         SCS_VALUE_TYPE_bool}, // 51
    {"susp_rear_down",      "Phone Rear Suspension Down",       SCS_VALUE_TYPE_bool}, // 52
    {"susp_reset",          "Phone Air Suspension Reset",       SCS_VALUE_TYPE_bool}, // 53
    {"window_left",         "Phone Left Power Window",          SCS_VALUE_TYPE_bool}, // 54
    {"window_right",        "Phone Right Power Window",         SCS_VALUE_TYPE_bool}, // 55
    {"shift_drive",         "Phone Shift to Drive",             SCS_VALUE_TYPE_bool}, // 56
    {"shift_reverse",       "Phone Shift to Reverse",           SCS_VALUE_TYPE_bool}, // 57
    {"coach_light",         "Phone Coach Cabin Lighting",       SCS_VALUE_TYPE_bool}, // 58
    {"photo_mode",          "Phone Photo Mode",                 SCS_VALUE_TYPE_bool}, // 59
    {"radio_play_pause",    "Phone Radio Play Pause",           SCS_VALUE_TYPE_bool}, // 60
    {"radio_vol_up",        "Phone Radio Volume Up",            SCS_VALUE_TYPE_bool}, // 61
    {"radio_vol_down",      "Phone Radio Volume Down",          SCS_VALUE_TYPE_bool}, // 62
    {"radio_fav",           "Phone Radio Favorite",             SCS_VALUE_TYPE_bool}, // 63

    // Digital Buttons Hi: bits 64..83 (Indices 70..89 -> maps 1:1 to buttonMaskHi bits 0..19)
    {"coach_doors",         "Phone Coach Doors Toggle",         SCS_VALUE_TYPE_bool}, // 64
    {"parking_cams",        "Phone Parking Cameras",            SCS_VALUE_TYPE_bool}, // 65
    {"coach_infotainment",  "Phone Coach Infotainment",         SCS_VALUE_TYPE_bool}, // 66
    {"sunshade_left_up",    "Phone Left Sunshade Up",           SCS_VALUE_TYPE_bool}, // 67
    {"sunshade_left_down",  "Phone Left Sunshade Down",         SCS_VALUE_TYPE_bool}, // 68
    {"sunshade_right_up",   "Phone Right Sunshade Up",          SCS_VALUE_TYPE_bool}, // 69
    {"sunshade_right_down", "Phone Right Sunshade Down",        SCS_VALUE_TYPE_bool}, // 70
    {"handbrake",           "Phone Handbrake Toggle",           SCS_VALUE_TYPE_bool}, // 71
    {"engine_brake_auto",   "Phone Auto Engine Brake",          SCS_VALUE_TYPE_bool}, // 72
    {"retarder_auto",       "Phone Auto Retarder",              SCS_VALUE_TYPE_bool}, // 73
    {"lane_assist_mode",    "Phone Lane Assist Mode",           SCS_VALUE_TYPE_bool}, // 74
    {"power_mode",          "Phone Gearbox Power Mode",         SCS_VALUE_TYPE_bool}, // 75
    {"trailer_susp_up",     "Phone Trailer Suspension Up",      SCS_VALUE_TYPE_bool}, // 76
    {"trailer_susp_down",   "Phone Trailer Suspension Down",    SCS_VALUE_TYPE_bool}, // 77
    {"window_left_close",   "Phone Close Left Window",          SCS_VALUE_TYPE_bool}, // 78
    {"window_right_close",  "Phone Close Right Window",         SCS_VALUE_TYPE_bool}, // 79
    {"sb_activate",         "Phone Smart Brake Activate",       SCS_VALUE_TYPE_bool}, // 80
    {"sb_swap",             "Phone Smart Brake Swap",           SCS_VALUE_TYPE_bool}, // 81
    {"quick_park",          "Phone Quick Park",                 SCS_VALUE_TYPE_bool}, // 82
    {"show_hud",            "Phone Route HUD Toggle",           SCS_VALUE_TYPE_bool}  // 83
};

float    g_lastReportedAxes[NUM_ANALOG_AXES]{};
uint64_t g_lastReportedButtonsLo = 0;
uint64_t g_lastReportedButtonsHi = 0;
size_t   g_pollCursor = 0;
bool     g_deviceActive = false;

SCSAPI_VOID inputActivityCallback(const scs_u8_t active, const scs_context_t) {
    g_deviceActive = (active != 0);
    g_pollCursor = 0;
    logInfo(g_deviceActive
        ? "[ETS2Phone] Input device activated by ETS2."
        : "[ETS2Phone] Input device deactivated by ETS2.");
}

SCSAPI_RESULT inputNextEventCallback(scs_input_event_t* const eventInfo, const scs_u32_t flags, const scs_context_t) {
    if (flags != 0) {
        g_pollCursor = 0;
    }

    while (g_pollCursor < NUM_ANALOG_AXES) {
        const size_t idx = g_pollCursor++;
        const float val = g_ctrl.axes[idx].load(std::memory_order_relaxed);
        if (std::abs(val - g_lastReportedAxes[idx]) > 0.00015f) {
            g_lastReportedAxes[idx] = val;
            eventInfo->input_index = static_cast<scs_u32_t>(idx);
            eventInfo->value_float.value = val;
            return SCS_RESULT_ok;
        }
    }

    const uint64_t liveLo      = g_ctrl.buttonMaskLo.load(std::memory_order_relaxed);
    const uint64_t latchedLo   = g_ctrl.latchedPressLo.load(std::memory_order_relaxed);
    const uint64_t effLo       = liveLo | latchedLo;
    const uint64_t liveHi      = g_ctrl.buttonMaskHi.load(std::memory_order_relaxed);
    const uint64_t latchedHi   = g_ctrl.latchedPressHi.load(std::memory_order_relaxed);
    const uint64_t effHi       = liveHi | latchedHi;

    while (g_pollCursor < TOTAL_INPUT_CHANS) {
        const size_t chanIdx = g_pollCursor++;
        const size_t bitIdx  = chanIdx - NUM_ANALOG_AXES;
        bool wasDown = false;
        bool isDown  = false;
        if (bitIdx < 64) {
            const uint64_t bit = (1ULL << bitIdx);
            wasDown = (g_lastReportedButtonsLo & bit) != 0;
            isDown  = (effLo & bit) != 0;
            if (wasDown != isDown) {
                if (isDown) {
                    g_lastReportedButtonsLo |= bit;
                    g_ctrl.latchedPressLo.fetch_and(~bit, std::memory_order_relaxed);
                } else {
                    g_lastReportedButtonsLo &= ~bit;
                }
                eventInfo->input_index = static_cast<scs_u32_t>(chanIdx);
                eventInfo->value_bool.value = isDown ? 1 : 0;
                return SCS_RESULT_ok;
            }
        } else {
            const uint64_t bit = (1ULL << (bitIdx - 64));
            wasDown = (g_lastReportedButtonsHi & bit) != 0;
            isDown  = (effHi & bit) != 0;
            if (wasDown != isDown) {
                if (isDown) {
                    g_lastReportedButtonsHi |= bit;
                    g_ctrl.latchedPressHi.fetch_and(~bit, std::memory_order_relaxed);
                } else {
                    g_lastReportedButtonsHi &= ~bit;
                }
                eventInfo->input_index = static_cast<scs_u32_t>(chanIdx);
                eventInfo->value_bool.value = isDown ? 1 : 0;
                return SCS_RESULT_ok;
            }
        }
    }

    g_pollCursor = 0;
    return SCS_RESULT_not_found;
}

void zeroAllControls() {
    for (size_t i = 0; i < NUM_ANALOG_AXES; ++i) {
        g_ctrl.axes[i].store(0.0f, std::memory_order_relaxed);
    }
    g_ctrl.buttonMaskLo.store(0ULL, std::memory_order_relaxed);
    g_ctrl.buttonMaskHi.store(0ULL, std::memory_order_relaxed);
    g_ctrl.latchedPressLo.store(0ULL, std::memory_order_relaxed);
    g_ctrl.latchedPressHi.store(0ULL, std::memory_order_relaxed);
}

void applyControlPacket(const PhoneControlPacket& pkt, uint64_t mergedLo, uint64_t mergedHi,
                        uint64_t& prevLo, uint64_t& prevHi) {
    g_ctrl.axes[0].store(static_cast<float>(pkt.steering) / 32767.0f, std::memory_order_relaxed);
    g_ctrl.axes[1].store(static_cast<float>(pkt.throttle) / 65535.0f, std::memory_order_relaxed);
    g_ctrl.axes[2].store(static_cast<float>(pkt.brake)    / 65535.0f, std::memory_order_relaxed);
    g_ctrl.axes[3].store(static_cast<float>(pkt.clutch)   / 65535.0f, std::memory_order_relaxed);

    const bool lookAutocenter = (pkt.flags & UPLINK_FLAG_LOOK_AUTOCENTER) != 0;
    float lx = static_cast<float>(pkt.lookX) / 32767.0f;
    float ly = static_cast<float>(pkt.lookY) / 32767.0f;
    if (lookAutocenter && std::abs(pkt.lookX) < 16 && std::abs(pkt.lookY) < 16) {
        lx = 0.0f;
        ly = 0.0f;
    }
    g_ctrl.axes[4].store(lx, std::memory_order_relaxed);
    g_ctrl.axes[5].store(ly, std::memory_order_relaxed);
    g_ctrl.coachSmoothMode.store((pkt.flags & UPLINK_FLAG_COACH_SMOOTH_MODE) != 0, std::memory_order_relaxed);

    const uint64_t newLo = mergedLo & ~prevLo;
    const uint64_t newHi = mergedHi & ~prevHi;
    prevLo = mergedLo;
    prevHi = mergedHi;
    if (newLo != 0) g_ctrl.latchedPressLo.fetch_or(newLo, std::memory_order_relaxed);
    if (newHi != 0) g_ctrl.latchedPressHi.fetch_or(newHi, std::memory_order_relaxed);

    g_ctrl.buttonMaskLo.store(mergedLo, std::memory_order_relaxed);
    g_ctrl.buttonMaskHi.store(mergedHi, std::memory_order_relaxed);
    g_ctrl.lastClientTs.store(pkt.clientTimestampMs, std::memory_order_relaxed);
}

struct RadioStationEntry {
    std::string payload; // "name\tgenre\tcountry\turl"
    uint16_t    bitrate = 128;
    uint8_t     flags   = 0;
};

std::mutex                     g_radioMtx;
std::vector<RadioStationEntry> g_radioStations;
std::atomic<bool>              g_radioSyncRequested{false};

std::string decodeSiiEscapes(const std::string& raw) {
    std::string out;
    out.reserve(raw.size());
    for (size_t i = 0; i < raw.size(); ++i) {
        if (raw[i] == '\\' && i + 3 < raw.size() && raw[i + 1] == 'x') {
            auto hexVal = [](char c) -> int {
                if (c >= '0' && c <= '9') return c - '0';
                if (c >= 'a' && c <= 'f') return 10 + (c - 'a');
                if (c >= 'A' && c <= 'F') return 10 + (c - 'A');
                return -1;
            };
            int hi = hexVal(raw[i + 2]);
            int lo = hexVal(raw[i + 3]);
            if (hi >= 0 && lo >= 0) {
                out.push_back(static_cast<char>((hi << 4) | lo));
                i += 3;
                continue;
            }
        }
        out.push_back(raw[i]);
    }
    return out;
}

std::vector<std::wstring> collectEts2UserDataRoots() {
    std::vector<std::wstring> roots;
    auto pushUnique = [&](std::wstring p) {
        while (!p.empty() && (p.back() == L'\\' || p.back() == L'/')) p.pop_back();
        if (p.empty()) return;
        for (const auto& existing : roots) {
            if (_wcsicmp(existing.c_str(), p.c_str()) == 0) return;
        }
        roots.push_back(std::move(p));
    };

    // Priority 1: explicit -homedir command-line argument (used by side-by-side ETS2 1.57/1.62+ installs)
    if (const wchar_t* cmdLine = GetCommandLineW()) {
        std::vector<std::wstring> args;
        const wchar_t* p = cmdLine;
        while (*p) {
            while (*p == L' ' || *p == L'\t') ++p;
            if (!*p) break;
            std::wstring arg;
            bool inQuotes = false;
            while (*p && (inQuotes || (*p != L' ' && *p != L'\t'))) {
                if (*p == L'"') {
                    inQuotes = !inQuotes;
                } else {
                    arg.push_back(*p);
                }
                ++p;
            }
            if (!arg.empty()) args.push_back(std::move(arg));
        }
        for (size_t i = 0; i < args.size(); ++i) {
            std::wstring homeVal;
            if (_wcsicmp(args[i].c_str(), L"-homedir") == 0 && i + 1 < args.size()) {
                homeVal = args[++i];
            } else if (_wcsnicmp(args[i].c_str(), L"-homedir=", 9) == 0) {
                homeVal = args[i].substr(9);
            }
            if (!homeVal.empty()) {
                while (!homeVal.empty() && (homeVal.back() == L'\\' || homeVal.back() == L'/')) homeVal.pop_back();
                pushUnique(homeVal + L"\\Euro Truck Simulator 2");
                pushUnique(homeVal);
            }
        }
    }

    // Priority 2: standard OneDrive / Documents ETS2 user directories
    wchar_t buf[MAX_PATH];
    if (GetEnvironmentVariableW(L"USERPROFILE", buf, MAX_PATH) > 0) {
        std::wstring up(buf);
        pushUnique(up + L"\\OneDrive\\Documents\\Euro Truck Simulator 2");
        pushUnique(up + L"\\Documents\\Euro Truck Simulator 2");
    }
    if (GetEnvironmentVariableW(L"OneDrive", buf, MAX_PATH) > 0) {
        pushUnique(std::wstring(buf) + L"\\Documents\\Euro Truck Simulator 2");
    }
    return roots;
}

void loadRadioStations() {
    FILE* fp = nullptr;
    for (const auto& root : collectEts2UserDataRoots()) {
        const std::wstring path = root + L"\\live_streams.sii";
        fp = _wfopen(path.c_str(), L"rb");
        if (fp) break;
    }
    if (!fp) return;

    std::string fileBytes;
    char chunk[8192];
    size_t nRead = 0;
    while ((nRead = std::fread(chunk, 1, sizeof(chunk), fp)) > 0) {
        fileBytes.append(chunk, nRead);
    }
    std::fclose(fp);

    std::vector<RadioStationEntry> parsed;
    size_t lineStart = 0;
    while (lineStart < fileBytes.size()) {
        size_t lineEnd = fileBytes.find('\n', lineStart);
        if (lineEnd == std::string::npos) lineEnd = fileBytes.size();
        std::string line = fileBytes.substr(lineStart, lineEnd - lineStart);
        lineStart = lineEnd + 1;

        if (line.find("stream_data[") == std::string::npos) continue;
        size_t q1 = line.find('"');
        size_t q2 = (q1 != std::string::npos) ? line.rfind('"') : std::string::npos;
        if (q1 == std::string::npos || q2 == std::string::npos || q2 <= q1 + 1) continue;
        std::string inner = line.substr(q1 + 1, q2 - q1 - 1);

        std::vector<std::string> fields;
        size_t start = 0;
        for (int k = 0; k < 5; ++k) {
            size_t pos = inner.find('|', start);
            if (pos == std::string::npos) break;
            fields.push_back(inner.substr(start, pos - start));
            start = pos + 1;
        }
        fields.push_back(inner.substr(start));
        if (fields.size() < 6) continue;

        std::string url     = fields[0];
        std::string name    = decodeSiiEscapes(fields[1]);
        std::string genre   = decodeSiiEscapes(fields[2]);
        std::string country = decodeSiiEscapes(fields[3]);
        uint16_t bitrate    = static_cast<uint16_t>(std::atoi(fields[4].c_str()));
        uint8_t flags       = (std::atoi(fields[5].c_str()) != 0) ? RADIO_FLAG_FAVORITE : 0;

        auto stripTabs = [](std::string& s) {
            for (char& ch : s) if (ch == '\t' || ch == '\r' || ch == '\n') ch = ' ';
        };
        stripTabs(name);
        stripTabs(genre);
        stripTabs(country);
        stripTabs(url);

        std::string payload = name + "\t" + genre + "\t" + country + "\t" + url;
        if (payload.size() > 512) payload.resize(512);
        parsed.push_back(RadioStationEntry{std::move(payload), bitrate, flags});
    }

    size_t favCount = 0;
    for (const auto& s : parsed) {
        if ((s.flags & RADIO_FLAG_FAVORITE) != 0) ++favCount;
    }
    {
        std::lock_guard<std::mutex> lock(g_radioMtx);
        g_radioStations = std::move(parsed);
    }
    char rMsg[144];
    std::snprintf(rMsg, sizeof(rMsg), "[ETS2Phone] Synced %zu radio stations (%zu favorites) from live_streams.sii.",
                  g_radioStations.size(), favCount);
    logInfo(rMsg);
}

void buildRadioRowPacket(uint16_t idx, uint16_t total, const RadioStationEntry& e, std::vector<uint8_t>& out) {
    const uint16_t plen = static_cast<uint16_t>(std::min<size_t>(e.payload.size(), 512));
    out.resize(sizeof(RadioRowHeader) + plen + 1);
    RadioRowHeader hdr{};
    hdr.magic      = PACKET_MAGIC_RADIO_ROW;
    hdr.index      = idx;
    hdr.totalCount = total;
    hdr.flags      = e.flags;
    hdr.bitrate    = e.bitrate;
    hdr.payloadLen = plen;
    std::memcpy(out.data(), &hdr, sizeof(hdr));
    if (plen > 0) std::memcpy(out.data() + sizeof(hdr), e.payload.data(), plen);
    out.back() = computeXorChecksum(out.data(), out.size() - 1);
}

void buildTripSchedulePacket(std::vector<uint8_t>& out) {
    auto cleanField = [](std::string s) {
        for (char& ch : s) if (ch == '\t' || ch == '\r' || ch == '\n') ch = ' ';
        return s;
    };

    TripScheduleHeader hdr{};
    hdr.magic = PACKET_MAGIC_SCHEDULE;
    std::string payload;
    {
        std::lock_guard<std::mutex> lock(g_telem.mtx);
        hdr.mode = g_telem.scheduleMode;
        hdr.currentStop = g_telem.pkt.busStageCurrent;
        hdr.totalPassengers = g_telem.totalPassengers;
        uint16_t schedFlags = 0;
        if (g_capsKnown.load(std::memory_order_relaxed)) {
            schedFlags |= SCHEDULE_FLAG_CAPS_KNOWN;
            if (g_coachSupported.load(std::memory_order_relaxed)) schedFlags |= SCHEDULE_FLAG_COACH_SUPPORTED;
            if (g_classicUi.load(std::memory_order_relaxed))      schedFlags |= SCHEDULE_FLAG_CLASSIC_UI;
        }
        if (g_telem.isEvLocked()) schedFlags |= SCHEDULE_FLAG_EV_POWERTRAIN;
        if (g_telem.configCoachMatched || g_telem.scheduleMode == SCHEDULE_MODE_BUS) schedFlags |= SCHEDULE_FLAG_COACH_VEHICLE;
        hdr.flags = schedFlags;

        uint8_t count = 0;
        for (size_t i = 0; i < MAX_SCHEDULE_STOPS; ++i) {
            if (g_telem.stops[i].present) count = static_cast<uint8_t>(i + 1);
        }
        if (g_telem.busStopCount > count && g_telem.busStopCount <= MAX_SCHEDULE_STOPS) {
            count = g_telem.busStopCount;
        }
        hdr.stopCount = count;

        payload = cleanField(g_telem.sourceCity) + "\t" +
                  cleanField(g_telem.destCity) + "\t" +
                  std::to_string(g_telem.deliveryDeadlineMin) + "\t" +
                  cleanField(g_telem.jobMarket);

        for (uint8_t i = 0; i < count; ++i) {
            const auto& st = g_telem.stops[i];
            std::string disp = !st.name.empty() ? st.name : st.city;
            if (disp.empty()) disp = "Stop #" + std::to_string(i + 1);
            payload += "\n" + std::to_string(i) + "\t" +
                       cleanField(disp) + "\t" +
                       std::to_string(st.plannedArrMin) + "\t" +
                       std::to_string(st.actualArrMin) + "\t" +
                       std::to_string(st.plannedDepMin) + "\t" +
                       std::to_string(st.actualDepMin) + "\t" +
                       std::to_string(st.enteringPax) + "\t" +
                       std::to_string(st.leavingPax) + "\t" +
                       cleanField(st.stopType);
        }
        g_telem.scheduleDirty = false;
    }

    if (payload.size() > 768) payload.resize(768);
    hdr.payloadLen = static_cast<uint16_t>(payload.size());
    out.resize(sizeof(TripScheduleHeader) + payload.size() + 1);
    std::memcpy(out.data(), &hdr, sizeof(hdr));
    if (!payload.empty()) std::memcpy(out.data() + sizeof(hdr), payload.data(), payload.size());
    out.back() = computeXorChecksum(out.data(), out.size() - 1);
}

// Asynchronous UI & Trackpad Dispatcher
enum class UiActionType { KEY_SCANCODE, CLICK_16X9, RADIO_WAKE, MOUSE_CMD };

struct UiAction {
    UiActionType type = UiActionType::KEY_SCANCODE;
    WORD         scanCode = 0;
    bool         extended = false;
    int          holdMs   = 80;
    float        nx       = 0.5f;
    float        ny       = 0.5f;
    int8_t       dx       = 0;
    int8_t       dy       = 0;
    uint8_t      mouseAct = 0;
};

std::mutex              g_uiMtx;
std::condition_variable g_uiCv;
std::deque<UiAction>    g_uiQueue;

HWND findEts2ForegroundWindow() {
    HWND fg = GetForegroundWindow();
    if (!fg) return nullptr;
    DWORD fgPid = 0;
    GetWindowThreadProcessId(fg, &fgPid);
    return (fgPid == GetCurrentProcessId()) ? fg : nullptr;
}

void sendEts2ScanCode(WORD scanCode, bool extended, int holdMs = 80) {
    if (!findEts2ForegroundWindow()) return;
    INPUT in[2]{};
    in[0].type = INPUT_KEYBOARD;
    in[0].ki.wVk = 0; // Mandatory 0 when KEYEVENTF_SCANCODE is set
    in[0].ki.wScan = scanCode;
    in[0].ki.dwFlags = KEYEVENTF_SCANCODE | (extended ? KEYEVENTF_EXTENDEDKEY : 0);
    in[1] = in[0];
    in[1].ki.dwFlags |= KEYEVENTF_KEYUP;
    SendInput(1, &in[0], sizeof(INPUT));
    Sleep(holdMs);
    SendInput(1, &in[1], sizeof(INPUT));
}

void clickEts2Ui16x9(float nx, float ny) {
    HWND fg = findEts2ForegroundWindow();
    if (!fg) return;
    RECT rc{};
    if (!GetClientRect(fg, &rc) || rc.right <= rc.left || rc.bottom <= rc.top) return;
    const float cw = static_cast<float>(rc.right - rc.left);
    const float ch = static_cast<float>(rc.bottom - rc.top);
    const float uiW = std::min(cw, ch * (16.0f / 9.0f));
    const float leftPad = (cw - uiW) * 0.5f;

    POINT pt{
        static_cast<LONG>(leftPad + nx * uiW),
        static_cast<LONG>(ny * ch)
    };
    if (!ClientToScreen(fg, &pt)) return;

    SetCursorPos(pt.x, pt.y);
    const int vx = GetSystemMetrics(SM_XVIRTUALSCREEN);
    const int vy = GetSystemMetrics(SM_YVIRTUALSCREEN);
    const int vw = std::max(1, GetSystemMetrics(SM_CXVIRTUALSCREEN) - 1);
    const int vh = std::max(1, GetSystemMetrics(SM_CYVIRTUALSCREEN) - 1);
    INPUT absMv{};
    absMv.type = INPUT_MOUSE;
    absMv.mi.dx = static_cast<LONG>(((pt.x - vx) * 65535.0) / vw);
    absMv.mi.dy = static_cast<LONG>(((pt.y - vy) * 65535.0) / vh);
    absMv.mi.dwFlags = MOUSEEVENTF_MOVE | MOUSEEVENTF_ABSOLUTE | MOUSEEVENTF_VIRTUALDESK;
    SendInput(1, &absMv, sizeof(INPUT));
    Sleep(50);

    // Wake DX11 DirectInput/fusion.mouse relative axis before clicking
    INPUT rel[2]{};
    rel[0].type = INPUT_MOUSE; rel[0].mi.dx = 1;  rel[0].mi.dwFlags = MOUSEEVENTF_MOVE;
    rel[1].type = INPUT_MOUSE; rel[1].mi.dx = -1; rel[1].mi.dwFlags = MOUSEEVENTF_MOVE;
    SendInput(2, rel, sizeof(INPUT));
    Sleep(30);

    INPUT clk[2]{};
    clk[0].type = INPUT_MOUSE; clk[0].mi.dwFlags = MOUSEEVENTF_LEFTDOWN;
    clk[1].type = INPUT_MOUSE; clk[1].mi.dwFlags = MOUSEEVENTF_LEFTUP;
    SendInput(1, &clk[0], sizeof(INPUT));
    Sleep(75);
    SendInput(1, &clk[1], sizeof(INPUT));
}

void executeMouseCmd(int8_t dx, int8_t dy, uint8_t actions) {
    if (!findEts2ForegroundWindow()) return;
    if (dx != 0 || dy != 0) {
        INPUT mv{};
        mv.type = INPUT_MOUSE;
        mv.mi.dx = static_cast<LONG>(dx) * 2;
        mv.mi.dy = static_cast<LONG>(dy) * 2;
        mv.mi.dwFlags = MOUSEEVENTF_MOVE;
        SendInput(1, &mv, sizeof(INPUT));
    }
    if (actions & MOUSE_ACT_LEFT_CLICK) {
        INPUT clk[2]{};
        clk[0].type = INPUT_MOUSE; clk[0].mi.dwFlags = MOUSEEVENTF_LEFTDOWN;
        clk[1].type = INPUT_MOUSE; clk[1].mi.dwFlags = MOUSEEVENTF_LEFTUP;
        SendInput(1, &clk[0], sizeof(INPUT));
        Sleep(55);
        SendInput(1, &clk[1], sizeof(INPUT));
    }
    if (actions & MOUSE_ACT_RIGHT_CLICK) {
        INPUT clk[2]{};
        clk[0].type = INPUT_MOUSE; clk[0].mi.dwFlags = MOUSEEVENTF_RIGHTDOWN;
        clk[1].type = INPUT_MOUSE; clk[1].mi.dwFlags = MOUSEEVENTF_RIGHTUP;
        SendInput(1, &clk[0], sizeof(INPUT));
        Sleep(55);
        SendInput(1, &clk[1], sizeof(INPUT));
    }
    if (actions & (MOUSE_ACT_WHEEL_UP | MOUSE_ACT_WHEEL_DOWN)) {
        INPUT wh{};
        wh.type = INPUT_MOUSE;
        wh.mi.dwFlags = MOUSEEVENTF_WHEEL;
        wh.mi.mouseData = (actions & MOUSE_ACT_WHEEL_UP) ? WHEEL_DELTA : static_cast<DWORD>(-WHEEL_DELTA);
        SendInput(1, &wh, sizeof(INPUT));
    }
}

void uiWorker() {
    while (true) {
        UiAction act{};
        {
            std::unique_lock<std::mutex> lock(g_uiMtx);
            g_uiCv.wait(lock, [] {
                return !g_uiQueue.empty() || !g_netRunning.load(std::memory_order_acquire);
            });
            if (!g_netRunning.load(std::memory_order_acquire) && g_uiQueue.empty()) break;
            act = g_uiQueue.front();
            g_uiQueue.pop_front();
        }
        switch (act.type) {
            case UiActionType::KEY_SCANCODE:
                sendEts2ScanCode(act.scanCode, act.extended, act.holdMs);
                break;
            case UiActionType::CLICK_16X9:
                clickEts2Ui16x9(act.nx, act.ny);
                break;
            case UiActionType::RADIO_WAKE:
                sendEts2ScanCode(0x13, false, 90); // 'R'
                Sleep(380);
                clickEts2Ui16x9(0.588f, 0.885f);
                Sleep(220);
                sendEts2ScanCode(0x01, false, 80); // Esc
                break;
            case UiActionType::MOUSE_CMD:
                executeMouseCmd(act.dx, act.dy, act.mouseAct);
                break;
        }
    }
}

void enqueueUiAction(const UiAction& act) {
    {
        std::lock_guard<std::mutex> lock(g_uiMtx);
        if (g_uiQueue.size() < 48) {
            g_uiQueue.push_back(act);
        }
    }
    g_uiCv.notify_one();
}

void handleUiCommand(const UiCommandPacket& c) {
    const bool classicUi = g_classicUi.load(std::memory_order_relaxed);
    switch (c.cmd) {
        case UI_CMD_UP:               enqueueUiAction({UiActionType::KEY_SCANCODE, 0x48, true, 80}); break;
        case UI_CMD_DOWN:             enqueueUiAction({UiActionType::KEY_SCANCODE, 0x50, true, 80}); break;
        case UI_CMD_LEFT:             enqueueUiAction({UiActionType::KEY_SCANCODE, 0x4B, true, 80}); break;
        case UI_CMD_RIGHT:            enqueueUiAction({UiActionType::KEY_SCANCODE, 0x4D, true, 80}); break;
        case UI_CMD_TAB:              enqueueUiAction({UiActionType::KEY_SCANCODE, 0x0F, false, 80}); break;
        case UI_CMD_ENTER:            enqueueUiAction({UiActionType::KEY_SCANCODE, 0x1C, false, 80}); break;
        case UI_CMD_ESC:              enqueueUiAction({UiActionType::KEY_SCANCODE, 0x01, false, 80}); break;
        case UI_CMD_DELIVERY_OPT_1:
            enqueueUiAction({UiActionType::CLICK_16X9, 0, false, 0, classicUi ? 0.50f : 0.41f, classicUi ? 0.355f : 0.315f});
            break;
        case UI_CMD_DELIVERY_OPT_2:
            enqueueUiAction({UiActionType::CLICK_16X9, 0, false, 0, classicUi ? 0.50f : 0.41f, classicUi ? 0.485f : 0.465f});
            break;
        case UI_CMD_DELIVERY_OPT_3:
            enqueueUiAction({UiActionType::CLICK_16X9, 0, false, 0, classicUi ? 0.50f : 0.41f, classicUi ? 0.615f : 0.605f});
            break;
        case UI_CMD_DELIVERY_CONFIRM:
            enqueueUiAction({UiActionType::CLICK_16X9, 0, false, 0, 0.50f, classicUi ? 0.720f : 0.710f});
            if (classicUi) enqueueUiAction({UiActionType::KEY_SCANCODE, 0x1C, false, 80}); // Enter fallback on <=1.57
            break;
        case UI_CMD_COACH_DRIVE:      enqueueUiAction({UiActionType::CLICK_16X9, 0, false, 0, 0.865f, 0.816f}); break;
        case UI_CMD_RADIO_WAKE:       enqueueUiAction({UiActionType::RADIO_WAKE}); break;
        case UI_CMD_RADIO_LIST_REQ:
            loadRadioStations();
            g_radioSyncRequested.store(true, std::memory_order_relaxed);
            break;
        case UI_CMD_SCHEDULE_REQ: {
            std::lock_guard<std::mutex> lock(g_telem.mtx);
            g_telem.scheduleDirty = true;
            break;
        }
        default: break;
    }
}

void handleMouseCommand(const MouseCommandPacket& m) {
    enqueueUiAction({UiActionType::MOUSE_CMD, 0, false, 0, 0.0f, 0.0f, m.dx, m.dy, m.actions});
}

void networkWorker() {
    WSADATA wsa{};
    if (WSAStartup(MAKEWORD(2, 2), &wsa) != 0) {
        logWarn("[ETS2Phone] WSAStartup failed.");
        return;
    }

    g_udpSocket = socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP);
    if (g_udpSocket == INVALID_SOCKET) {
        logWarn("[ETS2Phone] Failed to create UDP control socket.");
        WSACleanup();
        return;
    }

    int rcvBuf = 131072;
    setsockopt(g_udpSocket, SOL_SOCKET, SO_RCVBUF, reinterpret_cast<const char*>(&rcvBuf), sizeof(rcvBuf));

    BOOL connReset = FALSE;
    DWORD bytesRet = 0;
    WSAIoctl(g_udpSocket, _WSAIOW(IOC_VENDOR, 12), &connReset, sizeof(connReset), nullptr, 0, &bytesRet, nullptr, nullptr);

    u_long nonBlocking = 1;
    ioctlsocket(g_udpSocket, FIONBIO, &nonBlocking);

    sockaddr_in bindAddr{};
    bindAddr.sin_family = AF_INET;
    bindAddr.sin_port = htons(PORT_CONTROL);
    bindAddr.sin_addr.s_addr = INADDR_ANY;

    if (bind(g_udpSocket, reinterpret_cast<sockaddr*>(&bindAddr), sizeof(bindAddr)) == SOCKET_ERROR) {
        char errBuf[128];
        std::snprintf(errBuf, sizeof(errBuf), "[ETS2Phone] Failed to bind UDP port %u (WSA error %d).", PORT_CONTROL, WSAGetLastError());
        logWarn(errBuf);
        closesocket(g_udpSocket);
        g_udpSocket = INVALID_SOCKET;
        WSACleanup();
        return;
    }

    SOCKET tcpListenSock = socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
    if (tcpListenSock != INVALID_SOCKET) {
        BOOL reuse = TRUE;
        setsockopt(tcpListenSock, SOL_SOCKET, SO_REUSEADDR, reinterpret_cast<const char*>(&reuse), sizeof(reuse));
        ioctlsocket(tcpListenSock, FIONBIO, &nonBlocking);

        sockaddr_in tcpAddr{};
        tcpAddr.sin_family = AF_INET;
        tcpAddr.sin_port = htons(PORT_CONTROL);
        tcpAddr.sin_addr.s_addr = htonl(INADDR_ANY);
        if (bind(tcpListenSock, reinterpret_cast<sockaddr*>(&tcpAddr), sizeof(tcpAddr)) == SOCKET_ERROR ||
            listen(tcpListenSock, 2) == SOCKET_ERROR) {
            closesocket(tcpListenSock);
            tcpListenSock = INVALID_SOCKET;
        }
    }

    {
        char okBuf[128];
        std::snprintf(okBuf, sizeof(okBuf), "[ETS2Phone] Listening on UDP %u (and TCP port %u %s).",
                      PORT_CONTROL, PORT_CONTROL, tcpListenSock != INVALID_SOCKET ? "active" : "unavailable");
        logInfo(okBuf);
    }

    loadRadioStations();

    auto refreshEts2UseMphFlag = []() {
        const std::vector<std::wstring> roots = collectEts2UserDataRoots();

        std::wstring bestCfg;
        ULONGLONG bestTime = 0;
        for (const auto& r : roots) {
            for (const wchar_t* sub : {L"\\profiles\\*", L"\\steam_profiles\\*"}) {
                WIN32_FIND_DATAW fd{};
                HANDLE h = FindFirstFileW((r + sub).c_str(), &fd);
                if (h == INVALID_HANDLE_VALUE) continue;
                do {
                    if (!(fd.dwFileAttributes & FILE_ATTRIBUTE_DIRECTORY)) continue;
                    if (std::wcscmp(fd.cFileName, L".") == 0 || std::wcscmp(fd.cFileName, L"..") == 0) continue;
                    std::wstring base = r + (sub[1] == L'p' ? L"\\profiles\\" : L"\\steam_profiles\\") + fd.cFileName + L"\\config.cfg";
                    WIN32_FILE_ATTRIBUTE_DATA fad{};
                    if (GetFileAttributesExW(base.c_str(), GetFileExInfoStandard, &fad)) {
                        ULONGLONG t = (static_cast<ULONGLONG>(fad.ftLastWriteTime.dwHighDateTime) << 32) |
                                      static_cast<ULONGLONG>(fad.ftLastWriteTime.dwLowDateTime);
                        if (t > bestTime) {
                            bestTime = t;
                            bestCfg = base;
                        }
                    }
                } while (FindNextFileW(h, &fd));
                FindClose(h);
            }
        }
        if (bestCfg.empty()) return;
        FILE* fp = _wfopen(bestCfg.c_str(), L"rb");
        if (!fp) return;
        std::string txt;
        char chunk[4096];
        size_t nr = 0;
        while ((nr = std::fread(chunk, 1, sizeof(chunk), fp)) > 0) txt.append(chunk, nr);
        std::fclose(fp);

        size_t pos = txt.find("uset g_mph");
        if (pos == std::string::npos) return;
        size_t q1 = txt.find('"', pos);
        size_t q2 = (q1 != std::string::npos) ? txt.find('"', q1 + 1) : std::string::npos;
        if (q1 == std::string::npos || q2 == std::string::npos || q2 <= q1 + 1) return;
        const bool isMph = (txt.substr(q1 + 1, q2 - q1 - 1) == "1");
        std::lock_guard<std::mutex> lock(g_telem.mtx);
        if (isMph) g_telem.pkt.safetyFlags |= SAFETY_ETS2_USE_MPH;
        else       g_telem.pkt.safetyFlags &= ~SAFETY_ETS2_USE_MPH;
    };
    refreshEts2UseMphFlag();

    SOCKET tcpClientSock = INVALID_SOCKET;
    uint8_t tcpStream[1024]{};
    size_t tcpStreamLen = 0;

    uint16_t lastSeq = 0;
    uint64_t prevPacketLo = 0;
    uint64_t prevPacketHi = 0;
    bool hasSeq = false;
    sockaddr_in activeSource{};
    ActiveTransport activeTransport = ActiveTransport::NONE;
    auto lastPacketRx      = std::chrono::steady_clock::now();
    auto lastTelemSend     = std::chrono::steady_clock::now();
    auto lastRadioBurst    = std::chrono::steady_clock::now();
    auto lastScheduleSend  = std::chrono::steady_clock::now();
    auto lastUnitCheck     = std::chrono::steady_clock::now();
    uint8_t rxBuf[128];
    size_t radioSendCursor = 0;
    bool radioSending = false;
    std::vector<uint8_t> radioPktBuf;
    std::vector<uint8_t> schedPktBuf;

    auto sendToActiveClient = [&](const void* data, size_t len) {
        if (activeTransport == ActiveTransport::TCP && tcpClientSock != INVALID_SOCKET) {
            const char* ptr = reinterpret_cast<const char*>(data);
            size_t remaining = len;
            int retries = 0;
            while (remaining > 0) {
                int sent = send(tcpClientSock, ptr, static_cast<int>(remaining), 0);
                if (sent > 0) {
                    ptr += sent;
                    remaining -= static_cast<size_t>(sent);
                } else if (sent == SOCKET_ERROR && WSAGetLastError() == WSAEWOULDBLOCK && retries < 20) {
                    fd_set writeSet;
                    FD_ZERO(&writeSet);
                    FD_SET(tcpClientSock, &writeSet);
                    timeval wt{0, 2000};
                    select(0, nullptr, &writeSet, nullptr, &wt);
                    ++retries;
                } else {
                    closesocket(tcpClientSock);
                    tcpClientSock = INVALID_SOCKET;
                    activeTransport = ActiveTransport::NONE;
                    tcpStreamLen = 0;
                    break;
                }
            }
        } else if (activeTransport == ActiveTransport::UDP) {
            sockaddr_in dest{};
            {
                std::lock_guard<std::mutex> lock(g_clientAddrMtx);
                dest = g_clientAddr;
            }
            sendto(g_udpSocket, reinterpret_cast<const char*>(data), static_cast<int>(len), 0,
                   reinterpret_cast<const sockaddr*>(&dest), sizeof(dest));
        }
    };

    while (g_netRunning.load(std::memory_order_acquire)) {
        fd_set readSet;
        FD_ZERO(&readSet);
        FD_SET(g_udpSocket, &readSet);
        if (tcpListenSock != INVALID_SOCKET) FD_SET(tcpListenSock, &readSet);
        if (tcpClientSock != INVALID_SOCKET) FD_SET(tcpClientSock, &readSet);

        timeval tv{0, 10000};
        int sel = select(0, &readSet, nullptr, nullptr, &tv);

        if (sel > 0) {
            if (tcpListenSock != INVALID_SOCKET && FD_ISSET(tcpListenSock, &readSet)) {
                SOCKET incoming = accept(tcpListenSock, nullptr, nullptr);
                if (incoming != INVALID_SOCKET) {
                    if (tcpClientSock != INVALID_SOCKET) closesocket(tcpClientSock);
                    tcpClientSock = incoming;
                    tcpStreamLen = 0;
                    BOOL noDelay = TRUE;
                    setsockopt(tcpClientSock, IPPROTO_TCP, TCP_NODELAY, reinterpret_cast<const char*>(&noDelay), sizeof(noDelay));
                    ioctlsocket(tcpClientSock, FIONBIO, &nonBlocking);
                    hasSeq = false;
                    logInfo("[ETS2Phone] TCP client connected on port 5005.");
                }
            }

            if (FD_ISSET(g_udpSocket, &readSet)) {
                uint64_t mergedLo = g_ctrl.buttonMaskLo.load(std::memory_order_relaxed);
                uint64_t mergedHi = g_ctrl.buttonMaskHi.load(std::memory_order_relaxed);
                bool gotAny = false;
                PhoneControlPacket latest{};
                sockaddr_in latestFrom{};

                while (true) {
                    sockaddr_in from{};
                    int fromLen = sizeof(from);
                    int r = recvfrom(g_udpSocket, reinterpret_cast<char*>(rxBuf), sizeof(rxBuf), 0,
                                     reinterpret_cast<sockaddr*>(&from), &fromLen);
                    if (r <= 0) break;

                    PhoneControlPacket pkt{};
                    UiCommandPacket uiCmd{};
                    MouseCommandPacket mouseCmd{};
                    if (validateControlPacket(rxBuf, static_cast<size_t>(r), &pkt)) {
                        const bool sourceChanged = (activeTransport != ActiveTransport::UDP) ||
                                                   (from.sin_addr.s_addr != activeSource.sin_addr.s_addr) ||
                                                   (from.sin_port != activeSource.sin_port);
                        if (sourceChanged) {
                            hasSeq = false;
                            activeSource = from;
                        }
                        if (hasSeq) {
                            int16_t diff = static_cast<int16_t>(pkt.sequenceId - lastSeq);
                            if (diff <= 0 && diff > -200) continue;
                        }
                        lastSeq = pkt.sequenceId;
                        hasSeq = true;
                        mergedLo = gotAny ? (mergedLo | pkt.buttonMask) : pkt.buttonMask;
                        mergedHi = gotAny ? (mergedHi | pkt.buttonMaskHi) : pkt.buttonMaskHi;
                        latest = pkt;
                        latestFrom = from;
                        gotAny = true;
                    } else if (validateUiCommandPacket(rxBuf, static_cast<size_t>(r), &uiCmd)) {
                        handleUiCommand(uiCmd);
                    } else if (validateMouseCommandPacket(rxBuf, static_cast<size_t>(r), &mouseCmd)) {
                        handleMouseCommand(mouseCmd);
                    }
                }

                if (gotAny) {
                    lastPacketRx = std::chrono::steady_clock::now();
                    activeTransport = ActiveTransport::UDP;
                    applyControlPacket(latest, mergedLo, mergedHi, prevPacketLo, prevPacketHi);

                    bool wasConnected = g_ctrl.hasClient.exchange(true, std::memory_order_relaxed);
                    {
                        std::lock_guard<std::mutex> lock(g_clientAddrMtx);
                        g_clientAddr = latestFrom;
                    }
                    if (!wasConnected) {
                        radioSendCursor = 0;
                        radioSending = true;
                        {
                            std::lock_guard<std::mutex> lock(g_telem.mtx);
                            g_telem.scheduleDirty = true;
                        }
                        char ipStr[INET_ADDRSTRLEN]{};
                        inet_ntop(AF_INET, &latestFrom.sin_addr, ipStr, sizeof(ipStr));
                        char msg[128];
                        std::snprintf(msg, sizeof(msg), "[ETS2Phone] Phone connected (UDP) from %s:%u", ipStr, ntohs(latestFrom.sin_port));
                        logInfo(msg);
                    }
                }
            }

            if (tcpClientSock != INVALID_SOCKET && FD_ISSET(tcpClientSock, &readSet)) {
                while (tcpStreamLen < sizeof(tcpStream)) {
                    int r = recv(tcpClientSock, reinterpret_cast<char*>(tcpStream + tcpStreamLen),
                                 static_cast<int>(sizeof(tcpStream) - tcpStreamLen), 0);
                    if (r > 0) {
                        tcpStreamLen += static_cast<size_t>(r);
                    } else if (r == 0 || (r == SOCKET_ERROR && WSAGetLastError() != WSAEWOULDBLOCK)) {
                        closesocket(tcpClientSock);
                        tcpClientSock = INVALID_SOCKET;
                        tcpStreamLen = 0;
                        if (activeTransport == ActiveTransport::TCP) {
                            activeTransport = ActiveTransport::NONE;
                            zeroAllControls();
                            g_ctrl.hasClient.store(false, std::memory_order_relaxed);
                        }
                        break;
                    } else {
                        break;
                    }
                }

                uint64_t mergedLo = g_ctrl.buttonMaskLo.load(std::memory_order_relaxed);
                uint64_t mergedHi = g_ctrl.buttonMaskHi.load(std::memory_order_relaxed);
                bool gotTcp = false;
                PhoneControlPacket latestTcp{};
                size_t cursor = 0;
                while (cursor + 3 <= tcpStreamLen) {
                    const uint16_t magic = static_cast<uint16_t>(tcpStream[cursor]) |
                                           (static_cast<uint16_t>(tcpStream[cursor + 1]) << 8);
                    if (magic == PROTOCOL_MAGIC) {
                        const uint8_t ver = tcpStream[cursor + 2];
                        const size_t need = (ver == PROTOCOL_VERSION_V3) ? sizeof(PhoneControlPacketV3) : sizeof(PhoneControlPacket);
                        if (cursor + need > tcpStreamLen) break;
                        PhoneControlPacket pkt{};
                        size_t consumed = 0;
                        if (validateControlPacket(tcpStream + cursor, tcpStreamLen - cursor, &pkt, &consumed)) {
                            mergedLo = gotTcp ? (mergedLo | pkt.buttonMask) : pkt.buttonMask;
                            mergedHi = gotTcp ? (mergedHi | pkt.buttonMaskHi) : pkt.buttonMaskHi;
                            latestTcp = pkt;
                            gotTcp = true;
                            cursor += consumed;
                        } else {
                            ++cursor;
                        }
                    } else if (magic == PACKET_MAGIC_UI_CMD) {
                        if (cursor + sizeof(UiCommandPacket) > tcpStreamLen) break;
                        UiCommandPacket uiCmd{};
                        if (validateUiCommandPacket(tcpStream + cursor, sizeof(UiCommandPacket), &uiCmd)) {
                            handleUiCommand(uiCmd);
                            cursor += sizeof(UiCommandPacket);
                        } else {
                            ++cursor;
                        }
                    } else if (magic == PACKET_MAGIC_MOUSE) {
                        if (cursor + sizeof(MouseCommandPacket) > tcpStreamLen) break;
                        MouseCommandPacket mouseCmd{};
                        if (validateMouseCommandPacket(tcpStream + cursor, sizeof(MouseCommandPacket), &mouseCmd)) {
                            handleMouseCommand(mouseCmd);
                            cursor += sizeof(MouseCommandPacket);
                        } else {
                            ++cursor;
                        }
                    } else {
                        ++cursor;
                    }
                }
                if (cursor > 0) {
                    if (cursor < tcpStreamLen) {
                        std::memmove(tcpStream, tcpStream + cursor, tcpStreamLen - cursor);
                    }
                    tcpStreamLen -= cursor;
                }

                if (gotTcp) {
                    lastPacketRx = std::chrono::steady_clock::now();
                    activeTransport = ActiveTransport::TCP;
                    hasSeq = true;
                    lastSeq = latestTcp.sequenceId;
                    applyControlPacket(latestTcp, mergedLo, mergedHi, prevPacketLo, prevPacketHi);
                    bool wasConn = g_ctrl.hasClient.exchange(true, std::memory_order_relaxed);
                    if (!wasConn) {
                        radioSendCursor = 0;
                        radioSending = true;
                        std::lock_guard<std::mutex> lock(g_telem.mtx);
                        g_telem.scheduleDirty = true;
                    }
                }
            }
        }

        auto now = std::chrono::steady_clock::now();
        const auto idleMs = std::chrono::duration_cast<std::chrono::milliseconds>(now - lastPacketRx).count();

        if (g_ctrl.hasClient.load(std::memory_order_relaxed) && idleMs > 350) {
            zeroAllControls();
            prevPacketLo = 0;
            prevPacketHi = 0;
        }
        if (g_ctrl.hasClient.load(std::memory_order_relaxed) && idleMs > 3000) {
            g_ctrl.hasClient.store(false, std::memory_order_relaxed);
            hasSeq = false;
        }

        if (g_ctrl.hasClient.load(std::memory_order_relaxed) &&
            std::chrono::duration_cast<std::chrono::milliseconds>(now - lastTelemSend).count() >= 20) {
            lastTelemSend = now;

            TruckTelemetryPacket outPkt{};
            {
                std::lock_guard<std::mutex> lock(g_telem.mtx);
                const bool isEv = g_telem.isEvLocked();
                if (isEv) g_telem.pkt.evFlags |= EV_FLAG_POWERTRAIN_BEV;
                else      g_telem.pkt.evFlags &= ~EV_FLAG_POWERTRAIN_BEV;

                const bool engBrkOn = (g_telem.pkt.dashboardFlags & DASH_ENGINE_BRK_ACTIVE) != 0;
                const bool motorOn  = (g_telem.pkt.evFlags & EV_FLAG_MOTOR_ACTIVE) != 0 ||
                                      (g_telem.pkt.dashboardFlags & DASH_ENGINE_RUNNING) != 0;
                const bool rolling  = g_telem.pkt.speedKmh > 2.5f && g_telem.pkt.gear != 0;
                const bool regenActive = rolling && (
                    g_telem.pkt.retarderLevel > 0 || engBrkOn || g_telem.effBrake > 0.04f ||
                    (isEv && g_telem.effThrottle < 0.03f && g_telem.longAccelMps2 > 0.12f)
                );

                if (regenActive) {
                    g_telem.pkt.evFlags |= EV_FLAG_REGEN_ACTIVE;
                    const float speedFac = std::min(1.0f, g_telem.pkt.speedKmh / 55.0f);
                    const float retFrac  = std::min(1.0f, static_cast<float>(g_telem.pkt.retarderLevel) / 4.0f);
                    const float decel    = std::clamp(
                        0.18f * speedFac + retFrac * 0.42f + g_telem.effBrake * 0.52f + (engBrkOn ? 0.24f : 0.0f),
                        0.08f, 1.0f
                    );
                    g_telem.pkt.motorPowerKw = static_cast<int16_t>(-std::lround(decel * 320.0f));
                } else {
                    g_telem.pkt.evFlags &= ~EV_FLAG_REGEN_ACTIVE;
                    if (motorOn && g_telem.effThrottle > 0.04f) {
                        const float load = std::clamp(
                            g_telem.effThrottle * 0.85f + std::min(1.0f, g_telem.pkt.speedKmh / 85.0f) * 0.15f,
                            0.0f, 1.0f
                        );
                        g_telem.pkt.motorPowerKw = static_cast<int16_t>(std::lround(load * 540.0f));
                    } else {
                        g_telem.pkt.motorPowerKw = 0;
                    }
                }

                outPkt = g_telem.pkt;
                g_telem.suspRumblePeak     *= 0.70f;
                g_telem.surfaceRumbleLevel *= 0.78f;
                g_telem.collisionShockPeak *= 0.72f;
            }
            outPkt.echoTimestampMs = g_ctrl.lastClientTs.load(std::memory_order_relaxed);
            finalizeTelemetryPacket(&outPkt);
            sendToActiveClient(&outPkt, sizeof(outPkt));
        }

        if (g_ctrl.hasClient.load(std::memory_order_relaxed)) {
            bool schedDirty = false;
            {
                std::lock_guard<std::mutex> lock(g_telem.mtx);
                schedDirty = g_telem.scheduleDirty;
            }
            if (schedDirty || std::chrono::duration_cast<std::chrono::milliseconds>(now - lastScheduleSend).count() >= 1000) {
                lastScheduleSend = now;
                buildTripSchedulePacket(schedPktBuf);
                sendToActiveClient(schedPktBuf.data(), schedPktBuf.size());
            }
        }
        if (std::chrono::duration_cast<std::chrono::milliseconds>(now - lastUnitCheck).count() >= 3000) {
            lastUnitCheck = now;
            refreshEts2UseMphFlag();
        }

        if (g_radioSyncRequested.exchange(false, std::memory_order_relaxed)) {
            radioSendCursor = 0;
            radioSending = true;
        }
        if (radioSending && g_ctrl.hasClient.load(std::memory_order_relaxed)) {
            const bool isTcp = (activeTransport == ActiveTransport::TCP);
            const auto sinceBurstMs = std::chrono::duration_cast<std::chrono::milliseconds>(now - lastRadioBurst).count();
            if (isTcp || sinceBurstMs >= 15) {
                lastRadioBurst = now;
                std::lock_guard<std::mutex> rlock(g_radioMtx);
                const size_t total = g_radioStations.size();
                const size_t step = isTcp ? 16 : 2;
                const size_t burstEnd = std::min(total, radioSendCursor + step);
                for (size_t idx = radioSendCursor; idx < burstEnd; ++idx) {
                    buildRadioRowPacket(static_cast<uint16_t>(idx), static_cast<uint16_t>(total), g_radioStations[idx], radioPktBuf);
                    sendToActiveClient(radioPktBuf.data(), radioPktBuf.size());
                }
                radioSendCursor = burstEnd;
                if (radioSendCursor >= total) radioSending = false;
            }
        }
    }

    if (tcpClientSock != INVALID_SOCKET) closesocket(tcpClientSock);
    if (tcpListenSock != INVALID_SOCKET) closesocket(tcpListenSock);
    closesocket(g_udpSocket);
    g_udpSocket = INVALID_SOCKET;
    WSACleanup();
}

void beaconWorker() {
    const int msgLen = static_cast<int>(std::strlen(BEACON_MSG));
    std::vector<uint8_t> adapterBuf(16384);

    while (g_netRunning.load(std::memory_order_acquire)) {
        ULONG bufSize = static_cast<ULONG>(adapterBuf.size());
        ULONG ret = GetAdaptersAddresses(AF_INET, GAA_FLAG_SKIP_ANYCAST | GAA_FLAG_SKIP_MULTICAST,
                                         nullptr, reinterpret_cast<PIP_ADAPTER_ADDRESSES>(adapterBuf.data()), &bufSize);
        if (ret == ERROR_BUFFER_OVERFLOW) {
            adapterBuf.resize(bufSize);
            ret = GetAdaptersAddresses(AF_INET, GAA_FLAG_SKIP_ANYCAST | GAA_FLAG_SKIP_MULTICAST,
                                       nullptr, reinterpret_cast<PIP_ADAPTER_ADDRESSES>(adapterBuf.data()), &bufSize);
        }

        if (ret == NO_ERROR) {
            for (auto* a = reinterpret_cast<PIP_ADAPTER_ADDRESSES>(adapterBuf.data()); a; a = a->Next) {
                if (a->OperStatus != IfOperStatusUp) continue;
                for (auto* u = a->FirstUnicastAddress; u; u = u->Next) {
                    auto* sa = reinterpret_cast<sockaddr_in*>(u->Address.lpSockaddr);
                    uint32_t ipHost = ntohl(sa->sin_addr.s_addr);
                    if ((ipHost >> 24) == 127 || (ipHost >> 16) == 0xA9FE) continue;

                    SOCKET ifSock = socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP);
                    if (ifSock == INVALID_SOCKET) continue;

                    BOOL bcast = TRUE;
                    setsockopt(ifSock, SOL_SOCKET, SO_BROADCAST, reinterpret_cast<const char*>(&bcast), sizeof(bcast));

                    sockaddr_in localBind{};
                    localBind.sin_family = AF_INET;
                    localBind.sin_addr = sa->sin_addr;
                    localBind.sin_port = 0;

                    if (bind(ifSock, reinterpret_cast<sockaddr*>(&localBind), sizeof(localBind)) == 0) {
                        ULONG maskNet = 0;
                        ConvertLengthToIpv4Mask(u->OnLinkPrefixLength, &maskNet);
                        uint32_t maskHost = ntohl(maskNet);

                        sockaddr_in subAddr{};
                        subAddr.sin_family = AF_INET;
                        subAddr.sin_port = htons(PORT_BEACON);
                        subAddr.sin_addr.s_addr = htonl(ipHost | (~maskHost));
                        sendto(ifSock, BEACON_MSG, msgLen, 0, reinterpret_cast<sockaddr*>(&subAddr), sizeof(subAddr));

                        sockaddr_in globAddr{};
                        globAddr.sin_family = AF_INET;
                        globAddr.sin_port = htons(PORT_BEACON);
                        globAddr.sin_addr.s_addr = INADDR_BROADCAST;
                        sendto(ifSock, BEACON_MSG, msgLen, 0, reinterpret_cast<sockaddr*>(&globAddr), sizeof(globAddr));
                    }
                    closesocket(ifSock);
                }
            }
        }

        for (int i = 0; i < 20 && g_netRunning.load(std::memory_order_acquire); ++i) {
            std::this_thread::sleep_for(std::chrono::milliseconds(50));
        }
    }
}

void ensureNetworkStarted() {
    bool expected = false;
    if (g_netRunning.compare_exchange_strong(expected, true)) {
        g_uiThread = std::thread(uiWorker);
        g_netThread = std::thread(networkWorker);
        g_beaconThread = std::thread(beaconWorker);
    }
}

void ensureNetworkStopped() {
    bool expected = true;
    if (g_netRunning.compare_exchange_strong(expected, false)) {
        g_uiCv.notify_all();
        if (g_netThread.joinable()) g_netThread.join();
        if (g_beaconThread.joinable()) g_beaconThread.join();
        if (g_uiThread.joinable()) g_uiThread.join();
    }
}

uint32_t readU32Value(const scs_value_t& v) {
    switch (v.type) {
        case SCS_VALUE_TYPE_u32: return v.value_u32.value;
        case SCS_VALUE_TYPE_u64: return static_cast<uint32_t>(v.value_u64.value);
        case SCS_VALUE_TYPE_s32: return v.value_s32.value > 0 ? static_cast<uint32_t>(v.value_s32.value) : 0U;
        case SCS_VALUE_TYPE_s64: return v.value_s64.value > 0 ? static_cast<uint32_t>(v.value_s64.value) : 0U;
        default: return 0U;
    }
}

SCSAPI_VOID onConfiguration(const scs_event_t, const void* const eventInfo, const scs_context_t) {
    const auto* info = static_cast<const scs_telemetry_configuration_t*>(eventInfo);
    if (!info || !info->id) return;

    std::lock_guard<std::mutex> lock(g_telem.mtx);
    if (std::strcmp(info->id, SCS_TELEMETRY_CONFIG_controls) == 0) {
        for (const scs_named_value_t* cur = info->attributes; cur && cur->name; ++cur) {
            if (std::strcmp(cur->name, SCS_TELEMETRY_CONFIG_ATTRIBUTE_shifter_type) == 0 &&
                cur->value.type == SCS_VALUE_TYPE_string && cur->value.value_string.value) {
                const char* st = cur->value.value_string.value;
                const bool isAuto = (std::strcmp(st, SCS_SHIFTER_TYPE_arcade) == 0 ||
                                     std::strcmp(st, SCS_SHIFTER_TYPE_automatic) == 0);
                if (isAuto) g_telem.pkt.safetyFlags |= SAFETY_AUTO_TRANSMISSION;
                else        g_telem.pkt.safetyFlags &= ~SAFETY_AUTO_TRANSMISSION;
            }
        }
        return;
    }

    if (std::strcmp(info->id, SCS_TELEMETRY_CONFIG_job) == 0 ||
        std::strcmp(info->id, SCS_TELEMETRY_CONFIG_car_job) == 0) {
        bool hasAttrs = (info->attributes && info->attributes[0].name != nullptr);
        if (!hasAttrs) {
            if (g_telem.scheduleMode == SCHEDULE_MODE_JOB) {
                g_telem.scheduleMode = SCHEDULE_MODE_NONE;
                g_telem.sourceCity.clear();
                g_telem.destCity.clear();
                g_telem.jobMarket.clear();
                g_telem.deliveryDeadlineMin = 0;
                g_telem.scheduleDirty = true;
            }
            return;
        }
        if (g_telem.scheduleMode != SCHEDULE_MODE_BUS) {
            g_telem.scheduleMode = SCHEDULE_MODE_JOB;
        }
        for (const scs_named_value_t* cur = info->attributes; cur && cur->name; ++cur) {
            if (std::strcmp(cur->name, SCS_TELEMETRY_CONFIG_ATTRIBUTE_source_city) == 0 &&
                cur->value.type == SCS_VALUE_TYPE_string && cur->value.value_string.value) {
                g_telem.sourceCity = cur->value.value_string.value;
            } else if (std::strcmp(cur->name, SCS_TELEMETRY_CONFIG_ATTRIBUTE_destination_city) == 0 &&
                       cur->value.type == SCS_VALUE_TYPE_string && cur->value.value_string.value) {
                g_telem.destCity = cur->value.value_string.value;
            } else if (std::strcmp(cur->name, SCS_TELEMETRY_CONFIG_ATTRIBUTE_delivery_time) == 0) {
                g_telem.deliveryDeadlineMin = readU32Value(cur->value);
            } else if (std::strcmp(cur->name, SCS_TELEMETRY_CONFIG_ATTRIBUTE_job_market) == 0 &&
                       cur->value.type == SCS_VALUE_TYPE_string && cur->value.value_string.value) {
                g_telem.jobMarket = cur->value.value_string.value;
            }
        }
        g_telem.scheduleDirty = true;
        return;
    }

    if (std::strcmp(info->id, SCS_TELEMETRY_CONFIG_bus_job) == 0) {
        if (!g_coachSupported.load(std::memory_order_relaxed)) return;
        bool hasAttrs = (info->attributes && info->attributes[0].name != nullptr);
        for (size_t i = 0; i < MAX_SCHEDULE_STOPS; ++i) g_telem.stops[i] = StopScheduleEntry{};
        g_telem.busStopCount = 0;
        g_telem.totalPassengers = 0;

        if (!hasAttrs) {
            g_telem.scheduleMode = SCHEDULE_MODE_NONE;
            g_telem.pkt.passengerSatisfactionPct = 255;
            g_telem.pkt.busStageCount = 0;
            g_telem.pkt.busStageCurrent = 0;
            g_telem.scheduleDirty = true;
            return;
        }

        g_telem.scheduleMode = SCHEDULE_MODE_BUS;
        uint32_t maxIdxPlusOne = 0;
        for (const scs_named_value_t* cur = info->attributes; cur && cur->name; ++cur) {
            const uint32_t idx = cur->index;
            const char* nm = cur->name;
            if (std::strcmp(nm, "bus_job.market") == 0 && cur->value.type == SCS_VALUE_TYPE_string && cur->value.value_string.value) {
                g_telem.jobMarket = cur->value.value_string.value;
            } else if (std::strcmp(nm, "bus.stages.count") == 0) {
                g_telem.busStopCount = static_cast<uint8_t>(std::min<uint32_t>(readU32Value(cur->value), MAX_SCHEDULE_STOPS));
                g_telem.pkt.busStageCount = g_telem.busStopCount;
            } else if (idx != SCS_U32_NIL && idx < MAX_SCHEDULE_STOPS) {
                auto& st = g_telem.stops[idx];
                st.present = true;
                if (idx + 1 > maxIdxPlusOne) maxIdxPlusOne = idx + 1;

                if (std::strcmp(nm, "stop.name") == 0 && cur->value.type == SCS_VALUE_TYPE_string && cur->value.value_string.value) {
                    st.name = cur->value.value_string.value;
                } else if (std::strncmp(nm, "stop.city", 9) == 0 && cur->value.type == SCS_VALUE_TYPE_string && cur->value.value_string.value) {
                    if (st.city.empty() || std::strcmp(nm, "stop.city") == 0 || std::strcmp(nm, "stop.city.name") == 0) {
                        st.city = cur->value.value_string.value;
                    }
                } else if (std::strcmp(nm, "stop.type") == 0 && cur->value.type == SCS_VALUE_TYPE_string && cur->value.value_string.value) {
                    st.stopType = cur->value.value_string.value;
                } else if (std::strcmp(nm, "stop.arrival_time.planned") == 0) {
                    st.plannedArrMin = readU32Value(cur->value);
                } else if (std::strcmp(nm, "stop.arrival_time.actual") == 0) {
                    st.actualArrMin = readU32Value(cur->value);
                } else if (std::strcmp(nm, "stop.departure_time.planned") == 0) {
                    st.plannedDepMin = readU32Value(cur->value);
                } else if (std::strcmp(nm, "stop.departure_time.actual") == 0) {
                    st.actualDepMin = readU32Value(cur->value);
                } else if (std::strcmp(nm, "stop.entering_passengers.planned") == 0) {
                    st.enteringPax = static_cast<uint16_t>(readU32Value(cur->value));
                    g_telem.totalPassengers = static_cast<uint16_t>(g_telem.totalPassengers + st.enteringPax);
                } else if (std::strcmp(nm, "stop.leaving_passengers.planned") == 0) {
                    st.leavingPax = static_cast<uint16_t>(readU32Value(cur->value));
                }
            }
        }
        if (g_telem.busStopCount == 0 && maxIdxPlusOne > 0) {
            g_telem.busStopCount = static_cast<uint8_t>(maxIdxPlusOne);
            g_telem.pkt.busStageCount = g_telem.busStopCount;
        }
        if (g_telem.busStopCount > 0) {
            const auto& firstSt = g_telem.stops[0];
            const auto& lastSt  = g_telem.stops[g_telem.busStopCount - 1];
            if (!firstSt.name.empty()) g_telem.sourceCity = firstSt.name;
            else if (!firstSt.city.empty()) g_telem.sourceCity = firstSt.city;
            if (!lastSt.name.empty()) g_telem.destCity = lastSt.name;
            else if (!lastSt.city.empty()) g_telem.destCity = lastSt.city;
        }
        g_telem.scheduleDirty = true;
        return;
    }

    if (std::strcmp(info->id, SCS_TELEMETRY_CONFIG_truck) != 0) return;

    auto containsEvToken = [](std::string s) {
        for (char& ch : s) {
            if (ch >= 'A' && ch <= 'Z') ch = static_cast<char>(ch + ('a' - 'A'));
        }
        static constexpr const char* kEvTokens[] = {
            "etech", "e-tech", "_bev", ".bev", "2024e", "xf_electric", "xd_electric",
            "electric", "seway", "e-way", "etgx", "eactros", "efh",
            "coach_e", "ebus", "e-bus", "ecitaro", "urbino_e", "yutong", "zero_emission"
        };
        for (const char* tok : kEvTokens) {
            if (s.find(tok) != std::string::npos) return true;
        }
        return false;
    };

    auto containsCoachToken = [](std::string s) {
        for (char& ch : s) {
            if (ch >= 'A' && ch <= 'Z') ch = static_cast<char>(ch + ('a' - 'A'));
        }
        static constexpr const char* kCoachTokens[] = {
            "coach", "bus", "tourismo", "travego", "intouro", "citaro", "setra",
            "lions_coach", "irizar", "marcopolo", "touring", "volvo_9700", "volvo_9900",
            "neoplan", "skyliner", "cityliner", "tourliner", "temsa", "otokar",
            "yutong", "futura", "magelys", "evadys", "crossway"
        };
        for (const char* tok : kCoachTokens) {
            if (s.find(tok) != std::string::npos) return true;
        }
        return false;
    };

    bool hasAttrs = (info->attributes && info->attributes[0].name != nullptr);
    g_telem.physicsEvConfirmed = false;
    g_telem.configEvMatched = false;
    g_telem.configCoachMatched = false;
    g_telem.fuelCapacityReported = false;
    g_telem.fuelCapacityLiters = 0.0f;
    g_telem.observedMaxFuel = 0.0f;
    g_telem.adblueCapacityReported = false;
    g_telem.adblueCapacityLiters = 0.0f;
    g_telem.hasAdblueTank = false;

    std::string identCombined;
    if (hasAttrs) {
        for (const scs_named_value_t* cur = info->attributes; cur && cur->name; ++cur) {
            if (std::strcmp(cur->name, SCS_TELEMETRY_CONFIG_ATTRIBUTE_rpm_limit) == 0 && cur->value.type == SCS_VALUE_TYPE_float) {
                g_telem.pkt.maxRpm = cur->value.value_float.value;
            } else if (std::strcmp(cur->name, SCS_TELEMETRY_CONFIG_ATTRIBUTE_fuel_capacity) == 0 && cur->value.type == SCS_VALUE_TYPE_float) {
                if (cur->value.value_float.value > 0.5f) {
                    g_telem.fuelCapacityLiters = cur->value.value_float.value;
                    g_telem.fuelCapacityReported = true;
                }
            } else if (std::strcmp(cur->name, SCS_TELEMETRY_CONFIG_ATTRIBUTE_adblue_capacity) == 0 && cur->value.type == SCS_VALUE_TYPE_float) {
                g_telem.adblueCapacityReported = true;
                if (cur->value.value_float.value > 0.5f) {
                    g_telem.adblueCapacityLiters = cur->value.value_float.value;
                    g_telem.hasAdblueTank = true;
                } else {
                    g_telem.hasAdblueTank = false;
                }
            } else if (std::strcmp(cur->name, SCS_TELEMETRY_CONFIG_ATTRIBUTE_forward_gear_count) == 0 && cur->value.type == SCS_VALUE_TYPE_u32) {
                g_telem.pkt.forwardGears = static_cast<uint8_t>(cur->value.value_u32.value);
            } else if ((std::strcmp(cur->name, SCS_TELEMETRY_CONFIG_ATTRIBUTE_id) == 0 ||
                        std::strcmp(cur->name, SCS_TELEMETRY_CONFIG_ATTRIBUTE_name) == 0 ||
                        std::strcmp(cur->name, SCS_TELEMETRY_CONFIG_ATTRIBUTE_brand_id) == 0 ||
                        std::strcmp(cur->name, SCS_TELEMETRY_CONFIG_ATTRIBUTE_brand) == 0) &&
                       cur->value.type == SCS_VALUE_TYPE_string && cur->value.value_string.value) {
                identCombined += cur->value.value_string.value;
                identCombined.push_back(' ');
            } else if (std::strcmp(cur->name, SCS_TELEMETRY_CONFIG_ATTRIBUTE_wheel_count) == 0 && cur->value.type == SCS_VALUE_TYPE_u32) {
                g_telem.wheelCount = std::min<uint32_t>(cur->value.value_u32.value, static_cast<uint32_t>(MAX_MONITORED_WHEELS));
                for (size_t w = 0; w < MAX_MONITORED_WHEELS; ++w) {
                    g_telem.hasPrevSusp[w] = false;
                    g_telem.prevSuspDefl[w] = 0.0f;
                }
            }
        }
    }

    if (containsEvToken(identCombined)) {
        g_telem.configEvMatched = true;
    }
    if (containsCoachToken(identCombined)) {
        g_telem.configCoachMatched = true;
    }
    if (!g_telem.hasAdblueTank) {
        g_telem.pkt.adbluePercent = 255;
        g_telem.pkt.evFlags |= EV_FLAG_ADBLUE_NONE;
    } else {
        g_telem.pkt.evFlags &= ~EV_FLAG_ADBLUE_NONE;
    }
    if (g_telem.isEvLocked()) {
        g_telem.pkt.evFlags |= EV_FLAG_POWERTRAIN_BEV;
    } else {
        g_telem.pkt.evFlags &= ~EV_FLAG_POWERTRAIN_BEV;
    }
    if (g_telem.configCoachMatched || g_telem.scheduleMode == SCHEDULE_MODE_BUS) {
        g_telem.pkt.evFlags |= EV_FLAG_COACH_VEHICLE;
    } else {
        g_telem.pkt.evFlags &= ~EV_FLAG_COACH_VEHICLE;
    }
    g_telem.scheduleDirty = true;
}

SCSAPI_VOID onGameplayEvent(const scs_event_t, const void* const eventInfo, const scs_context_t) {
    const auto* ev = static_cast<const scs_telemetry_gameplay_event_t*>(eventInfo);
    if (!ev || !ev->id) return;
    if (std::strcmp(ev->id, "bus_job.completed") == 0 ||
        std::strcmp(ev->id, "bus_job.cancelled") == 0 ||
        std::strcmp(ev->id, SCS_TELEMETRY_GAMEPLAY_EVENT_job_delivered) == 0 ||
        std::strcmp(ev->id, SCS_TELEMETRY_GAMEPLAY_EVENT_job_cancelled) == 0) {
        std::lock_guard<std::mutex> lock(g_telem.mtx);
        g_telem.scheduleMode = SCHEDULE_MODE_NONE;
        g_telem.busStopCount = 0;
        g_telem.totalPassengers = 0;
        g_telem.pkt.busStageCount = 0;
        g_telem.pkt.busStageCurrent = 0;
        g_telem.pkt.passengerSatisfactionPct = 255;
        g_telem.sourceCity.clear();
        g_telem.destCity.clear();
        g_telem.scheduleDirty = true;
    }
}

SCSAPI_VOID onTelemFloat(const scs_string_t, const scs_u32_t, const scs_value_t* const val, const scs_context_t ctx) {
    if (!val || val->type != SCS_VALUE_TYPE_float || !ctx) return;
    std::lock_guard<std::mutex> lock(g_telem.mtx);
    *static_cast<float*>(ctx) = val->value_float.value;
}

SCSAPI_VOID onTelemS32(const scs_string_t, const scs_u32_t, const scs_value_t* const val, const scs_context_t ctx) {
    if (!val || val->type != SCS_VALUE_TYPE_s32 || !ctx) return;
    std::lock_guard<std::mutex> lock(g_telem.mtx);
    *static_cast<int8_t*>(ctx) = static_cast<int8_t>(val->value_s32.value);
}

SCSAPI_VOID onTelemGameTime(const scs_string_t, const scs_u32_t, const scs_value_t* const val, const scs_context_t) {
    if (!val) return;
    const uint32_t t = readU32Value(*val);
    std::lock_guard<std::mutex> lock(g_telem.mtx);
    g_telem.pkt.gameTimeMin = t;
}

SCSAPI_VOID onTelemWorldPlacement(const scs_string_t, const scs_u32_t, const scs_value_t* const val, const scs_context_t) {
    if (!val || val->type != SCS_VALUE_TYPE_dplacement) return;
    const float wx = static_cast<float>(val->value_dplacement.position.x);
    const float wz = static_cast<float>(val->value_dplacement.position.z);
    // SCS heading: [0,1) counterclockwise from North (-Z). Convert to clockwise degrees [0,360).
    float h = std::fmod((1.0f - val->value_dplacement.orientation.heading) * 360.0f, 360.0f);
    if (h < 0.0f) h += 360.0f;
    std::lock_guard<std::mutex> lock(g_telem.mtx);
    g_telem.pkt.worldX = wx;
    g_telem.pkt.worldZ = wz;
    g_telem.pkt.headingDeg = h;
}

SCSAPI_VOID onTelemBusStageCount(const scs_string_t, const scs_u32_t, const scs_value_t* const val, const scs_context_t) {
    if (!val) return;
    const uint8_t cnt = static_cast<uint8_t>(std::min<uint32_t>(readU32Value(*val), 255));
    std::lock_guard<std::mutex> lock(g_telem.mtx);
    if (g_telem.pkt.busStageCount != cnt) {
        g_telem.pkt.busStageCount = cnt;
        g_telem.scheduleDirty = true;
    }
}

SCSAPI_VOID onTelemBusStageCurrent(const scs_string_t, const scs_u32_t, const scs_value_t* const val, const scs_context_t) {
    if (!val) return;
    const uint8_t cur = static_cast<uint8_t>(std::min<uint32_t>(readU32Value(*val), 255));
    std::lock_guard<std::mutex> lock(g_telem.mtx);
    if (g_telem.pkt.busStageCurrent != cur) {
        g_telem.pkt.busStageCurrent = cur;
        g_telem.scheduleDirty = true;
    }
}

SCSAPI_VOID onTelemPassengerSatisfaction(const scs_string_t, const scs_u32_t, const scs_value_t* const val, const scs_context_t) {
    if (!val || val->type != SCS_VALUE_TYPE_float) return;
    float s = val->value_float.value;
    if (s <= 1.05f) s *= 100.0f; // SCS 1.62 reports [0.0..1.0]
    std::lock_guard<std::mutex> lock(g_telem.mtx);
    g_telem.pkt.passengerSatisfactionPct = static_cast<uint8_t>(std::clamp(std::lround(s), 0L, 100L));
}

SCSAPI_VOID onTelemBoolDash(const scs_string_t, const scs_u32_t, const scs_value_t* const val, const scs_context_t ctx) {
    if (!val || val->type != SCS_VALUE_TYPE_bool || !ctx) return;
    const uint16_t bit = static_cast<uint16_t>(reinterpret_cast<uintptr_t>(ctx));
    std::lock_guard<std::mutex> lock(g_telem.mtx);
    if (val->value_bool.value) g_telem.pkt.dashboardFlags |= bit;
    else                       g_telem.pkt.dashboardFlags &= ~bit;
}

SCSAPI_VOID onTelemBoolSafety(const scs_string_t, const scs_u32_t, const scs_value_t* const val, const scs_context_t ctx) {
    if (!val || val->type != SCS_VALUE_TYPE_bool || !ctx) return;
    const uint8_t bit = static_cast<uint8_t>(reinterpret_cast<uintptr_t>(ctx));
    std::lock_guard<std::mutex> lock(g_telem.mtx);
    if (val->value_bool.value) g_telem.pkt.safetyFlags |= bit;
    else                       g_telem.pkt.safetyFlags &= ~bit;
}

SCSAPI_VOID onTelemSpeedMps(const scs_string_t, const scs_u32_t, const scs_value_t* const val, const scs_context_t) {
    if (!val || val->type != SCS_VALUE_TYPE_float) return;
    const float nextSpeed = std::abs(val->value_float.value) * 3.6f;
    std::lock_guard<std::mutex> lock(g_telem.mtx);
    const float dv = g_telem.prevSpeedKmh - nextSpeed;
    if (dv > 14.0f && g_telem.prevSpeedKmh > 18.0f) {
        g_telem.collisionShockPeak = std::max(g_telem.collisionShockPeak, std::min(255.0f, 180.0f + (dv - 14.0f) * 6.0f));
    }
    g_telem.prevSpeedKmh = nextSpeed;
    g_telem.pkt.speedKmh = nextSpeed;
}

SCSAPI_VOID onTelemCruiseMps(const scs_string_t, const scs_u32_t, const scs_value_t* const val, const scs_context_t) {
    if (!val || val->type != SCS_VALUE_TYPE_float) return;
    const float kmh = std::max(0.0f, val->value_float.value * 3.6f);
    std::lock_guard<std::mutex> lock(g_telem.mtx);
    g_telem.pkt.cruiseSpeedKmh = static_cast<uint8_t>(std::clamp(kmh > 0.0f ? kmh + 0.5f : 0.0f, 0.0f, 255.0f));
    g_telem.pkt.cruiseSpeed10  = static_cast<uint16_t>(std::clamp(kmh * 10.0f + 0.5f, 0.0f, 65535.0f));
    if (kmh > 0.5f) g_telem.pkt.dashboardFlags |= DASH_CRUISE_ACTIVE;
    else            g_telem.pkt.dashboardFlags &= ~DASH_CRUISE_ACTIVE;
}

SCSAPI_VOID onTelemSpeedLimitMps(const scs_string_t, const scs_u32_t, const scs_value_t* const val, const scs_context_t) {
    if (!val || val->type != SCS_VALUE_TYPE_float) return;
    const float kmh = std::max(0.0f, val->value_float.value * 3.6f);
    std::lock_guard<std::mutex> lock(g_telem.mtx);
    g_telem.pkt.speedLimitKmh = static_cast<uint8_t>(std::clamp(kmh > 0.0f ? kmh + 0.5f : 0.0f, 0.0f, 255.0f));
    g_telem.pkt.speedLimit10  = static_cast<uint16_t>(std::clamp(kmh * 10.0f + 0.5f, 0.0f, 65535.0f));
}

SCSAPI_VOID onTelemBoolEvFlag(const scs_string_t, const scs_u32_t, const scs_value_t* const val, const scs_context_t ctx) {
    if (!val || val->type != SCS_VALUE_TYPE_bool || !ctx) return;
    const uint8_t bit = static_cast<uint8_t>(reinterpret_cast<uintptr_t>(ctx));
    std::lock_guard<std::mutex> lock(g_telem.mtx);
    if (val->value_bool.value) g_telem.pkt.evFlags |= bit;
    else                       g_telem.pkt.evFlags &= ~bit;
}

SCSAPI_VOID onTelemFuelLiters(const scs_string_t, const scs_u32_t, const scs_value_t* const val, const scs_context_t) {
    if (!val || val->type != SCS_VALUE_TYPE_float) return;
    const float amt = std::max(0.0f, val->value_float.value);
    std::lock_guard<std::mutex> lock(g_telem.mtx);
    float denom = g_telem.fuelCapacityLiters;
    if (!g_telem.fuelCapacityReported || denom <= 0.5f) {
        g_telem.observedMaxFuel = std::max(g_telem.observedMaxFuel, amt);
        denom = g_telem.observedMaxFuel > 0.5f ? g_telem.observedMaxFuel : 100.0f;
    }
    float pct = (amt / denom) * 100.0f;
    g_telem.pkt.fuelPercent = static_cast<uint8_t>(std::clamp(pct, 0.0f, 100.0f));
}

SCSAPI_VOID onTelemAdblueLiters(const scs_string_t, const scs_u32_t, const scs_value_t* const val, const scs_context_t) {
    if (!val || val->type != SCS_VALUE_TYPE_float) return;
    std::lock_guard<std::mutex> lock(g_telem.mtx);
    if (!g_telem.hasAdblueTank || g_telem.adblueCapacityLiters <= 0.5f) {
        g_telem.pkt.adbluePercent = 255;
        return;
    }
    float pct = (val->value_float.value / g_telem.adblueCapacityLiters) * 100.0f;
    g_telem.pkt.adbluePercent = static_cast<uint8_t>(std::clamp(pct, 0.0f, 100.0f));
}

SCSAPI_VOID onTelemFuelRangeKm(const scs_string_t, const scs_u32_t, const scs_value_t* const val, const scs_context_t) {
    if (!val || val->type != SCS_VALUE_TYPE_float) return;
    const long rk = std::clamp(std::lround(std::max(0.0f, val->value_float.value)), 0L, 65535L);
    std::lock_guard<std::mutex> lock(g_telem.mtx);
    g_telem.pkt.rangeKm = static_cast<uint16_t>(rk);
}

SCSAPI_VOID onTelemNavDistance(const scs_string_t, const scs_u32_t, const scs_value_t* const val, const scs_context_t) {
    if (!val || val->type != SCS_VALUE_TYPE_float) return;
    std::lock_guard<std::mutex> lock(g_telem.mtx);
    g_telem.pkt.routeDistanceKm = static_cast<uint16_t>(std::max(0.0f, val->value_float.value / 1000.0f));
}

SCSAPI_VOID onTelemNavTime(const scs_string_t, const scs_u32_t, const scs_value_t* const val, const scs_context_t) {
    if (!val || val->type != SCS_VALUE_TYPE_float) return;
    std::lock_guard<std::mutex> lock(g_telem.mtx);
    g_telem.pkt.routeTimeMin = static_cast<uint16_t>(std::max(0.0f, val->value_float.value / 60.0f));
}

SCSAPI_VOID onTelemWear(const scs_string_t, const scs_u32_t, const scs_value_t* const val, const scs_context_t ctx) {
    if (!val || val->type != SCS_VALUE_TYPE_float) return;
    const size_t idx = reinterpret_cast<uintptr_t>(ctx);
    if (idx >= 5) return;
    std::lock_guard<std::mutex> lock(g_telem.mtx);
    g_telem.wearValues[idx] = val->value_float.value;
    float maxW = 0.0f;
    for (float w : g_telem.wearValues) maxW = std::max(maxW, w);
    const uint8_t nextPct = static_cast<uint8_t>(std::clamp(maxW * 100.0f, 0.0f, 100.0f));
    if (nextPct > g_telem.prevDamagePct) {
        g_telem.collisionShockPeak = 255.0f;
    }
    g_telem.prevDamagePct = nextPct;
    g_telem.pkt.truckDamagePct = nextPct;
}

SCSAPI_VOID onTelemRetarder(const scs_string_t, const scs_u32_t, const scs_value_t* const val, const scs_context_t) {
    if (!val || val->type != SCS_VALUE_TYPE_u32) return;
    const uint8_t lvl = static_cast<uint8_t>(val->value_u32.value);
    std::lock_guard<std::mutex> lock(g_telem.mtx);
    g_telem.pkt.retarderLevel = lvl;
    if (lvl > 0) g_telem.pkt.dashboardFlags |= DASH_RETARDER_ACTIVE;
    else         g_telem.pkt.dashboardFlags &= ~DASH_RETARDER_ACTIVE;
}

SCSAPI_VOID onTelemTempC(const scs_string_t, const scs_u32_t, const scs_value_t* const val, const scs_context_t ctx) {
    if (!val || val->type != SCS_VALUE_TYPE_float || !ctx) return;
    std::lock_guard<std::mutex> lock(g_telem.mtx);
    *static_cast<int16_t*>(ctx) = static_cast<int16_t>(std::lround(val->value_float.value));
}

SCSAPI_VOID onTelemVolts10(const scs_string_t, const scs_u32_t, const scs_value_t* const val, const scs_context_t) {
    if (!val || val->type != SCS_VALUE_TYPE_float) return;
    const float v10 = std::clamp(val->value_float.value * 10.0f, 0.0f, 255.0f);
    std::lock_guard<std::mutex> lock(g_telem.mtx);
    g_telem.pkt.batteryVolts10 = static_cast<uint8_t>(std::lround(v10));
}

SCSAPI_VOID onTelemWheelSusp(const scs_string_t, const scs_u32_t index, const scs_value_t* const val, const scs_context_t) {
    if (!val || val->type != SCS_VALUE_TYPE_float || index >= MAX_MONITORED_WHEELS) return;
    const float defl = val->value_float.value;
    std::lock_guard<std::mutex> lock(g_telem.mtx);
    if (g_telem.hasPrevSusp[index]) {
        const float delta = std::abs(defl - g_telem.prevSuspDefl[index]);
        if (delta > 0.008f && g_telem.pkt.speedKmh > 2.0f) {
            const float impulse = std::min(255.0f, (delta - 0.008f) * 3200.0f);
            g_telem.suspRumblePeak = std::max(g_telem.suspRumblePeak, impulse);
        }
    }
    g_telem.prevSuspDefl[index] = defl;
    g_telem.hasPrevSusp[index] = true;
}

SCSAPI_VOID onTelemWheelOnGround(const scs_string_t, const scs_u32_t index, const scs_value_t* const val, const scs_context_t) {
    if (!val || val->type != SCS_VALUE_TYPE_bool || index >= MAX_MONITORED_WHEELS) return;
    std::lock_guard<std::mutex> lock(g_telem.mtx);
    g_telem.wheelOnGround[index] = (val->value_bool.value != 0);
}

SCSAPI_VOID onTelemWheelSubstance(const scs_string_t, const scs_u32_t index, const scs_value_t* const val, const scs_context_t) {
    if (!val || val->type != SCS_VALUE_TYPE_u32 || index >= MAX_MONITORED_WHEELS) return;
    const uint32_t sub = val->value_u32.value;
    std::lock_guard<std::mutex> lock(g_telem.mtx);
    const uint32_t prev = g_telem.wheelSubstance[index];
    g_telem.wheelSubstance[index] = sub;
    if (g_telem.pkt.speedKmh > 5.0f && g_telem.wheelOnGround[index]) {
        if (sub != prev) {
            g_telem.surfaceRumbleLevel = std::max(g_telem.surfaceRumbleLevel, 110.0f);
        } else if (sub > 0) {
            const float speedNorm = std::min(1.0f, g_telem.pkt.speedKmh / 60.0f);
            g_telem.surfaceRumbleLevel = std::max(g_telem.surfaceRumbleLevel, 65.0f * speedNorm);
        }
    }
}

SCSAPI_VOID onTelemAccel(const scs_string_t, const scs_u32_t, const scs_value_t* const val, const scs_context_t) {
    if (!val || val->type != SCS_VALUE_TYPE_fvector) return;
    const float latG  = (val->value_fvector.x / 9.80665f) * 100.0f;
    const float longG = (val->value_fvector.z / 9.80665f) * 100.0f;
    std::lock_guard<std::mutex> lock(g_telem.mtx);
    g_telem.longAccelMps2            = val->value_fvector.z;
    g_telem.pkt.lateralG100      = static_cast<int8_t>(std::clamp(latG, -127.0f, 127.0f));
    g_telem.pkt.longitudinalG100 = static_cast<int8_t>(std::clamp(longG, -127.0f, 127.0f));

    // Hybrid EV runtime physics confirmation: combustion engines idle >= 450 RPM & >= 20 PSI oil when running.
    const bool motorOn = (g_telem.pkt.evFlags & EV_FLAG_MOTOR_ACTIVE) != 0;
    if (motorOn && !g_telem.hasAdblueTank && g_telem.oilPressurePsi < 1.0f &&
        g_telem.pkt.speedKmh < 0.8f && g_telem.effThrottle < 0.02f && g_telem.pkt.engineRpm < 80.0f) {
        if (!g_telem.physicsEvConfirmed) {
            g_telem.physicsEvConfirmed = true;
            g_telem.scheduleDirty = true;
        }
    } else if (g_telem.oilPressurePsi > 12.0f && !g_telem.configEvMatched) {
        g_telem.physicsEvConfirmed = false;
    }

    const bool isEv = g_telem.isEvLocked();
    const float rpmNorm = (g_telem.pkt.maxRpm > 100.0f) ? (g_telem.pkt.engineRpm / g_telem.pkt.maxRpm) : 0.0f;
    const float gPeak   = std::max(std::abs(latG), std::abs(longG));
    const float gLarge  = (gPeak > 28.0f) ? std::min(255.0f, (gPeak - 28.0f) * 4.5f) : 0.0f;

    // Only emit subtle drivetrain shudder under high load / near redline so smooth highway cruise stays quiet.
    const float drivetrainRumble = isEv
        ? (g_telem.effThrottle > 0.85f && g_telem.pkt.speedKmh < 35.0f ? 28.0f : 0.0f)
        : (rpmNorm > 0.86f ? (rpmNorm - 0.86f) * 260.0f : 0.0f);
    const float combinedSmall = std::max(drivetrainRumble, g_telem.surfaceRumbleLevel);
    const float combinedLarge = std::max({gLarge, g_telem.suspRumblePeak, g_telem.collisionShockPeak});
    g_telem.pkt.rumbleSmall = static_cast<uint8_t>(std::clamp(combinedSmall, 0.0f, 255.0f));
    g_telem.pkt.rumbleLarge = static_cast<uint8_t>(std::clamp(combinedLarge, 0.0f, 255.0f));
}

} // namespace

SCSAPI_RESULT scs_input_init(const scs_u32_t version, const scs_input_init_params_t* const params) {
    if (version != SCS_INPUT_VERSION_1_00 || !params) return SCS_RESULT_unsupported;

    const auto* v100 = reinterpret_cast<const scs_input_init_params_v100_t*>(params);
    if (!g_scsLog) g_scsLog = v100->common.log;
    updateGameVersionCapabilities(v100->common.game_version);

    scs_input_device_input_t scsInputs[TOTAL_INPUT_CHANS]{};
    for (size_t i = 0; i < TOTAL_INPUT_CHANS; ++i) {
        scsInputs[i].name = kChannels[i].name;
        scsInputs[i].display_name = kChannels[i].displayName;
        scsInputs[i].value_type = kChannels[i].type;
    }

    scs_input_device_t device{};
    device.name = "ets2_phone_cockpit";
    device.display_name = "ETS2 Phone Cockpit Controller";
    device.type = SCS_INPUT_DEVICE_TYPE_generic;
    device.input_count = static_cast<scs_u32_t>(TOTAL_INPUT_CHANS);
    device.inputs = scsInputs;
    device.input_active_callback = &inputActivityCallback;
    device.input_event_callback = &inputNextEventCallback;
    device.callback_context = nullptr;

    if (v100->register_device(&device) != SCS_RESULT_ok) {
        logWarn("[ETS2Phone] register_device failed.");
        return SCS_RESULT_generic_error;
    }

    logInfo("[ETS2Phone] scs_input_init succeeded: 90 inputs (6 axes + 84 buttons) registered.");
    ensureNetworkStarted();
    return SCS_RESULT_ok;
}

SCSAPI_VOID scs_input_shutdown(void) {
    ensureNetworkStopped();
}

SCSAPI_RESULT scs_telemetry_init(const scs_u32_t version, const scs_telemetry_init_params_t* const params) {
    if (version != SCS_TELEMETRY_VERSION_1_01 || !params) return SCS_RESULT_unsupported;

    const auto* v100 = reinterpret_cast<const scs_telemetry_init_params_v100_t*>(params);
    if (!g_scsLog) g_scsLog = v100->common.log;
    updateGameVersionCapabilities(v100->common.game_version);

    {
        std::lock_guard<std::mutex> lock(g_telem.mtx);
        g_telem.pkt.maxRpm = 2500.0f;
        g_telem.pkt.forwardGears = 12;
        g_telem.pkt.fuelPercent = 100;
        g_telem.pkt.adbluePercent = 100;
        g_telem.pkt.passengerSatisfactionPct = 255;
    }

    v100->register_for_event(SCS_TELEMETRY_EVENT_configuration, &onConfiguration, nullptr);
    v100->register_for_event(SCS_TELEMETRY_EVENT_gameplay, &onGameplayEvent, nullptr);

    auto reg = v100->register_for_channel;
    reg(SCS_TELEMETRY_CHANNEL_game_time, SCS_U32_NIL, SCS_VALUE_TYPE_u32, SCS_TELEMETRY_CHANNEL_FLAG_none, &onTelemGameTime, nullptr);
    reg(SCS_TELEMETRY_TRUCK_CHANNEL_world_placement, SCS_U32_NIL, SCS_VALUE_TYPE_dplacement, SCS_TELEMETRY_CHANNEL_FLAG_none, &onTelemWorldPlacement, nullptr);
    if (g_coachSupported.load(std::memory_order_relaxed)) {
        reg("bus.stages.count", SCS_U32_NIL, SCS_VALUE_TYPE_u32, SCS_TELEMETRY_CHANNEL_FLAG_none, &onTelemBusStageCount, nullptr);
        reg("bus.stages.current", SCS_U32_NIL, SCS_VALUE_TYPE_u32, SCS_TELEMETRY_CHANNEL_FLAG_none, &onTelemBusStageCurrent, nullptr);
        reg("passenger.satisfaction", SCS_U32_NIL, SCS_VALUE_TYPE_float, SCS_TELEMETRY_CHANNEL_FLAG_none, &onTelemPassengerSatisfaction, nullptr);
    }

    reg(SCS_TELEMETRY_TRUCK_CHANNEL_speed, SCS_U32_NIL, SCS_VALUE_TYPE_float, SCS_TELEMETRY_CHANNEL_FLAG_none, &onTelemSpeedMps, nullptr);
    reg(SCS_TELEMETRY_TRUCK_CHANNEL_engine_rpm, SCS_U32_NIL, SCS_VALUE_TYPE_float, SCS_TELEMETRY_CHANNEL_FLAG_none, &onTelemFloat, &g_telem.pkt.engineRpm);
    reg(SCS_TELEMETRY_TRUCK_CHANNEL_brake_air_pressure, SCS_U32_NIL, SCS_VALUE_TYPE_float, SCS_TELEMETRY_CHANNEL_FLAG_none, &onTelemFloat, &g_telem.pkt.airPressureBar);
    reg(SCS_TELEMETRY_TRUCK_CHANNEL_displayed_gear, SCS_U32_NIL, SCS_VALUE_TYPE_s32, SCS_TELEMETRY_CHANNEL_FLAG_none, &onTelemS32, &g_telem.pkt.gear);
    reg(SCS_TELEMETRY_TRUCK_CHANNEL_cruise_control, SCS_U32_NIL, SCS_VALUE_TYPE_float, SCS_TELEMETRY_CHANNEL_FLAG_none, &onTelemCruiseMps, nullptr);
    reg(SCS_TELEMETRY_TRUCK_CHANNEL_navigation_speed_limit, SCS_U32_NIL, SCS_VALUE_TYPE_float, SCS_TELEMETRY_CHANNEL_FLAG_none, &onTelemSpeedLimitMps, nullptr);
    reg(SCS_TELEMETRY_TRUCK_CHANNEL_navigation_distance, SCS_U32_NIL, SCS_VALUE_TYPE_float, SCS_TELEMETRY_CHANNEL_FLAG_none, &onTelemNavDistance, nullptr);
    reg(SCS_TELEMETRY_TRUCK_CHANNEL_navigation_time, SCS_U32_NIL, SCS_VALUE_TYPE_float, SCS_TELEMETRY_CHANNEL_FLAG_none, &onTelemNavTime, nullptr);
    reg(SCS_TELEMETRY_TRUCK_CHANNEL_fuel, SCS_U32_NIL, SCS_VALUE_TYPE_float, SCS_TELEMETRY_CHANNEL_FLAG_none, &onTelemFuelLiters, nullptr);
    reg(SCS_TELEMETRY_TRUCK_CHANNEL_fuel_range, SCS_U32_NIL, SCS_VALUE_TYPE_float, SCS_TELEMETRY_CHANNEL_FLAG_none, &onTelemFuelRangeKm, nullptr);
    reg(SCS_TELEMETRY_TRUCK_CHANNEL_fuel_warning, SCS_U32_NIL, SCS_VALUE_TYPE_bool, SCS_TELEMETRY_CHANNEL_FLAG_none, &onTelemBoolEvFlag, reinterpret_cast<scs_context_t>(EV_FLAG_FUEL_LOW_SCS));
    reg(SCS_TELEMETRY_TRUCK_CHANNEL_adblue, SCS_U32_NIL, SCS_VALUE_TYPE_float, SCS_TELEMETRY_CHANNEL_FLAG_none, &onTelemAdblueLiters, nullptr);
    reg(SCS_TELEMETRY_TRUCK_CHANNEL_oil_pressure, SCS_U32_NIL, SCS_VALUE_TYPE_float, SCS_TELEMETRY_CHANNEL_FLAG_none, &onTelemFloat, &g_telem.oilPressurePsi);
    reg(SCS_TELEMETRY_TRUCK_CHANNEL_effective_throttle, SCS_U32_NIL, SCS_VALUE_TYPE_float, SCS_TELEMETRY_CHANNEL_FLAG_none, &onTelemFloat, &g_telem.effThrottle);
    reg(SCS_TELEMETRY_TRUCK_CHANNEL_effective_brake, SCS_U32_NIL, SCS_VALUE_TYPE_float, SCS_TELEMETRY_CHANNEL_FLAG_none, &onTelemFloat, &g_telem.effBrake);
    reg(SCS_TELEMETRY_TRUCK_CHANNEL_engine_enabled, SCS_U32_NIL, SCS_VALUE_TYPE_bool, SCS_TELEMETRY_CHANNEL_FLAG_none, &onTelemBoolEvFlag, reinterpret_cast<scs_context_t>(EV_FLAG_MOTOR_ACTIVE));
    reg(SCS_TELEMETRY_TRUCK_CHANNEL_local_linear_acceleration, SCS_U32_NIL, SCS_VALUE_TYPE_fvector, SCS_TELEMETRY_CHANNEL_FLAG_none, &onTelemAccel, nullptr);
    reg(SCS_TELEMETRY_TRUCK_CHANNEL_retarder_level, SCS_U32_NIL, SCS_VALUE_TYPE_u32, SCS_TELEMETRY_CHANNEL_FLAG_none, &onTelemRetarder, nullptr);
    reg(SCS_TELEMETRY_TRUCK_CHANNEL_oil_temperature, SCS_U32_NIL, SCS_VALUE_TYPE_float, SCS_TELEMETRY_CHANNEL_FLAG_none, &onTelemTempC, &g_telem.pkt.oilTempC);
    reg(SCS_TELEMETRY_TRUCK_CHANNEL_water_temperature, SCS_U32_NIL, SCS_VALUE_TYPE_float, SCS_TELEMETRY_CHANNEL_FLAG_none, &onTelemTempC, &g_telem.pkt.waterTempC);
    reg(SCS_TELEMETRY_TRUCK_CHANNEL_battery_voltage, SCS_U32_NIL, SCS_VALUE_TYPE_float, SCS_TELEMETRY_CHANNEL_FLAG_none, &onTelemVolts10, nullptr);

    for (scs_u32_t w = 0; w < static_cast<scs_u32_t>(MAX_MONITORED_WHEELS); ++w) {
        reg(SCS_TELEMETRY_TRUCK_CHANNEL_wheel_susp_deflection, w, SCS_VALUE_TYPE_float, SCS_TELEMETRY_CHANNEL_FLAG_none, &onTelemWheelSusp, nullptr);
        reg(SCS_TELEMETRY_TRUCK_CHANNEL_wheel_on_ground, w, SCS_VALUE_TYPE_bool, SCS_TELEMETRY_CHANNEL_FLAG_none, &onTelemWheelOnGround, nullptr);
        reg(SCS_TELEMETRY_TRUCK_CHANNEL_wheel_substance, w, SCS_VALUE_TYPE_u32, SCS_TELEMETRY_CHANNEL_FLAG_none, &onTelemWheelSubstance, nullptr);
    }

    reg(SCS_TELEMETRY_TRUCK_CHANNEL_wear_engine, SCS_U32_NIL, SCS_VALUE_TYPE_float, SCS_TELEMETRY_CHANNEL_FLAG_none, &onTelemWear, reinterpret_cast<scs_context_t>(0));
    reg(SCS_TELEMETRY_TRUCK_CHANNEL_wear_transmission, SCS_U32_NIL, SCS_VALUE_TYPE_float, SCS_TELEMETRY_CHANNEL_FLAG_none, &onTelemWear, reinterpret_cast<scs_context_t>(1));
    reg(SCS_TELEMETRY_TRUCK_CHANNEL_wear_cabin, SCS_U32_NIL, SCS_VALUE_TYPE_float, SCS_TELEMETRY_CHANNEL_FLAG_none, &onTelemWear, reinterpret_cast<scs_context_t>(2));
    reg(SCS_TELEMETRY_TRUCK_CHANNEL_wear_chassis, SCS_U32_NIL, SCS_VALUE_TYPE_float, SCS_TELEMETRY_CHANNEL_FLAG_none, &onTelemWear, reinterpret_cast<scs_context_t>(3));
    reg(SCS_TELEMETRY_TRUCK_CHANNEL_wear_wheels, SCS_U32_NIL, SCS_VALUE_TYPE_float, SCS_TELEMETRY_CHANNEL_FLAG_none, &onTelemWear, reinterpret_cast<scs_context_t>(4));

    reg(SCS_TELEMETRY_TRUCK_CHANNEL_lblinker, SCS_U32_NIL, SCS_VALUE_TYPE_bool, SCS_TELEMETRY_CHANNEL_FLAG_none, &onTelemBoolDash, reinterpret_cast<scs_context_t>(DASH_LEFT_BLINKER));
    reg(SCS_TELEMETRY_TRUCK_CHANNEL_rblinker, SCS_U32_NIL, SCS_VALUE_TYPE_bool, SCS_TELEMETRY_CHANNEL_FLAG_none, &onTelemBoolDash, reinterpret_cast<scs_context_t>(DASH_RIGHT_BLINKER));
    reg(SCS_TELEMETRY_TRUCK_CHANNEL_hazard_warning, SCS_U32_NIL, SCS_VALUE_TYPE_bool, SCS_TELEMETRY_CHANNEL_FLAG_none, &onTelemBoolDash, reinterpret_cast<scs_context_t>(DASH_HAZARD));
    reg(SCS_TELEMETRY_TRUCK_CHANNEL_parking_brake, SCS_U32_NIL, SCS_VALUE_TYPE_bool, SCS_TELEMETRY_CHANNEL_FLAG_none, &onTelemBoolDash, reinterpret_cast<scs_context_t>(DASH_PARK_BRAKE));
    reg(SCS_TELEMETRY_TRUCK_CHANNEL_electric_enabled, SCS_U32_NIL, SCS_VALUE_TYPE_bool, SCS_TELEMETRY_CHANNEL_FLAG_none, &onTelemBoolDash, reinterpret_cast<scs_context_t>(DASH_ENGINE_RUNNING));
    reg(SCS_TELEMETRY_TRUCK_CHANNEL_brake_air_pressure_warning, SCS_U32_NIL, SCS_VALUE_TYPE_bool, SCS_TELEMETRY_CHANNEL_FLAG_none, &onTelemBoolDash, reinterpret_cast<scs_context_t>(DASH_LOW_AIR_WARN));
    reg(SCS_TELEMETRY_TRUCK_CHANNEL_motor_brake, SCS_U32_NIL, SCS_VALUE_TYPE_bool, SCS_TELEMETRY_CHANNEL_FLAG_none, &onTelemBoolDash, reinterpret_cast<scs_context_t>(DASH_ENGINE_BRK_ACTIVE));
    reg(SCS_TELEMETRY_TRUCK_CHANNEL_light_parking, SCS_U32_NIL, SCS_VALUE_TYPE_bool, SCS_TELEMETRY_CHANNEL_FLAG_none, &onTelemBoolSafety, reinterpret_cast<scs_context_t>(SAFETY_PARK_LIGHTS));
    reg(SCS_TELEMETRY_TRUCK_CHANNEL_light_low_beam, SCS_U32_NIL, SCS_VALUE_TYPE_bool, SCS_TELEMETRY_CHANNEL_FLAG_none, &onTelemBoolDash, reinterpret_cast<scs_context_t>(DASH_LOW_BEAMS));
    reg(SCS_TELEMETRY_TRUCK_CHANNEL_light_high_beam, SCS_U32_NIL, SCS_VALUE_TYPE_bool, SCS_TELEMETRY_CHANNEL_FLAG_none, &onTelemBoolDash, reinterpret_cast<scs_context_t>(DASH_HIGH_BEAMS));
    reg(SCS_TELEMETRY_TRUCK_CHANNEL_light_beacon, SCS_U32_NIL, SCS_VALUE_TYPE_bool, SCS_TELEMETRY_CHANNEL_FLAG_none, &onTelemBoolDash, reinterpret_cast<scs_context_t>(DASH_BEACONS));
    reg(SCS_TELEMETRY_TRUCK_CHANNEL_wipers, SCS_U32_NIL, SCS_VALUE_TYPE_bool, SCS_TELEMETRY_CHANNEL_FLAG_none, &onTelemBoolDash, reinterpret_cast<scs_context_t>(DASH_WIPERS_ACTIVE));
    reg(SCS_TELEMETRY_TRUCK_CHANNEL_differential_lock, SCS_U32_NIL, SCS_VALUE_TYPE_bool, SCS_TELEMETRY_CHANNEL_FLAG_none, &onTelemBoolDash, reinterpret_cast<scs_context_t>(DASH_DIFF_LOCK));
    reg(SCS_TELEMETRY_TRUCK_CHANNEL_lift_axle, SCS_U32_NIL, SCS_VALUE_TYPE_bool, SCS_TELEMETRY_CHANNEL_FLAG_none, &onTelemBoolDash, reinterpret_cast<scs_context_t>(DASH_TRUCK_LIFT_AXLE));
    reg(SCS_TELEMETRY_TRUCK_CHANNEL_trailer_lift_axle, SCS_U32_NIL, SCS_VALUE_TYPE_bool, SCS_TELEMETRY_CHANNEL_FLAG_none, &onTelemBoolDash, reinterpret_cast<scs_context_t>(DASH_TRAILER_LIFT_AXLE));

    reg(SCS_TELEMETRY_TRAILER_CHANNEL_connected, SCS_U32_NIL, SCS_VALUE_TYPE_bool, SCS_TELEMETRY_CHANNEL_FLAG_none, &onTelemBoolSafety, reinterpret_cast<scs_context_t>(SAFETY_TRAILER_CONNECTED));

    {
        char initMsg[160];
        const unsigned int maj = (v100->common.game_version >> 16) & 0xFFFFu;
        const unsigned int min = v100->common.game_version & 0xFFFFu;
        std::snprintf(initMsg, sizeof(initMsg),
                      "[ETS2Phone] scs_telemetry_init succeeded (SDK %u.%u | %s | Coaches %s).",
                      maj, min,
                      g_classicUi.load(std::memory_order_relaxed) ? "Classic UI <=1.57" : "Modern UI 1.58+",
                      g_coachSupported.load(std::memory_order_relaxed) ? "enabled" : "disabled");
        logInfo(initMsg);
    }
    ensureNetworkStarted();
    return SCS_RESULT_ok;
}

SCSAPI_VOID scs_telemetry_shutdown(void) {
    ensureNetworkStopped();
}
