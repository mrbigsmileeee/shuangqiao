# ANCS Detector Design

## Intent
Build the smallest Android application that proves an Android phone can act as an ANCS Notification Consumer for a paired iPhone and receive raw Notification Source events over BLE.

## Goals
- Request only the Bluetooth permissions required for connecting to paired devices.
- List bonded Bluetooth devices and let the user select an iPhone manually.
- Connect as a GATT client, discover ANCS, subscribe to Notification Source and Data Source, and display timestamped state/event logs.
- Keep protocol parsing independent from Android framework code so it is unit testable.
- Avoid storing notification content in this detector milestone.

## Non-goals
- Notification attribute retrieval UI, verification-code extraction, Android notification mirroring, app filters, cloud sync, file transfer, call audio, or polished UI.
- Broad multi-vendor compatibility before one real Android/iPhone pair is proven.

## Technical defaults
- Kotlin, native Android Views, one `app` module.
- `compileSdk = 36`, `targetSdk = 36`, `minSdk = 26`.
- AGP 9.4.1 with built-in Kotlin, Gradle 9.8.
- Package: `com.shuangqiao.ancsdetector`.
- Manual selection from bonded devices for the first milestone; no BLE scan is required.
- Foreground-only connection for the detector; background foreground-service work begins after the raw-event proof.

## Acceptance
1. Unit tests parse valid 8-byte Notification Source packets and reject malformed/unknown packets safely.
2. The debug APK builds with no source code or cache written to C:.
3. On hardware, the user can grant Nearby Devices access, select a bonded iPhone, connect, discover ANCS, subscribe, and see a raw event when the iPhone receives a notification.
