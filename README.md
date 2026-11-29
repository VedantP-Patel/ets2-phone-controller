# 🚛 ETS2 Phone Controller

Turn your Android smartphone into a **precision 3D steering wheel, analog pedal set, button box, live telemetry/map/schedule dashboard, trackpad, and cab radio controller** for *Euro Truck Simulator 2* (`v1.57.2.2s` through `v1.62+` Coaches) — powered by a **native C++20 SCS Input + Telemetry SDK plugin** (`ets2_phone_plugin.dll`), low-latency UDP + TCP fallback (`0x4532`–`0x4536`), posture-invariant quaternion steering, and situation-aware haptics.

> 📖 **Technical Reference:** See [docs/COMPLETE_SYSTEM_DOCUMENTATION.md](docs/COMPLETE_SYSTEM_DOCUMENTATION.md) for 3D quaternion swing-twist kinematics, `CockpitHapticEngine`, `v1.57.2.2s` + `v1.62+` side-by-side support, UDP/TCP protocol specs (`v4`), and `controls.sii` bindings.

---

## ⚡ Plug-and-Play Setup (No Compilers or Android Studio Required!)

### Option A: Download Ready-to-Use Portable Release (Recommended)
1. Download **`ETS2-Phone-Controller-Portable.zip`** from the [Latest GitHub Release](https://github.com/VedantP-Patel/ets2-phone-controller/releases/latest) and extract it anywhere on Windows. *(Or clone this repo—`start.bat` automatically builds locally if MSVC/MinGW exists, or downloads the prebuilt DLL & APK.)*
2. Double-click **`start.bat`**. It automatically detects **every** installed ETS2 version (e.g. both `v1.57.2.2s` and `v1.62+` side-by-side) and syncs `ets2_phone_plugin.dll` to every `plugins\` folder.
3. If an ETS2 folder wasn't detected automatically, press **`[P]`** to add its path (appends cleanly to `pc\ets2_path.txt` for dual-install setups).
4. Press **`[F]`** once to allow UDP `5005/5006`, TCP `5005/8099`, and every detected `eurotrucks2.exe` through Windows Firewall (required for Wi-Fi / Phone Hotspot / USB Tethering).

### Install the App on Your Phone
In `start.bat`, press **`[B]`**:
- **Phone connected via USB Debugging (ADB):** Automatically builds/downloads and installs the APK.
- **No USB cable / No ADB / No Android Studio:** `start.bat` launches a local **Wi-Fi APK Installer (`http://<PC-IP>:8099`)** — open that address in Chrome on your phone (same Wi-Fi or Hotspot) and tap **Download APK**.

### Bind Controls & Drive
1. If you haven't created a driver profile in ETS2 yet, launch ETS2 once, open/create your profile, click **OK** when ETS2 asks **"Request to use advanced SDK features"**, and exit ETS2.
2. With ETS2 closed, press **`[A]`** in `start.bat` to auto-bind all **6 analog axes + 84 cockpit buttons (`90` inputs)** into your profiles (scans `Documents`, `OneDrive`, **Steam Cloud**, and desktop/Start-Menu **`-homedir` shortcuts**).
3. Press **`Enter`** in `start.bat` to launch ETS2 (or pick `#1` / `#2` when multiple ETS2 versions are installed). Load your truck/coach, hold your phone naturally, and tap **CENTER** (or hold clutch regrip) to zero steering.

---

## ✨ Key Features & Version Compatibility

- **ETS2 `v1.57.2.2s` & `v1.62+` Side-by-Side Compatible:** Detects SCS telemetry `game_version` automatically (`<= 1.18` Classic UI vs `1.20+` Coaches), guards `bus.*` channels on `<= 1.57`, switches to Truck Freight (`ETS2 <=1.57` badge), and adapts delivery click coordinates automatically.
- **Electric Trucks & Electric Buses (`AUTO | DIESEL | ELECTRIC`):** Native 4-signal EV detection (official *Renault E-Tech T*, *Scania S BEV*, *DAF XF Electric*, *IVECO S-eWay*, electric buses/coaches, and mods) with zero diesel-RPM idle vibration, live `PWR / REGEN` (`kW`) power bar, `HV BATT %`, estimated `RANGE`, regenerative braking labels (`One-Pedal`, `Regen +/-`, `Auto Regen`), and single-speed `D`/`E1..E12` EV gear readout.
- **3D Posture-Invariant Steering:** 3-tier hardware fusion (`TYPE_GAME_ROTATION_VECTOR` → `TYPE_ROTATION_VECTOR` → Gyro+Accel complementary filter + All-Posture Accel-Only Flat/Angled/Upright fallback) using Quaternion Swing-Twist (`atan2(z, w)`) at zero-batching `100 Hz` (`10,000 us`) so driving flat on a desk, angled `45°` in hand, or upright works on both gyro and gyro-less phones without gimbal lock or horizon drift. Includes **1-Tap ZERO (`CENTER`)**, **Hold-Regrip Clutch**, **Continuous Unwrapping** (`±540°`+), **Stationary Gyro Bias Calibration**, configurable **Caster Self-Center**, and optional **Volume Key Shortcuts** (`Zero / Regrip`, `Retarder +/-`).
- **Eyes-Free Cockpit Confidence & 3-Tier Adaptive Haptics (`CockpitHapticEngine`):** Adapts automatically between API 31+ LRA primitives (`Tier 1`), scaled amplitude waveforms (`Tier 2`), and crisp pulse-width waveforms on fixed-amplitude motors (`Tier 3`). Separates FFB/EV cues (`USAGE_MEDIA`) and cockpit controls (`USAGE_HARDWARE_FEEDBACK`), pulses blinker relay ticks continuously on flash cadence, adds tactile pedal zones + peripheral corner edge glows + `Drive Focus Lock` + `Range vs Route` warnings, and freezes gyro bias during vibration bursts.
- **`TRUCK | COACH` Separation & `AUTO | KM/H | MPH` Units:** Strict freight vs coach ops views (both supporting Diesel & Electric powertrains) in Menu & Data screens, exact `0.1 km/h` speed-limit/cruise precision synced with ETS2's `g_mph` profile setting and UK-area road detection.
- **Zero-Lag Cockpit Audio & Media3 Radio:** Pre-allocated `AudioTrack.MODE_STATIC` sound synth (relay tick-tock, air hiss, diesel shifter thunk, EV `E5->A5` power chime, Cruise lock/unlock tones, Overspeed ping, Low-Air/Battery chirp, Manual shift pip) + ETS2 `live_streams.sii` / Phone ExoPlayer (`Media3`) streaming (`0x4534`).

---

## 🔌 Connecting Your Phone (`NO PC` Troubleshooting)

1. **Same Wi-Fi or Mobile Hotspot (Easiest):** Connect PC and phone to the same router or turn on your phone's Wi-Fi Hotspot / USB Tethering (`RNDIS`). The app auto-discovers the PC on UDP port `5006`.
2. **Manual IP (Strict Routers / Firewalls):** Tap the top-left `NO PC` bar in the phone app and enter the green **Wi-Fi / Ethernet IP** shown in `start.bat`. If UDP is blocked by your router, the app automatically falls back to **TCP port `5005`**.
3. **USB Wired (`127.0.0.1`, Zero Wi-Fi Needed):** Connect with USB Debugging enabled, run `start.bat` (or [pc/scripts/start_usb_mode.bat](pc/scripts/start_usb_mode.bat)), and tap **`USB 127.0.0.1`** in the Connection dialog.

### Common First-Time Pitfalls & Fixes
| Symptom | Fix |
|:---|:---|
| **"Missing device `sdk.ets2_phone_cockpit`" in ETS2** | Make sure `ets2_phone_plugin.dll` is in `<ETS2>\bin\win_x64\plugins\` (run `start.bat` to auto-sync all installs), launch ETS2, click **OK** on **"Request to use advanced SDK features"**, exit ETS2, then run **`[A]`** in `start.bat`. Press **`[L]`** in `start.bat` to inspect `game.log.txt`. |
| **Dual ETS2 (`1.57` + `1.62+`) sharing/missing profiles** | Use separate `-homedir "<dir>"` shortcuts on Windows; the C++ plugin and `auto_bind_ets2.ps1` automatically read `-homedir` roots for `controls.sii`, `config.cfg` (`g_mph`), and `live_streams.sii`. |
| **Phone stays on `NO PC`** | Press **`[F]`** in `start.bat` (opens Public + Private Firewall rules for all detected EXEs), disable PC VPNs temporarily, verify ETS2 is running (`scs_input_init` active), or try Mobile Hotspot / **`USB 127.0.0.1`**. |
| **Steam Cloud profile didn't update** | Make sure ETS2 is **completely closed** before pressing **`[A]`** so Steam/ETS2 doesn't overwrite `controls.sii`. |

---

## 🛠️ Building from Source (Developers)

- **PC Native Plugin (MinGW `g++` static build):**
  ```powershell
  g++ -O2 -Wall -Wextra -DNDEBUG -std=c++20 -shared -static -static-libgcc -static-libstdc++ `
      -I"pc/src" -I"pc/include/scssdk" "pc/src/ets2_phone_plugin.cpp" `
      -o "pc/build/ets2_phone_plugin.dll" -lws2_32 -liphlpapi -luser32
  ```
- **PC Native Plugin (`CMake` / MSVC Static CRT):**
  ```powershell
  cmake -B pc/build-cmake -S pc
  cmake --build pc/build-cmake --config Release
  ```
- **Android Unit Tests & APK Build:**
  ```powershell
  cd android
  .\gradlew.bat testDebugUnitTest assembleDebug
  ```
