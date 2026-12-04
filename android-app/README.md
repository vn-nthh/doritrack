# Doritrack Android Companion App

This module (`dev.holodori.trackpad`, `minSdk 23` / `targetSdk 35`) is the
Android touch capture and transport side of Doritrack. It defaults to
authenticated [Protocol v6](../docs/protocol/v6.md) over an explicitly selected
USB-tether or Wi-Fi/local-network link, with explicit USB-only legacy
[Protocol v4](../docs/legacy/protocol-v4.md) retained for migration.

## Design Reference

Detailed problem-to-solution explanations live in the central engineering
handbook rather than being duplicated here:

- [Input Semantics](../docs/engineering/input-semantics.md) — unbuffered
  `MotionEvent` history capture, zero-alloc arrays, renderless locked play,
  system edge-gesture exclusion, fastest refresh-rate mode selection, and
  `ThumbTransform` gap-midpoint bridging.
- [Transport and Latency](../docs/engineering/transport-and-latency.md) —
  256-slot `SendQueue`, first-copy priority over owed twins, zero-wait 1–16
  frame packing, 8 ms single-copy hold heartbeats, 2 ms repair alternation,
  64-bit selective ACK handling, and 64 ms failure/reconstruction boundaries.
- [Security and Pairing](../docs/engineering/security-and-pairing.md) —
  Noise XX/IK (`noise-java`), 8-step 6-lane SAS commit-reveal, Android Keystore
  AES-256-GCM wrapping (Cipher-generated IV), separate send/receive cipher
  locks, and explicit `NetworkBinding` rules (including Android 15+
  `TRANSPORT_USB` + `NET_CAPABILITY_LOCAL_NETWORK`).
- [Diagnostics and Validation](../docs/engineering/diagnostics-and-validation.md)
  — dual 8,192-record primitive rings, lowered-priority `DiagnosticWorker`, 2 s
  environment sampling, 8-run retention, and SAF ZIP export.
- [Protocol v6 Specification](../docs/protocol/v6.md) &
  [v6 Test Vectors](../docs/protocol/v6-test-vectors.md).

## Permissions and Dependencies

The manifest requests only four normal permissions — **no** location,
`NEARBY_WIFI_DEVICES`, USB host/accessory API, or external storage permissions:

- `INTERNET`, `ACCESS_NETWORK_STATE`, `ACCESS_WIFI_STATE`
- `WAKE_LOCK` (used exclusively on Android 10+ Wi-Fi bindings to hold
  `WIFI_MODE_FULL_LOW_LATENCY` during Pair and Start; never used for USB or CPU
  wake locks)

Runtime dependencies: `org.signal.forks:noise-java:0.1.1` and
`androidx.profileinstaller:profileinstaller:1.4.1`.

## Source Overview (`app/src/main/java/dev/holodori/trackpad/`)

| Class | Responsibility |
|---|---|
| `MainActivity` | Activity lifecycle, fullscreen/refresh-mode tuning, `THREAD_PRIORITY_URGENT_DISPLAY`, reconnect backoff (`4..64 ms`), SAF diagnostic ZIP export |
| `SetupView`, `PairingLaneView`, `TransportArtView`, `Palette` | State-driven setup/pair/ready/preferences UI (USB/Wi-Fi choice, 8-step lane entry, thumb mode & gap slider, diagnostics toggle/export, legacy v4 switch, Forget) |
| `TrackpadView`, `ThumbTransform`, `TouchSample` | Unbuffered `MotionEvent` history capture, play-area editor, renderless locked mode, edge-gesture exclusion, physical-to-logical thumb mapping |
| `SecureTransport`, `SecureProtocol`, `SendQueue`, `CredentialStore` | Protocol v6 Noise XX/IK, per-datagram AEAD nonces, 1,024-packet replay window, multi-frame `SendQueue`, Android Keystore persistence, Wi-Fi pairing probes |
| `NetworkBinding`, `DiscoveryPolicy` | Explicit physical Wi-Fi / USB-tether `Network` selection, `Network.bindSocket`, DSCP EF (`0xB8`), `WifiLock`, 500 ms interface revalidation |
| `UdpTransport`, `TouchTransport` | Explicit USB-only legacy Protocol v4 CRC-32 transport and common transport interface |
| `DiagnosticRecorder`, `DiagnosticWorker` | Schema-2 lock-free/queue-lock primitive rings, background analysis, environment readback, `.tmp`-staged Stop-only report writing (8-run retention) |

## Building

Requires **JDK 17+** and **Android SDK Platform 35**.

```sh
# Debug APK (app/build/outputs/apk/debug/app-debug.apk)
./gradlew assembleDebug

# Unsigned release APK (for local/CI validation without signing keys)
./gradlew assembleRelease
```

On Windows, run `.\gradlew.bat` instead of `./gradlew`. Installing a built APK
uses Android's normal package installer and does not require USB debugging.

For a **release-signed** distributable APK, configure your persistent release
key once (see [Android Release Signing](../packaging/ANDROID_SIGNING.md)) and
run from the repository root:

```powershell
.\packaging\build-signed-apk.ps1
```

## Testing and Lint

```sh
# JVM unit tests (SendQueue, SecureProtocol Rust vectors, ThumbTransform,
# NetworkBinding, DiscoveryPolicy, DiagnosticRecorder, backlog watchdogs)
./gradlew testDebugUnitTest testReleaseUnitTest

# Lint checks
./gradlew lintDebug lintRelease

# Real-device instrumentation tests (Android Keystore IV & WifiLock lifecycle;
# uses isolated preferences and a temporary key alias so installed pairings stay intact)
./gradlew connectedDebugAndroidTest

# Build the instrumentation APK without a connected device
./gradlew assembleDebugAndroidTest
```
