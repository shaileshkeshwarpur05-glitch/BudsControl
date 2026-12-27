# BudsControl

An experimental, open-source Android companion app for **realme Buds T310**.

> **Status: experimental alpha.** The Android APK compiles, but this port has not yet been validated against physical Buds T310 hardware. ANC, transparency, EQ, battery reporting, and Bluetooth connection are not guaranteed to work. Do not treat this as a replacement for realme Link yet.

## Current prototype

- Lists already-paired Bluetooth devices whose name contains `T310`
- Attempts an RFCOMM/SPP connection
- Provides controls for Normal, ANC, and Transparency modes
- Provides four experimental EQ preset commands
- Includes an experimental battery query

These are implemented UI/protocol attempts, not verified working features.

## Install the latest debug APK

1. Open the [Actions builds](../../actions/workflows/android.yml).
2. Open the latest successful **BudsControl Android APK** run.
3. Under **Artifacts**, download `BudsControl-debug-apk`.
4. Extract the ZIP and install the APK on Android.
5. Allow the requested Bluetooth permission.
6. Pair your earbuds from Android Settings → Bluetooth before opening BudsControl.
7. Close realme Link while testing to avoid another app holding a connection.

GitHub Actions artifacts expire after 30 days. This is a developer/debug build, not a signed production release.

## Build locally

Requirements: Android Studio or JDK 17, Android SDK Platform 35, and Gradle 8.11.1.

```bash
gradle --no-daemon assembleDebug
```

APK output:

```
app/build/outputs/apk/debug/app-debug.apk
```

## Troubleshooting

- **No device found:** Pair the earbuds in Android Bluetooth settings first; check that the paired device name contains `T310`.
- **Permission error:** Grant the Nearby devices / Bluetooth permission.
- **Connection failed:** Disconnect the earbuds from realme Link and other connected devices, then retry.
- **Commands fail or no change:** The protocol and transport assumptions still need hardware verification. Do not assume the controls work merely because the app installs.

## Protocol research

The command framing was informed by community reverse-engineering work:
https://github.com/madesh-ops/realme-buds-control

That reference's reported test environment is not proof that this Android port works. Please review the upstream project and its license before reusing any of its material.

## Contributing

Bug reports are welcome. Include:
- Android version and phone model
- Buds T310 firmware version, if known
- Which operation you tried
- Exact app status/error text

Do not include personal data or Bluetooth MAC addresses in public issues.

## Disclaimer

This is an independent community project and is not affiliated with, endorsed by, or supported by realme. Use at your own risk. Keep the official app available as a fallback.
