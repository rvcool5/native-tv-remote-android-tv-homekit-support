# NativeTV Remote — Remote for Apple Devices Users

A standalone Android TV app in Kotlin (Android 8.0 / API 26+) that runs a persistent foreground service implementing Apple's **HomeKit Accessory Protocol (HAP) Television** service (`Category 31`, `aid=1`) using **HAP-Java (`io.github.hap-java:hap:2.0.7`)** and **JmDNS**.

Control your Android TV / Google TV directly from the **Apple Home app**, **iOS Control Center Remote**, and **Siri** — no Homebridge, Raspberry Pi, or external server required.

---

## Features & Compatibility

- **Native Apple HomeKit Television accessory (`ci=31`, `aid=1`)** using the TV's real device name (`Settings.Global.DEVICE_NAME`), with linked `TelevisionSpeaker` (`VolumeControlType = RELATIVE` for iPhone hardware volume buttons), `PowerModeSelection` (**View TV Settings**), and sequential `InputSource` entries (`Home`, installed TV apps **YouTube**, **Netflix**, **Prime Video**, **JioHotstar**, **Apple TV**, **Sony LIV**, **Zee5**, **TV Settings**, **Network & Wi-Fi**, `HDMI 1`–`HDMI 4`, and **Kill All Apps & Free Memory** with visible on-screen RAM Toast)
- **Persistent foreground service (`START_STICKY`)** with native Android `NsdManager` (`mdnsd`, `_hap._tcp`) discovery, `WifiManager.MulticastLock`, `WifiManager.WifiLock (WIFI_MODE_FULL_LOW_LATENCY on API 29+)`, `PowerManager.PARTIAL_WAKE_LOCK`, `ConnectivityManager.NetworkCallback` IP-change recovery, Netty bound to `0.0.0.0:9123` with concurrent sockets (`SO_KEEPALIVE` + `TCP_NODELAY` + 300s idle timeout), and a one-click **Disable Battery Optimization** prompt
- **Auto-start on boot** (`BOOT_COMPLETED`, `QUICKBOOT_POWERON`, `MY_PACKAGE_REPLACED`)
- **Single-screen 1080p Android TV UI** (no scrolling, no black bars) with scannable `X-HM://` HomeKit QR code, persistent 8-digit pairing code, customizable Sony Bravia `X-Auth-PSK` input (default `1234`, applied immediately), high-contrast color-coded **LAST EVENT** card, D-pad controls, and built-in **GitHub Releases auto-updater**
- **Dual build flavors:** pure **Sony Bravia** (no Accessibility permission) and **Universal** (auto-detects Sony IP Control, otherwise uses `AudioManager` + `AccessibilityService`)
- **Tested hardware:** Sony Bravia X8200E (Android 9 / Pie)

| Feature | Sony Bravia IP Control (`sony` mode) | Universal Android TV / Google TV (`universal` fallback) |
| :--- | :--- | :--- |
| **Arrow Keys (Up/Down/Left/Right)** | ✅ `/sony/IRCC` SOAP XML | ✅ Accessibility focus movement (`focusSearch` + `ACTION_FOCUS`) |
| **Select / OK** | ✅ IRCC `Confirm` | ✅ Accessibility `ACTION_CLICK` |
| **Back** | ✅ IRCC `Return` | ✅ `GLOBAL_ACTION_BACK` |
| **Information (Info)** | ✅ IRCC `Display` | ⚪ Not exposed by Android Accessibility |
| **Home** | ✅ IRCC `Home` | ✅ `GLOBAL_ACTION_HOME` |
| **Play / Pause (`RemoteKey 11`)** | ✅ TV-reported `PlayPause`/`Pause`/`Play` IRCC + `AudioManager` media-key fallback | ✅ `AudioManager.dispatchMediaKeyEvent(KEYCODE_MEDIA_PLAY_PAUSE)` |
| **Volume Up / Down / Slider** | ✅ `/sony/audio` `setAudioVolume` (with IRCC fallback) | ✅ `AudioManager` (`STREAM_MUSIC`) |
| **Mute / Unmute** | ✅ `/sony/audio` `setAudioMute` (with IRCC fallback) | ✅ `AudioManager` (`ADJUST_MUTE` / `ADJUST_UNMUTE`) |
| **Power Off / Sleep** | ✅ `/sony/system` `setPowerStatus` (with IRCC `PowerOff` fallback) | ⚠️ Sleep via `GLOBAL_ACTION_LOCK_SCREEN` (Android 9+ / API 28+) |
| **Power On** | ✅ `/sony/system` `setPowerStatus` *(requires TV Remote Start enabled)* | ⚪ Requires HDMI-CEC or manufacturer IP Control |
| **HDMI 1–4 Input Switching** | ✅ `/sony/avContent` `setPlayContent` (`extInput:hdmi?port=1..4`) | ⚪ Home input only |
| **Accessibility Permission Required** | ❌ No | ✅ Yes (for D-pad, Select, Back, Home, Sleep) |

