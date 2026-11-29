# ETS2 Phone Controller — Complete Technical Architecture & System Reference (V4)

> [!NOTE]
> This compendium documents the **V4 Native SCS SDK architecture**, **Posture-Invariant 3D Quaternion Swing-Twist steering**, **3-Tier Hardware-Adaptive `CockpitHapticEngine`**, **Electric Truck & Electric Bus (`AUTO | DIESEL | ELECTRIC`) support**, **`0x4532`–`0x4536` UDP + TCP protocol (`76 B` downlink)**, **ETS2 `v1.57.2.2s` + `v1.62+` dual-install support**, `controls.sii` auto-binding, and verification workflows for **ETS2 Phone Controller**.

---

## Table of Contents
1. [Executive Summary & V4 System Architecture](#1-executive-summary--v4-system-architecture)
2. [3D Posture-Invariant Quaternion Steering & Calibration Engine](#2-3d-posture-invariant-quaternion-steering--calibration-engine)
3. [Situation-Aware Haptics (`CockpitHapticEngine`) & Static Synth Audio](#3-situation-aware-haptics-cockpithapticengine--static-synth-audio)
4. [Transmission (`displayed_gear`), Coaches & Dual-Version (`1.57` / `1.62+`) Adaptation](#4-transmission-displayed_gear-coaches--dual-version-157--162-adaptation)
5. [Native SCS Input + Telemetry Plugin (`ets2_phone_plugin.dll`)](#5-native-scs-input--telemetry-plugin-ets2_phone_plugindll)
6. [Multi-Install Discovery & `controls.sii` Auto-Binding (`-homedir` + Steam Cloud)](#6-multi-install-discovery--controlssii-auto-binding--homedir--steam-cloud)
7. [Binary Protocol Specification (`0x4532` v4, `0x4533`, `0x4534`, `0x4535`, `0x4536`)](#7-binary-protocol-specification-0x4532-v4-0x4533-0x4534-0x4535-0x4536)
8. [Android Cockpit, `TRUCK | COACH`, Speed Units & Trackpad/Radio Overlays](#8-android-cockpit-truck--coach-speed-units--trackpadradio-overlays)
9. [Turnkey Distribution, CI/CD & Manual Build/Test Commands](#9-turnkey-distribution-cicd--manual-buildtest-commands)
10. [Troubleshooting Matrix & Diagnostics](#10-troubleshooting-matrix--diagnostics)

---

## 1. Executive Summary & V4 System Architecture

**ETS2 Phone Controller** transforms an Android smartphone into an ultra-responsive heavy-truck / motor-coach steering wheel, analog pedal set (Throttle, Brake, Clutch), 84-button switchboard + customizable Quick Dock, trackpad mouse controller, live map & stop-timetable display, and cab radio controller for *Euro Truck Simulator 2* (`v1.57.2.2s` through `v1.62+`).

Unlike V1 virtual-gamepad wrappers (ViGEmBus), the **V4 system embeds directly inside `eurotrucks2.exe`** via a single native C++20 SCS SDK plugin ([`ets2_phone_plugin.cpp`](../pc/src/ets2_phone_plugin.cpp)), requiring zero kernel drivers while exposing **90 independent input channels** (`6` float axes + `84` digital buttons) and zero-copy TCP/UDP telemetry framing.

```mermaid
flowchart TD
    subgraph Android_Phone["Android App (Jetpack Compose)"]
        IMU["3-Tier IMU (GameRotVec / RotVec / Gyro+Accel / Gravity)"]
        QM["QuaternionSteeringMath (Swing-Twist + Continuous Unwrap)"]
        SM["SteeringManager (1-Euro Filter, Posture Classifier, Bias Calib, Regrip Clutch)"]
        HE["CockpitHapticEngine (Priority Scheduler, 3-Tier Adaptive LRA + Usage Routing)"]
        AS["CockpitAudioSynthesizer (Pre-Allocated MODE_STATIC AudioTracks) + RadioStreamPlayer (Media3)"]
        UI["DCockpit / QuickDock / DTuning / DataOverlay / DUiNavOverlay / DRadioOverlay"]
        Net["UdpCockpitClient (Zero-Copy TCP/UDP Parser, 37B Uplink / 76B Downlink)"]

        IMU --> QM --> SM --> Net
        UI --> Net
        Net --> HE
        Net --> AS
        Net --> UI
    end

    subgraph Transport["Low-Latency Transport"]
        WIFI["Wi-Fi / Hotspot / USB RNDIS (UDP 5005 + Beacon 5006)"]
        TCP_FALL["Automatic Framed TCP Fallback (Port 5005, TCP_NODELAY)"]
        ADB["USB Wired Mode (adb reverse tcp:5005 tcp:5005)"]
    end

    subgraph ETS2_Plugin["Native ETS2 Plugin (ets2_phone_plugin.dll)"]
        VER["SCS game_version Detector (<=1.18 Classic 1.57 | >=1.20 Coaches 1.61+)"]
        NET_WORKER["networkWorker (90-ch Input + Reliable Non-Blocking TCP Write Loop)"]
        SCS_IN["scs_input_init (6 Analog Axes + 84 Digital Buttons)"]
        SCS_TEL["scs_telemetry_init (Speed, RPM, Gears, Map WorldXY, Coach Stops, Shock Peak)"]
        UI_INJ["Foreground-Gated Win32 SendInput (Trackpad + Classic/Modern Delivery Clicks)"]
        SII["-homedir / Documents Config (live_streams.sii + g_mph)"]

        VER --> SCS_TEL
        VER --> UI_INJ
        NET_WORKER --> SCS_IN
        NET_WORKER --> UI_INJ
        SCS_TEL --> NET_WORKER
        SII --> NET_WORKER
    end

    Net <==> Transport <==> NET_WORKER
```

### Core V4 Specifications
| Component | Specification |
|:---|:---|
| **Control Uplink** | `37 bytes` @ 100 Hz (`0x4532` v4: `6` analog axes + `128`-bit Lo/Hi button masks + XOR; backward-accepts `29 B` v3) |
| **Telemetry & Haptics Downlink** | `76 bytes` @ 40 Hz (`0x4532` v4: speed, RPM, `displayed_gear`, temps, G-force, world X/Z/heading, game clock, `cruiseSpeed10`/`speedLimit10`, `evFlags`/`motorPowerKw`/`rangeKm`, collision/suspension/surface rumble + XOR; backward-compatible with `70 B` & `66 B` v4 and `47 B` v3) |
| **UI Navigation / Delivery** | `5 bytes` (`0x4533`, foreground-gated `SendInput` adapted for `<=1.57` Classic & `1.58+` Modern UIs) |
| **Trackpad Mouse & Scroll** | `6 bytes` (`0x4535`, relative `dx`/`dy` + Left/Right click + scroll wheel) |
| **Cab Radio Sync** | `0x4534` (`11 B` header + UTF-8 `"name\tgenre\tcountry\turl"` + `1 B` XOR from `live_streams.sii`) |
| **Job / Bus Schedule & Caps** | `0x4536` (`11 B` header w/ `SCHEDULE_FLAG_*` + UTF-8 job/stop timetable + `1 B` XOR) |
| **Auto-Discovery** | `ETS2_COCKPIT_V3` UDP broadcast on port `5006` across active PC adapters |

---

## 2. 3D Posture-Invariant Quaternion Steering & Calibration Engine

To eliminate gimbal lock, pitch cross-talk, parking-lot drift, and budget-phone virtual-gyro runaway, [`SteeringManager.kt`](../android/app/src/main/java/com/ets2controller/sensor/SteeringManager.kt) and [`QuaternionSteeringMath.kt`](../android/app/src/main/java/com/ets2controller/sensor/QuaternionSteeringMath.kt) implement a 3-tier posture-invariant pipeline:

1. **3-Tier Hardware Sensor Selection:**
   - **Tier 1 (`GAME_ROTATION_VECTOR`):** Drift-free accel+gyro quaternion without magnetometer interference (cab speaker / magnetic phone mount immunity).
   - **Tier 2 (`ROTATION_VECTOR`):** Mag+accel+gyro 9-DOF fallback on devices lacking `GAME_ROTATION_VECTOR`.
   - **Tier 3 (Calibrated/Raw Gyro + Accel Complementary Filter / Gravity Fallback):** Integrates `gyroZ` with continuous stationary bias tracking + gravity pitch/roll correction; degrades gracefully to smoothed accelerometer/gravity tilt on gyroscope-less phones.
2. **Quaternion Relative Twist & Posture Classifier:**
   - Computes $q_{\text{rel}} = q_{\text{ref}}^{-1} \otimes q_{\text{curr}}$ and extracts wheel rotation directly via $\theta_{\text{twist}} = -2 \cdot \text{atan2}(q_{\text{rel},z}, q_{\text{rel},w})$, making roll invariant whether the phone is held **Upright**, **Angled (`45°`)**, or **Flat**.
   - Classifies live grip posture (`Flat`, `Tilted`, `Upright`) so optional gravity horizon centering only pulls when the phone is actually held semi-upright and quasi-static.
3. **Continuous Unwrapping (`unwrapContinuousAngle`):** Tracks full turns beyond $\pm 180^\circ$ smoothly up to `maxWheelRotationDeg / 2` (`±540°`) without snap-wrapping during tight yard reversing.
4. **Hold-Regrip Clutch & 1-Tap Zero (`CENTER`):** Holding the Regrip Clutch freezes the steering axis output while you reposition both hands in real life, updating `qRef` on release with **zero truck wheel jump**. Tapping `CENTER` resets `qRef` immediately with cancellable coroutine feedback (`ZEROED` -> `CENTER`).
5. **1-Euro Adaptive Filter + Speed Sensitivity:** [`OneEuroFilter.kt`](../android/app/src/main/java/com/ets2controller/sensor/OneEuroFilter.kt) damps highway micro-tremors while keeping snap turn-in responsive, scaled smoothly by `speedSensitivity` and `1.5°` deadband + non-linear curve.
6. **Stationary Gyro Bias Calibration (`DTuning`):** Optional multi-sample zero-motion bias capture stored persistently in `SettingsRepository`.

---

## 3. Situation-Aware Haptics (`CockpitHapticEngine`) & Static Synth Audio

### 3.1 3-Tier Hardware-Adaptive Haptics ([`CockpitHapticEngine.kt`](../android/app/src/main/java/com/ets2controller/haptics/CockpitHapticEngine.kt))
- **OS & Motor Adaptation (3 Tiers):**
  - **Tier 1 (API 31+ LRA Composition):** Uses `VibrationEffect.startComposition()` primitives (`PRIMITIVE_CLICK`, `PRIMITIVE_TICK`, `PRIMITIVE_THUD`, `PRIMITIVE_LOW_TICK`) when the vibrator reports primitive support.
  - **Tier 2 (`hasAmplitudeControl()`):** Scales calibrated amplitude waveforms (`createWaveform(timings, amplitudes, -1)` / `createOneShot`) for variable-amplitude ERM/LRA motors.
  - **Tier 3 (Fixed-Amplitude Pulse-Width Fallback):** On devices with `supportedPrimitives = []` and `!hasAmplitudeControl()` (e.g., Xiaomi `2406ERN9CI`), bypasses slow generic `createPredefined` ticks (`~150 ms`) and renders short pulse-width waveforms (`14–45 ms`) so controls stay crisp and distinct.
- **Vibration Attribute Routing (`USAGE_MEDIA` & `USAGE_HARDWARE_FEEDBACK`):** Routes driving/FFB/EV cues to `VibrationAttributes.USAGE_MEDIA` and cockpit button/switch cues to `USAGE_HARDWARE_FEEDBACK` (`USAGE_TOUCH` only when `hapticFollowSystemTouch == true`), preventing HyperOS/Android `TOUCH = OFF` system settings from muting cockpit haptics (`ignored_for_settings`).
- **Priority Scheduler, EV Cues & Cooldowns:** `HapticCue` defines discrete priority tiers (`0..3`) and per-cue cooldowns (`UI_TICK`, `SWITCH_CLICK`, `STEER_NOTCH`, `STEER_CENTER`, `PEDAL_*`, `TRACKPAD_*`, `BLINKER_RELAY`, `ROAD_SURFACE`, `SUSPENSION_THUD`, `COACH_JERK`, `GEAR_SHIFT`, `PARK_BRAKE_SNAP`, `TRAILER_LATCH`, `BUS_STOP_ARRIVAL`, `EV_MOTOR_READY`, `EV_REGEN_ENGAGE`, `EV_TORQUE_SURGE`, `EV_SMOOTH_STOP`, `LOW_BATTERY_WARN`, `OVERSPEED_WARN`, `LOW_AIR_WARN`, `REDLINE_PULSE`, `COLLISION_IMPACT`). In EV mode, diesel `REDLINE_PULSE` is suppressed and gear clicks soften for single-speed EV drivetrains (`<=2` forward gears).
- **Acoustic Sensor Decoupling:** `isRecentlyVibrating(windowMs = 75L)` drives `steeringManager.isHapticVibrating` to freeze inertial drift-bleed updates during active vibration bursts so motor buzz never corrupts steering calibration.

### 3.2 Pre-Allocated `AudioTrack` Synth & ExoPlayer Radio
- **[`CockpitAudioSynthesizer.kt`](../android/app/src/main/java/com/ets2controller/audio/CockpitAudioSynthesizer.kt):** Lazily caches one pre-allocated `AudioTrack(MODE_STATIC)` instance per synthesized PCM buffer (`relayTick`, `relayTock`, `airBrakeHiss`, `shifterThunk`, `evReadyChime` `E5->A5`, `cruiseOn`/`cruiseOff`, `overspeedPing`, `warningChirp`, `shiftPip`, `airHorn`) and replays via `stop()` → `reloadStaticData()` → `play()` with zero blocking `Thread.sleep` calls and proper `release()` on Activity destroy. When `isEv` is active, `playShifterThunk()` is skipped while `playEvReadyChime()` signals motor-ready ignition.
- **[`RadioStreamPlayer.kt`](../android/app/src/main/java/com/ets2controller/audio/RadioStreamPlayer.kt):** Resolves `.pls` / `.m3u` / `.m3u8` playlists safely (with `HttpURLConnection.disconnect()` cleanup) into Jetpack Media3 ExoPlayer, honoring lifecycle release guards in `notifyUi()`.

### 3.3 Eyes-Free Driving Confidence & Zero-Recomposition Engine
- **Zero-Recomposition Steering & Pedal Loop:** [`DCockpit.kt`](../android/app/src/main/java/com/ets2controller/ui/DCockpit.kt) and [`DComponents.kt`](../android/app/src/main/java/com/ets2controller/ui/DComponents.kt) keep `SteeringManager` outputs `@Volatile` (`100 Hz` / `10,000 us` sampling, zero background Compose Snapshot churn) and poll `rawAngleProvider` / `steerNormProvider` frame-synced inside `DWheelCenter` (with proportional `-135°..+135°` lock arc and a Regrip hold progress ring shown only during active hold, while reserving the open `270°` corner hold badge strictly for `guarded` hold buttons). `DIcon` caches parsed vector `Path`s globally, `DRpmBar`/`DEvPowerBar` share `rememberPeakHold`, and `DPedal` tracks touch at `0 ms` latency.
- **All-Posture `ACCEL ONLY (NO GYRO)` Steering & Async Haptics:** [`QuaternionSteeringMath.kt`](../android/app/src/main/java/com/ets2controller/sensor/QuaternionSteeringMath.kt) (`computeAccelOnlySteeringDeg`) seamlessly supports flat handlebar tilt and upright wheel rotation without flat-desk deadlocks. [`CockpitHapticEngine.kt`](../android/app/src/main/java/com/ets2controller/haptics/CockpitHapticEngine.kt) offloads Vibrator IPC onto a dedicated executor, bypasses cooldowns for `playTestCue(...)`, and continuously scales Tier-3 pulse widths (`scalePulseMs`) with `Haptic strength`.
- **Hardware Volume Keys & Ergonomic Mirroring:** Optional `volumeKeyMode` (`OFF | ZERO_REGRIP | RETARDER`) lets players tap/hold Volume Down to Zero/Regrip or Volume Up to toggle Cruise/Retarder without looking down; `leftHanded` swaps pedal & utility columns while keeping Left/Right blinkers anchored on matching physical sides; `driveFocusLock` guards secondary menus above `15 km/h`; telemetry runs at `50 Hz` (`20 ms`) with `LockSupport.unpark` urgent uplink wakeups.

---

## 4. Transmission (`displayed_gear`), Coaches & Dual-Version (`1.57` / `1.62+`) Adaptation

- **Coasting Fix (`displayed_gear`):** [`ets2_phone_plugin.cpp`](../pc/src/ets2_phone_plugin.cpp) reads `SCS_TELEMETRY_TRUCK_CHANNEL_displayed_gear` and `SCS_TELEMETRY_CONFIG_controls` (`"shifter.type"`) so automatic gearboxes display `D1..D12` / `C1..C2` / `R` continuously when coasting.
- **ETS2 `v1.57.2.2s` vs `v1.58–v1.62+` Detection:**
  - `scs_telemetry_init` inspects `v100->common.game_version`:
    - `<= SCS_TELEMETRY_EUT2_GAME_VERSION_1_18` (`v1.57.2.2s`): sets `g_classicUi = true`, `g_coachSupported = false`. Skips registering `"bus.stages.count"`, `"bus.stages.current"`, `"passenger.satisfaction"`, and ignores `bus_job` config events so `game.log.txt` stays completely warning-free on `1.57.2.2s`. Adapts `UI_CMD_DELIVERY_OPT_1..3` / `CONFIRM` clicks to centered pre-1.58 prompt coordinates + `Enter` (`0x1C`) confirm fallback.
    - `>= SCS_TELEMETRY_EUT2_GAME_VERSION_1_20` (`v1.61–v1.62+` Coaches): enables full Coach bus-stop/passenger channels, schedule parsing, coach drive button (`UI_CMD_COACH_DRIVE`), and modern `1.58+` UI delivery click coordinates.
  - Propagates capability flags (`SCHEDULE_FLAG_CAPS_KNOWN`, `COACH_SUPPORTED`, `CLASSIC_UI`) inside `TripScheduleHeader::flags` so Android automatically forces `TRUCK` freight mode on `1.57.2.2s` and displays the `ETS2 <=1.57` badge in [DataScreens.kt](../android/app/src/main/java/com/ets2controller/ui/DataScreens.kt) and [RadioAndNavOverlays.kt](../android/app/src/main/java/com/ets2controller/ui/RadioAndNavOverlays.kt).

---

## 5. Native SCS Input + Telemetry Plugin (`ets2_phone_plugin.dll`)

- **90 Registered SCS Channels:** `6` float axes (`steering`, `throttle`, `brake`, `clutch`, `look_x`, `look_y`) + `84` boolean channels (`0..63` in `buttonMask`, `64..83` in `buttonMaskHi` — covering Coach doors `64`, park cam `65`, infotainment `66`, quick park `82`, route HUD `83`, etc.).
- **Dual-Stack Networking (`networkWorker`):**
  - Binds UDP `0.0.0.0:5005` AND TCP `0.0.0.0:5005` (`TCP_NODELAY`), with UDP beacon broadcasts (`ETS2_COCKPIT_V3`) on port `5006` every `1 s`.
  - Uses a bounded non-blocking TCP write loop (`select` writable check on `WSAEWOULDBLOCK` / partial sends) so rapid 16-row `0x4534` radio bursts or `0x4536` schedule packets never fracture across the stream.
  - Enforces a **350 ms deadman failsafe** (`zeroAllControls()`) if phone heartbeats cease.
- **`-homedir` Profile & Radio Discovery:** `collectEts2UserDataRoots()` parses `GetCommandLineW()` for `-homedir <dir>` / `-homedir=<dir>` before falling back to `USERPROFILE\OneDrive\Documents`, `USERPROFILE\Documents`, and `OneDrive\Documents` when reading `live_streams.sii` and `config.cfg` (`uset g_mph`).

---

## 6. Multi-Install Discovery & `controls.sii` Auto-Binding (`-homedir` + Steam Cloud)

- **[`pc/scripts/find_ets2.ps1`](../pc/scripts/find_ets2.ps1):** Supports `-All` and `-WithVersions` to locate every `eurotrucks2.exe` side-by-side (`1.57.2.2s` + `1.62+`) across multi-line `pc\ets2_path.txt`, Steam registry + `libraryfolders.vdf`, Uninstall registry, and `Euro Truck Simulator 2*` / `ETS2*` folders on all fixed drives.
- **[`start.bat`](../start.bat):** Syncs `ets2_phone_plugin.dll` to **every** detected ETS2 `plugins\` folder automatically, adds firewall rules for **every** `eurotrucks2.exe` in `[F]`, appends new installs in `[P]`, and presents an install selector when launching with `2+` ETS2 versions installed.
- **[`pc/scripts/auto_bind_ets2.ps1`](../pc/scripts/auto_bind_ets2.ps1):** Discovers `controls.sii` across `Documents`, `OneDrive`, **Steam Cloud** (`userdata\*\227300\remote`), AND Windows `.lnk` shortcuts containing `-homedir`. Assigns `ets2_phone_cockpit` to `joy`/`joy2`, writes clean `1.0` axis constants, binds `84` channels including radio (`60..63`) & coach (`64..83`), and verifies `joy\d*\.steering` in `-CheckOnly`.

---

## 7. Binary Protocol Specification (`0x4532` v4, `0x4533`, `0x4534`, `0x4535`, `0x4536`)

Defined identically in [`pc/src/protocol.h`](../pc/src/protocol.h) and [`UdpCockpitClient.kt`](../android/app/src/main/java/com/ets2controller/network/UdpCockpitClient.kt) (`#pragma pack(push, 1)` + `static_assert`). Android decodes TCP frames directly in-place (`offset` parameter, zero `copyOfRange` allocation).

### 7.1 `PhoneControlPacket` (`0x4532`, v4, `37 bytes`, Phone → PC @ 100 Hz)
| Offset | Field | Type | Description |
|:---|:---|:---|:---|
| `0..1` | `magic` | `uint16_t` | `0x4532` (`"E2"`) |
| `2` | `version` | `uint8_t` | `4` (plugin also accepts `29 B` v3) |
| `3` | `flags` | `uint8_t` | `bit 0`: Coach Smooth Mode, `bit 1`: Look Autocenter, `bit 2`: Ping |
| `4..5` | `sequenceId` | `uint16_t` | Rolling sequence counter |
| `6..7` | `clientTimestampMs` | `uint16_t` | Echoed by PC for RTT ping |
| `8..15` | `buttonMask` | `uint64_t` | Digital buttons `0..63` |
| `16..23` | `buttonMaskHi` | `uint64_t` | Digital buttons `64..127` (`64..83` active) |
| `24..25` | `steering` | `int16_t` | `-32767 .. +32767` |
| `26..27` | `throttle` | `uint16_t` | `0 .. 65535` |
| `28..29` | `brake` | `uint16_t` | `0 .. 65535` |
| `30..31` | `clutch` | `uint16_t` | `0 .. 65535` |
| `32..33` | `lookX` | `int16_t` | `-32767 .. +32767` |
| `34..35` | `lookY` | `int16_t` | `-32767 .. +32767` |
| `36` | `checksum` | `uint8_t` | XOR of bytes `0..35` |

### 7.2 `TruckTelemetryPacket` (`0x4532`, v4, `76 bytes`, PC → Phone @ 40 Hz)
| Offset | Field | Type | Description |
|:---|:---|:---|:---|
| `0..1` | `magic` | `uint16_t` | `0x4532` |
| `2` | `version` | `uint8_t` | `4` (`70 B`, `66 B` v4 & `47 B` v3 also accepted) |
| `3` | `safetyFlags` | `uint8_t` | Trailer (`b0`), blind spots (`b1..2`), collision (`b3`), LKA (`b4`), auto-shifter (`b5`), park lights (`b6`), ETS2 `g_mph` (`b7`) |
| `4..19` | Primary Floats | `float[4]` | `speedKmh`, `engineRpm`, `maxRpm`, `airPressureBar` |
| `20..28` | Gears & Levels | `int8/uint8` | `gear`, `forwardGears`, `fuelPercent`, `adbluePercent` (`255`=none/EV), `speedLimitKmh`, `cruiseSpeedKmh`, `truckDamagePct`, `retarderLevel`, `accDistanceLevel` |
| `29..32` | G-Force & Rumble | `int8[2], uint8[2]` | `lateralG100`, `longitudinalG100`, `rumbleLarge` (`collisionShockPeak`/`susp`/`g`), `rumbleSmall` (`surface`/EV inverter load/`rpm`) |
| `33..45` | Dash, Nav & Temps | Mixed | `dashboardFlags` (`uint16`), `routeDistanceKm`, `routeTimeMin`, `echoTimestampMs`, `oilTempC`, `waterTempC`, `batteryVolts10` |
| `46..57` | World Placement | `float[3]` | `worldX`, `worldZ`, `headingDeg` (`[0..360)`) |
| `58..64` | Clock & Coach | `uint32, uint8[3]` | `gameTimeMin`, `passengerSatisfactionPct` (`255`=off), `busStageCurrent`, `busStageCount` |
| `65..68` | Exact 0.1 Units | `uint16[2]` | `cruiseSpeed10` (`km/h * 10`), `speedLimit10` (`km/h * 10`) |
| `69` | `evFlags` | `uint8_t` | `EV_FLAG_POWERTRAIN_BEV` (`b0`), `EV_FLAG_POWERTRAIN_CONF` (`b1`), `EV_FLAG_REGEN_ACTIVE` (`b2`), `EV_FLAG_NO_ADBLUE` (`b3`), `EV_FLAG_MOTOR_READY` (`b4`), `EV_FLAG_FUEL_LOW_SCS` (`b5`) |
| `70..71` | `motorPowerKw` | `int16_t` | Signed motor power (`-320..+540 kW`; negative = regen) |
| `72..73` | `rangeKm` | `uint16_t` | SCS `truck.fuel.range` clamped `0..65535 km` |
| `74` | `reservedEv` | `uint8_t` | Reserved (`0`) |
| `75` | `checksum` | `uint8_t` | XOR of bytes `0..74` |

### 7.3 Auxiliary Framed Packets (`0x4533`–`0x4536`)
- **`UiCommandPacket` (`0x4533`, 5 B):** `[magic:2][cmd:1][arg:1][xor:1]`.
- **`RadioRowHeader` (`0x4534`, 11 B + payload + XOR):** `[magic:2][index:2][totalCount:2][flags:1][bitrate:2][payloadLen:2]` + `"name\tgenre\tcountry\turl"`.
- **`MouseCommandPacket` (`0x4535`, 6 B):** `[magic:2][dx:1][dy:1][actions:1][xor:1]` (`Left/Right click`, `Wheel Up/Down`).
- **`TripScheduleHeader` (`0x4536`, 11 B + payload + XOR):** `[magic:2][mode:1][stopCount:1][currentStop:1][flags:2][totalPassengers:2][payloadLen:2]` where `flags` encodes `SCHEDULE_FLAG_CAPS_KNOWN` (`b0`), `COACH_SUPPORTED` (`b1`), `CLASSIC_UI` (`b2`), and `SCHEDULE_FLAG_EV_POWERTRAIN` (`b3`).

---

## 8. Android Cockpit, `TRUCK | COACH`, `AUTO | DIESEL | ELECTRIC` & Overlays

- **4-Signal EV Detector & Orthogonal Powertrains:** [`ets2_phone_plugin.cpp`](../pc/src/ets2_phone_plugin.cpp) combines truck config tokens (`e-tech`, `etech`, `electric`, `bev`, `eactros`, `etgx`, `lion's coach e`, `ecitaro`, etc.), `adblue.capacity == 0`, and zero-oil-pressure active motor at `0 RPM` standstill. On Android, `resolveIsElectricVehicle()` combines `PowertrainMode` (`AUTO | DIESEL | ELECTRIC`) with live telemetry/schedule EV flags so both **Electric Trucks** and **Electric Buses/Coaches** get `PWR / REGEN` (`DEvPowerBar`), `HV BATT %`, estimated `RANGE`, `One-Pedal` / `Regen +/-` labels (`controlDisplayLabel`), and friction brake-heat attenuation during regen.
- **Orientation Lock ([`MainActivity.kt`](../android/app/src/main/java/com/ets2controller/MainActivity.kt), [`DTuning.kt`](../android/app/src/main/java/com/ets2controller/ui/DTuning.kt)):** Prevents unintended landscape flips (`Lock L`, `Lock R`, `Sensor`).
- **`AUTO | KM/H | MPH` Speed Units ([`SpeedUnitHelper.kt`](../android/app/src/main/java/com/ets2controller/ui/SpeedUnitHelper.kt)):** Automatically resolves UK/imperial areas + exact `0.1 km/h` limits cleanly (`30`/`40`/`50`/`60`/`70` MPH signs), or lets the driver cycle units with a tap on the speed readout or Data header.
- **Strictly Separated `TRUCK` & `COACH` Overlays ([`RadioAndNavOverlays.kt`](../android/app/src/main/java/com/ets2controller/ui/RadioAndNavOverlays.kt), [`DataScreens.kt`](../android/app/src/main/java/com/ets2controller/ui/DataScreens.kt)):** Switches seamlessly between Truck Freight (Trailer Delivery Picker + Couple + Quick Park + Axles) and Coach Operations (Bus Stop Drive + Doors + Infotainment + Multi-Stop Timetable), plus live world trail map, synthetic brake thermal model (`250 ms` fixed step via `LaunchedEffect(Unit)`), and Editable 8-slot Quick Dock (`quickDockBits` / `coachQuickDockBits`).

---

## 9. Turnkey Distribution, CI/CD & Manual Build/Test Commands

- **GitHub Actions ([`.github/workflows/release.yml`](../.github/workflows/release.yml)):** Compiles `ets2_phone_plugin.dll` (MSVC `/MT` static CRT + `dumpbin /exports` check), runs `testDebugUnitTest assembleDebug`, and publishes `ets2_phone_plugin.dll`, `ets2-phone-controller.apk`, and `ETS2-Phone-Controller-Portable.zip`.
- **Manual PC Plugin Build (MinGW `g++` static):**
  ```powershell
  g++ -O2 -Wall -Wextra -DNDEBUG -std=c++20 -shared -static -static-libgcc -static-libstdc++ `
      -I"pc/src" -I"pc/include/scssdk" "pc/src/ets2_phone_plugin.cpp" `
      -o "pc/build/ets2_phone_plugin.dll" -lws2_32 -liphlpapi -luser32
  ```
- **Manual Android Build & Test Suite:**
  ```powershell
  cd android
  .\gradlew.bat testDebugUnitTest connectedDebugAndroidTest installDebug --no-daemon
  ```

---

## 10. Troubleshooting Matrix & Diagnostics

| Symptom | Cause | Fix |
|:---|:---|:---|
| **`Missing device sdk.ets2_phone_cockpit`** | DLL missing from active ETS2 `plugins\`, or SDK consent not clicked | Run `start.bat` (auto-syncs DLL to every detected ETS2 install), launch ETS2, click **OK** on *"Request to use advanced SDK features"*, exit ETS2, then run `[A]` in `start.bat`. |
| **`COACH` disabled / `ETS2 <=1.57` shown** | Connected to ETS2 `v1.57.2.2s` (or older `<=1.60` build without SCS Coach channels) | Expected behavior: truck freight controls and `1.57` classic UI delivery prompts are active automatically. |
| **Dual ETS2 install mixes profiles/radio** | Both `1.57` and `1.62+` sharing default `Documents\Euro Truck Simulator 2` | Add `-homedir "D:\ETS2_157_Home"` to your `1.57` Windows shortcut target; plugin + `auto_bind_ets2.ps1` read `-homedir` automatically. |
| **Phone stuck on `NO PC`** | Public Wi-Fi firewall, VPN adapter, or AP isolation | Run `[F]` in `start.bat`, enter non-VPN LAN IP manually (uses TCP `5005` fallback), or use **`USB 127.0.0.1`** / Phone Hotspot. |
| **Steering drifts after holding phone strangely** | Grip posture changed drastically mid-drive without zeroing | Hold **Clutch Regrip** while adjusting hands or tap **CENTER**; run **Stationary Bias Calibration** in **Tuning** if using virtual-gyro phones. |
