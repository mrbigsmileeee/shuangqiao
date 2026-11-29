[中文](README.md) | [English](README.en.md)

# ShuangQiao (双桥)

> ## Sync your iPhone notifications to your second phone — automatically
>
> Text-message verification codes and app notifications that arrive on your iPhone show up on your second phone (Android) in real time, and codes can be copied with one tap.
> This is done over a **direct local Bluetooth ANCS connection**: the app uses iOS's built-in Apple Notification Center Service, so **nothing needs to be installed on the iPhone** and no jailbreak is required. **Your data never leaves the device** — no server, no internet, no cloud.

---

## Names

| Name | Where it appears | Meaning |
|---|---|---|
| **ShuangQiao / 双桥** | Project name (GitHub repo `mrbigsmileeee/shuangqiao`) | "Two bridges" — bridges notifications between an iPhone and a second phone: the iPhone is the notification source, Android is the receiving end |
| **双机验证码** | Android app display name (`app_name`) | The name users see on the home screen and in the app list; highlights the "two phones + verification codes" use case |
| **Dual Phone OTP** | Display name in the English resource set (`values-en`) | The same app under an English system locale |

All three refer to one project: the project is **ShuangQiao**, the installed app is **双机验证码**, and it reads **Dual Phone OTP** in English.

## Highlights

- **Real-time sync**: SMS verification codes on the iPhone, plus notifications from WeChat, QQ and other apps, are forwarded to Android in real time over local Bluetooth ANCS.
- **One-tap code copy**: Verification codes are detected and copied on tap; on Android 13+ the clipboard is flagged as sensitive.
- **Zero install on iPhone**: relies entirely on the system ANCS service — no app is installed on the iPhone.
- **Data stays on device**: no server, no internet, no cloud; the app has **no INTERNET permission**.
- **Privacy baseline**: no hard-coded or bundled keys or tokens.

## Status

**v0.9.4** (final delivery version, branch `codex/ancs-detector`).

| Item | Result |
|---|---|
| Unit tests | 132 suites / 1145 tests passed, 0 failures |
| Lint | 0 errors |
| Release build | Officially signed package completed |
| Device verification | Full connect / unbind / reconnect chain verified on a Samsung device |

Historical release notes: [`docs/releases/v0.9.0-rc.md`](docs/releases/v0.9.0-rc.md). The actual delivery state is also documented in the handoff files at the repository root. The three privacy baselines — no INTERNET permission, no uploading, no hard-coded keys — remain unchanged.

## Delivered Capabilities

| Capability | Phase | Details |
|---|---|---|
| SMS code auto-copy + history | P1 / P1.1 | Detects codes, tap to copy (flagged as sensitive clipboard on Android 13+), auto-copy, collapsible history list, 120-second countdown expiry |
| Notification forwarding and code handling | P1 | Real-time notifications from WeChat, QQ and other apps enter the **in-app history list**; notifications containing codes are parsed and can be **copied with one tap**. **This version has no per-app allowlist screen**, so forwarding cannot be toggled per app |
| Seamless / automatic connection | P1.2 | Remembers the paired iPhone on cold start and reconnects automatically; resumes after a revoked permission is re-granted; recovers when Android Bluetooth is toggled; does not reconnect on its own within the same process after a user-initiated disconnect; shows "Pair again" only when the pairing is invalid |
| Connection reliability | P0.5 | Foreground service keep-alive, honest messaging when Bluetooth is off, exponential backoff reconnect (capped at 60s); the service returns `START_STICKY` on the normal path so the system can restart it after process reclamation |

**Device verification**: passed item by item on a real Android device (Android 16). On the iPhone, notification previews must be set to "Always" to receive the full notification body.

> **Planned (not part of v0.9 RC)**: per-app notification toggles / allowlist screen, richer notification presentation, long-run stability and multi-brand matrix, multi-brand compatibility.

## Intended Users and Device Requirements

ShuangQiao is designed for **two-phone users**:

- **Users holding one iPhone plus a recent mid-range or high-end Android phone**: the iPhone is the notification source, Android is the receiving and code-handling end.

> **This version supports one-way forwarding only: iPhone → Android. Android-to-Android transfer is not supported.**

The product is **not specifically optimized for very low-end devices**. On low-end hardware you may see unstable Bluetooth, weak background keep-alive, or forwarding delays; these are expected boundaries and are outside the v0.9 quality guarantee. Development and device verification use **mid-range or high-end Android devices** as the baseline (such as the Android 16 flagship used for acceptance).

| End | Requirement |
|---|---|
| Minimum Android | Android 8.0 (`minSdk 26`, API 26) |
| Recommended / optimized for | Recent mid-range or high-end Android (Android 12+, stable BLE, strong background keep-alive) |
| iPhone side | Uses the built-in iOS ANCS; no jailbreak, no app to install |

## Privacy and Security

- Notifications are received **only** through iOS's built-in **ANCS (Apple Notification Center Service)**; no app runs on the iPhone.
- Data stays on device: no server, no internet, no cloud.
- **History** is stored in the app's private directory and contains full notification bodies and verification codes, capped at **50 entries** and kept for at most **3 days**. It is visible only on the device and is **never uploaded**; **this version has no "disable history" setting**.
- To support automatic reconnection, the app stores the **Bluetooth address (MAC) of the paired iPhone** locally. It stays on the device and is never uploaded.
- No hard-coded or bundled keys or tokens; the app does not request location, notification-listener, or network permissions.

