# ANCS Detector Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Build a minimal Android app that connects to a bonded iPhone as an ANCS GATT client and displays raw Notification Source events.

**Architecture:** Keep ANCS UUIDs and packet parsing in a pure Kotlin protocol package. Put Android Bluetooth GATT sequencing behind `AncsGattClient`, expose immutable connection/log state through a ViewModel, and render a minimal single-activity UI using native Views.

**Tech Stack:** Kotlin 2.4.10, Android SDK 36, AGP 9.4.1, Gradle 9.8, JUnit 4.

**Spec:** `docs/superpowers/specs/2026-10-27-ancs-detector-design.md`

## Global Constraints

- Write all project files, build caches, Android user data, and temporary files to I: only; never write to C:.
- `minSdk = 26`, `compileSdk = 36`, `targetSdk = 36`.
- First milestone uses bonded-device selection and a foreground-only connection.
- Do not persist notification payloads.
- Keep UI intentionally minimal.

## Review Focus

- A Notification Source value shorter or longer than 8 bytes must not crash or create a false event.
- Unsigned byte and little-endian UID parsing must preserve values above signed ranges.
- Missing ANCS service/characteristics must produce a visible failure state and close GATT cleanly.
- Permission denial or Bluetooth-disabled state must not attempt a connection.
- Repeated connect/disconnect actions must close the previous `BluetoothGatt` before creating another.

---

### Task 1: Buildable Android skeleton and protocol model

**Files:**
- Create: `settings.gradle.kts`
- Create: `build.gradle.kts`
- Create: `gradle.properties`
- Create: `app/build.gradle.kts`
- Create: `app/src/main/AndroidManifest.xml`
- Create: `app/src/main/java/com/shuangqiao/ancsdetector/ancs/AncsUuids.kt`
- Create: `app/src/main/java/com/shuangqiao/ancsdetector/ancs/NotificationSourceEvent.kt`
- Create: `app/src/main/java/com/shuangqiao/ancsdetector/ancs/NotificationSourceParser.kt`
- Test: `app/src/test/java/com/shuangqiao/ancsdetector/ancs/NotificationSourceParserTest.kt`

**Interfaces:**
- Produces: `NotificationSourceParser.parse(value: ByteArray): Result<NotificationSourceEvent>`.
- Produces: `NotificationSourceEvent(eventId: Int, eventFlags: Int, categoryId: Int, categoryCount: Int, notificationUid: Long)`.

- [ ] Write parser tests for a valid 8-byte packet, maximum unsigned values, and invalid packet lengths.
- [ ] Run the focused test and verify it fails before implementation.
- [ ] Implement ANCS UUID constants, the immutable event model, and minimal little-endian parser.
- [ ] Run unit tests and verify they pass.
- [ ] Build `assembleDebug` using I:-resident Gradle and Android caches.

### Task 2: GATT connection and ANCS subscription state machine

**Files:**
- Create: `app/src/main/java/com/shuangqiao/ancsdetector/bluetooth/AncsConnectionState.kt`
- Create: `app/src/main/java/com/shuangqiao/ancsdetector/bluetooth/AncsGattClient.kt`
- Create: `app/src/test/java/com/shuangqiao/ancsdetector/bluetooth/AncsConnectionStateTest.kt`

**Interfaces:**
- Consumes: `AncsUuids`, `NotificationSourceParser.parse`.
- Produces: `AncsGattClient.connect(device: BluetoothDevice)`, `disconnect()`, and `StateFlow<AncsConnectionState>`.
- Produces states: `Idle`, `Connecting`, `DiscoveringServices`, `Subscribing`, `Ready`, `Failed(message)`, `Disconnected(reason)`.

- [ ] Write state/model tests that pin human-readable labels and terminal failure states.
- [ ] Implement connection, service discovery, characteristic lookup, CCCD subscription in a serialized sequence, and cleanup.
- [ ] Parse Notification Source callbacks and append timestamped protocol events without persistence.
- [ ] Build and run unit tests.

### Task 3: Minimal device-picker UI and permission gate

**Files:**
- Create: `app/src/main/java/com/shuangqiao/ancsdetector/MainActivity.kt`
- Create: `app/src/main/java/com/shuangqiao/ancsdetector/MainViewModel.kt`
- Create: `app/src/main/res/layout/activity_main.xml`
- Create: `app/src/main/res/values/strings.xml`
- Create: `app/src/main/res/values/themes.xml`

**Interfaces:**
- Consumes: `AncsGattClient` and its state flow.
- Produces: permission request, Bluetooth-disabled guidance, bonded-device list, connect/disconnect actions, connection state, and scrollable logs.

- [ ] Add manifest permissions for legacy Bluetooth through API 30 and runtime `BLUETOOTH_CONNECT` on API 31+; omit scan permission because this milestone lists bonded devices only.
- [ ] Implement the minimal UI and lifecycle-safe state collection.
- [ ] Verify permission denial, no adapter, disabled Bluetooth, no bonded devices, and repeated connection actions remain recoverable.
- [ ] Run all unit tests, lint, and `assembleDebug`.

### Task 4: Hardware validation checklist

**Files:**
- Create: `docs/testing/ancs-hardware-checklist.md`

**Interfaces:**
- Consumes: debug APK from Task 3.
- Produces: one recorded pass/fail result for pairing, authorization, ANCS discovery, subscription, notification receipt, disconnect, and reconnect.

- [ ] Install the APK with ADB using an I:-resident Android user home.
- [ ] Pair the Android phone and iPhone in system Bluetooth settings and enable iPhone system-notification sharing when prompted/available.
- [ ] Connect in the app and record whether ANCS reaches `Ready`.
- [ ] Trigger an iPhone notification and record the raw parsed event.
- [ ] Record disconnect/reconnect behavior and blocking device details without recording notification contents or secrets.