---

## Which APK Should I Download?

Both APKs are published on the [**Releases**](https://github.com/rvcool5/native-tv-remote-android-tv-homekit-support/releases/tag/v1.0.3) page:

| Comparison | `NativeTVRemote-sony-v1.0.3.apk` | `NativeTVRemote-universal-v1.0.3.apk` |
| :--- | :--- | :--- |
| **Gradle Flavor** | `sony` | `universal` |
| **Best For** | Sony Bravia Android TVs only | Any Android TV / Google TV (Nvidia Shield, Chromecast, TCL, Hisense, Philips, Mi Box, Sony) |
| **Sony Auto-Detection** | Always uses Sony Bravia IP Control | Probes `http://127.0.0.1/sony/system` on startup; uses Sony IRCC if available, else Universal mode |
| **`AccessibilityService` in Manifest** | **None** (not compiled or declared) | Included (`TvRemoteAccessibilityService`) |
| **Play/Pause Fallback** | `AudioManager.dispatchMediaKeyEvent` if IRCC fails | `AudioManager.dispatchMediaKeyEvent` (primary) |
| **HDMI 1–4 Switching** | Yes (`/sony/avContent`) | Yes when Sony API is detected; Home only in Universal mode |
| **UI Extra Button** | Hidden | **Enable Accessibility Control** (opens Android Accessibility settings) |

---

## Setup Guide 1: Sony Bravia IP Control (`X-Auth-PSK: 1234`)

On your Sony Bravia Android TV:

1. Open **Settings → Network & Internet → Home network setup → IP control**.
   *(On older Android 8.0/9.0 menus: **Settings → Network → Home network setup → IP control**.)*
2. Set **Authentication** to **Normal and Pre-Shared Key**.
3. Set **Pre-Shared Key** to **`1234`** (or your own key — edit **X-Auth-PSK** directly in the app and press **Save PSK**).
4. *(Recommended for Power On from Apple Home)* Enable **Remote start** under **Settings → Network & Internet → Remote start**.
5. Install the APK via ADB (or sideload with a file manager):
   ```bash
   adb install -r NativeTVRemote-sony-v1.0.3.apk
   # or
   adb install -r NativeTVRemote-universal-v1.0.3.apk
   ```
6. Launch **NativeTV Remote** from your TV's Apps row.
7. Confirm the top-right status pill reads **RUNNING** and press **Test TV Control** to verify `Power`, `Vol`, `Mute`, and IRCC code loading (`getRemoteControllerInfo`).

### Local Sony Endpoints Used
All requests are sent locally to `127.0.0.1` with header `X-Auth-PSK: <configured PSK>` (defaults to `1234`, cleartext permitted only for `127.0.0.1` and `localhost` via `network_security_config.xml`):

- `POST http://127.0.0.1/sony/IRCC` — SOAP XML `X_SendIRCC` (navigation, Back, Info, Home, Play/Pause, fallbacks)
- `POST http://127.0.0.1/sony/audio` — JSON-RPC (`setAudioVolume`, `setAudioMute`, `getVolumeInformation`)
- `POST http://127.0.0.1/sony/system` — JSON-RPC (`setPowerStatus`, `getPowerStatus`, `getRemoteControllerInfo`)
- `POST http://127.0.0.1/sony/avContent` — JSON-RPC (`setPlayContent` with `extInput:hdmi?port=1..4`)

---

## Setup Guide 2: Universal Android TV / Google TV Accessibility

On non-Sony Android TV / Google TV devices (or Sony TVs without IP Control enabled):

1. Install **`NativeTVRemote-universal-v1.0.3.apk`**:
   ```bash
   adb install -r NativeTVRemote-universal-v1.0.3.apk
   ```
2. Launch **NativeTV Remote**. On startup it probes `http://127.0.0.1/sony/system`; when no Sony API responds, it automatically switches to **Universal Android TV** mode.
3. Click **Enable Accessibility Control** on the TV screen (opens **Settings → Accessibility**).
4. Select **NativeTV Remote Control** and toggle it **On**.
5. Return to **NativeTV Remote** — the button updates to **Accessibility Active ✓**.

> **Note:** Volume, mute, and Play/Pause work via `AudioManager` even before enabling Accessibility. The Accessibility Service is only used for D-pad navigation, Select, Back, Home, and Sleep.

---

## iPhone / iPad Apple Home Pairing Steps

Make sure your iPhone/iPad and Android TV are on the **same local Wi-Fi / LAN subnet** (multicast/mDNS must not be blocked by AP isolation or VLANs).

1. Launch **NativeTV Remote** on the TV so the QR code and 8-digit pairing code (`XXX-XX-XXX`) are displayed.
2. On your iPhone or iPad, scan the **QR code** directly with the Camera app or open **Apple Home** → **+** → **Add Accessory**.
3. If adding manually, tap **More options…** and select your TV (displayed with its real device name, e.g. *Sony BRAVIA 4K*).
5. Tap **Add Anyway** if iOS displays an *Uncertified Accessory* prompt.
6. Enter the **8-digit code** shown on your TV screen.
7. Assign a room and customize input names (`Home`, `HDMI 1`–`HDMI 4`).
8. To use the remote buttons: open **Control Center → Apple TV Remote** and pick your TV from the top dropdown.

> **Troubleshooting tip:** If iOS caches old services after an upgrade or shows `No Response`, remove the TV from Apple Home, press **Reset Pairings** on the TV app, and add it again. Any HAP/Netty errors are shown live inside the scrollable **LAST EVENT** box on screen.

---

## Build from Source

### Prerequisites
- **JDK 17** (e.g., `brew install openjdk@17`)
- **Android SDK** with `platforms;android-34` and `build-tools;34.0.0`
- Set `sdk.dir` in `local.properties` (or `ANDROID_HOME`)

### Build Commands
```bash
git clone https://github.com/rvcool5/native-tv-remote-android-tv-homekit-support.git
cd native-tv-remote-android-tv-homekit-support

# Build Sony-only flavor
./gradlew assembleSonyDebug
# Output: app/build/outputs/apk/sony/debug/app-sony-debug.apk

# Build Universal flavor (Sony auto-detect + Accessibility fallback)
./gradlew assembleUniversalDebug
# Output: app/build/outputs/apk/universal/debug/app-universal-debug.apk
```

### Project Layout
```text
app/src/
├── main/         # Shared HAP-Java Television server, Sony Bravia client, UI, icons, boot receiver
│   ├── java/com/homekit/tvbridge/
│   │   ├── auth/         # Persistent HomeKit PIN/MAC/keys/pairings (SharedPreferences)
│   │   ├── bravia/       # Sony Bravia IP Control client (/IRCC, /audio, /system, /avContent)
│   │   ├── control/      # TvControlBackend, SonyTvBackend, MediaKeyHelper
│   │   ├── hap/          # SonyTelevisionAccessory (TV + Speaker + 5 InputSources), CryptoBootstrap
│   │   ├── receiver/     # BootReceiver (auto-start on boot / update)
│   │   ├── service/      # HomekitTvService (foreground service, locks, NetworkCallback, JmDNS)
│   │   ├── state/        # BridgeState (observable UI snapshot + rolling logs + crash traces)
│   │   └── ui/           # MainActivity (10-foot Leanback UI)
│   ├── java/io/github/hapjava/server/impl/
│   │   └── StandaloneTvServerFactory.java  # Registers standalone aid=1 with ci=31 & clean stop()
│   └── java/org/slf4j/impl/                # Routes HAP-Java / Netty SLF4J 2.x logs to LAST EVENT
├── sony/         # Pure Sony Bravia FlavorControlFactory (no AccessibilityService)
└── universal/    # Auto-detect factory, UniversalTvController, TvRemoteAccessibilityService, manifest
```

### Technical Notes
- Targets `minSdk = 26` (Android 8.0), `targetSdk = 34`, `compileSdk = 34`.
- Uses `io.github.hap-java:hap:2.0.7` with duplicate transitive artifacts (`org.zeromq:curve25519-java` and `javax.json:javax.json-api`) excluded to prevent DEX collisions.
- Keeps `org.bouncycastle:bcprov-jdk15on:1.51` (required for `org.bouncycastle.crypto.tls.TlsFatalAlert` used by HAP-Java's `ChachaDecoder`).
- `SonyTelevisionAccessory.getServices()` returns only the primary `TelevisionService`, with `TelevisionSpeakerService` and all `InputSourceService`s linked via `addLinkedService(...)`, preventing duplicate IID generation in `HomekitRegistry.reset()`.
- Includes a `HomekitTvApp` global `UncaughtExceptionHandler` and SLF4J 2.x `SLF4JServiceProvider` so any runtime or Netty HTTP error is surfaced directly inside the scrollable **LAST EVENT** view.

---

## License

MIT License. Built with [HAP-Java](https://github.com/hap-java/HAP-Java), [JmDNS](https://github.com/jmdns/jmdns), and [OkHttp](https://square.github.io/okhttp/).