## Permissions

- **iPhone side**: enable the "Share System Notifications" toggle for the paired device under Settings → Bluetooth, and set notification previews to "Always". Otherwise ANCS may deliver only the title on the lock screen, without the body.
- **Android side**: on first launch ShuangQiao requests exactly **two runtime permissions**:

| Permission | Purpose |
|---|---|
| `BLUETOOTH_CONNECT` | Connect to the paired device |
| `POST_NOTIFICATIONS` | Show notifications |

`FOREGROUND_SERVICE_CONNECTED_DEVICE` is a manifest declaration and foreground service type requirement — **it is not a permission the user taps to grant**. The app does not request location, notification-listener, or network permissions.

## Quick Start

### Prerequisites

- An Android phone (Android 8.0+, i.e. `minSdk 26`; **a recent mid-range or high-end model is recommended** for stable BLE and background keep-alive), already paired with your iPhone in **system Bluetooth** with "Share System Notifications" authorized.
- **JDK 17+** and the **Android SDK** installed (`compileSdk = 36`, `targetSdk = 36`).
- (Optional) Gradle 9.8; or use the bundled script / Android Studio.

### Build

```powershell
# 1) Build (debug signing by default, convenient for in-place upgrades with -r)
.\tools\build-i.ps1 -Task build

# 2) Produce a publishable build (release signing, see "Release signing" below)
.\tools\build-i.ps1 -Task release
#   Output: app\build\outputs\apk\release\app-release.apk
```

`tools/build-i.ps1` redirects `HOME` / `USERPROFILE` / `TMP` / `TEMP` / `GRADLE_USER_HOME` / `ANDROID_USER_HOME` into the project's `work\env` so the system drive is not polluted. To use custom JDK / SDK / Gradle paths, set the **`JAVA_HOME`** / **`ANDROID_HOME`** / **`GRADLE_HOME`** environment variables to override the defaults (the defaults point to `I:\Android\...` and are valid on the author's machine only).

> Without PowerShell, you can run `gradle :app:assembleDebug` or `assembleRelease` directly in an environment where `JAVA_HOME` / `ANDROID_HOME` are configured, or import the project into Android Studio. Generating a `gradle wrapper` for the repository is recommended so others can build out of the box.

### Release signing

Release builds use a separate signing key that is **not committed**:

1. Generate the key (RSA 2048, validity of 25 years or more recommended):

   ```bash
   keytool -genkeypair -v -keystore release.keystore -alias shuangqiao_release \
     -keyalg RSA -keysize 2048 -validity 9125 -storetype PKCS12
   ```

2. Add the following to **`local.properties`** at the repository root (already ignored by `.gitignore`):

   ```
   RELEASE_STORE_FILE=/absolute/path/release.keystore
   RELEASE_KEY_ALIAS=shuangqiao_release
   RELEASE_STORE_PASSWORD=********
   RELEASE_KEY_PASSWORD=********
   ```

3. Run `.\tools\build-i.ps1 -Task release` (equivalent to `gradle :app:assembleRelease`) to produce a signed, zipaligned APK.

> **All release signing parameters (file / alias / both passwords) must be present.** If any is missing or wrong, the release build fails immediately (fail closed) and never falls back to debug signing.

## Repository Layout

```
ShuangQiao/
├─ app/                      Android app (Kotlin)
│  └─ src/main/java/com/shuangqiao/ancsdetector/
│     ├─ ancs/               ANCS protocol layer (pure Kotlin, unit-testable)
│     ├─ bluetooth/          BLE GATT transport layer
│     ├─ ui/                 Permission policy and UI
│     └─ MainActivity.kt / MainViewModel.kt
├─ docs/                     Design and planning, test checklists; docs/releases/ for public release notes
│                            (AGENTS.md / PROJECT_HANDOFF.md are internal development docs)
├─ tools/build-i.ps1         Build / verification script (preferred build entry point)
├─ outputs/                  Local delivery artifacts (APKs etc., not committed)
└─ work/                     Temporary files, Gradle cache, build environment (git-ignored)
```

## License

This project is currently **Source Available** under the **Business Source License 1.1 (BUSL-1.1)**:

- Until the **Change Date 2029-10-29** (or the fourth anniversary of a version's first public release, whichever is earlier), **non-commercial use only** (including personal use).
- After that, the corresponding version automatically converts to the **Apache License 2.0**.

> **Note: BUSL-1.1 is not an OSI-approved open source license.** Before the Change Date, this project must be described as "Source Available / 源码可见", not "open source". BUSL permits publishing the source, modification, and redistribution, but commercial use is restricted by the current Additional Use Grant and requires a commercial license from the author.

See [`LICENSE`](LICENSE) for details.

## Contributing

Issues and pull requests are welcome. Development rules and phase plans are in [`AGENTS.md`](AGENTS.md) and [`PROJECT_HANDOFF.md`](PROJECT_HANDOFF.md). Every phase feature must be verified on a real device; a feature that has not been verified on hardware must not be described as "done".
