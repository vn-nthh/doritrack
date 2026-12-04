[English](README.md) | [日本語](README.ja.md)

# Doritrack

Use an Android phone as a low-latency, six-lane multi-touch controller for
[hololive Dreams (holodori)](https://store.steampowered.com/app/4282500/hololive_Dreams/)
on Windows or Linux.

Tap, hold, slide across lanes without gaps, and play independent multi-finger
chords on your phone. Doritrack converts those touches into ordinary keyboard
input on your PC (default lanes `S D F J K L`).

> This is an unofficial community tool. It is not affiliated with COVER Corp.,
> hololive production, or QualiArts. It sends ordinary OS keyboard input and
> never opens, reads, or modifies the game process.

## Download

The latest published stable release is **v0.5.2** (authenticated USB/Wi-Fi
sessions, pairing, thumb mode, faster dropout recovery, optional 2 ms same-lane
re-tap spacing, and schema-2 diagnostics). Install the PC and Android apps from
the **same release**.

> **Note on this branch:** This repository's documentation reflects the current
> **v0.6 (`protocol-v6`)** working tree, which reduces Wi-Fi/USB overhead
> through 1-RTT session startup, multi-frame records, and selective ACKs, and
> removes the earlier optional pressure filter. Protocol v6 is not
> wire-compatible with v0.5.x (update both devices together when v0.6 releases),
> but v0.5.x device pairings stay compatible across upgrades.

- [Windows app (v0.5.2 portable ZIP)](https://github.com/vn-nthh/doritrack/releases/download/v0.5.2/Doritrack-v0.5.2-windows-x64.zip)
- [Android app (v0.5.2 signed APK)](https://github.com/vn-nthh/doritrack/releases/download/v0.5.2/Doritrack-v0.5.2-android.apk)
- [v0.5.2 Release notes](https://github.com/vn-nthh/doritrack/releases/tag/v0.5.2)
- **Linux:** Prebuilt Linux archives are not published yet; see the
  [Linux Setup Guide](docs/guides/linux-setup.md) to build and run on `x86_64`
  Linux.
- **Microsoft Store:** Store distribution uses MSIX; see
  [Microsoft Store packaging](packaging/MICROSOFT_STORE.md).

The portable Windows ZIP contains only the Windows app and supporting files;
download the Android APK separately from the same release.

**Upgrading from v0.4.x or early debug-signed alphas:** Uninstall the old APK
once, install the release-signed APK, and pair again (uninstalling clears local
settings and pairing). Releases from v0.5.0 onward share the same release key
and update in place.

### What you need

- A Windows 10/11 PC or an `x86_64` Linux PC.
- An Android phone (Android 6.0 / API 23 or newer).
- Either a **USB data cable** with Android **USB tethering**, or both devices on
  the same private **Wi-Fi / local network**.

No USB debugging, phone root access, custom USB driver, or Android location
permission is required.

## Quick Start

### Windows

1. Download and extract the Windows ZIP, and install the Android APK from the
   same release.
2. Connect the link:
   - **USB cable:** Plug in a data cable and turn on **USB tethering** in your
     phone's network/hotspot settings.
   - **Wi-Fi:** Connect both the PC and phone to the same private local network.
3. Open `HolodoriUsbController.exe`, accept the administrator prompt (needed so
   keys work inside elevated games and for optional USB route protection), and
   open **Doritrack** on your phone.
4. Select **USB cable** or **Wi-Fi** on both devices.
5. On first use, click **Pair** on both devices. Tap the eight numbered lanes
   shown on the PC in order on your phone, confirm the phone displays
   **Pattern matched**, then click **Approve** on the PC. Future sessions
   remember this pairing across both USB and Wi-Fi.
6. Open **Preferences** to change the six lane keys (`S D F J K L`) or options
   if needed, then click **Start** on both devices.
7. Position, resize, and lock the play area on your phone (or enable **Thumb
   mode** in phone Preferences), then play.
8. Click **Stop** when finished.

### Linux

Complete the one-time `/dev/uinput` group and firewall steps in the
[Linux Setup Guide](docs/guides/linux-setup.md), then run
`./HolodoriUsbController` from the Linux bundle and follow steps 4–8 above (no
`sudo` is required during normal play).

## What It Supports

- **Taps, holds, slides, and chords:** Full `MotionEvent` history is preserved;
  slides walk every crossed lane press-before-release with no gap; multi-finger
  holds are reference-counted per lane.
- **Edge-drift tolerance:** Drifting just outside the locked play rectangle
  keeps the nearest outer lane held until you lift your finger.
- **Thumb mode:** Splits the phone into two three-lane clusters with an
  adjustable center gap while keeping cross-center slides continuous and
  symmetric across lanes 3 and 4.
- **Clean disconnect recovery:** Disconnecting releases held keys immediately
  instead of leaving them stuck or replaying seconds-old taps after reconnect.
  On Windows, if the controller stops or crashes, the launcher releases all six
  lane keys as a failsafe.
- **Authenticated local transport:** Protocol v6 encrypts and authenticates
  every session using Noise XX/IK and ChaCha20-Poly1305. Legacy unpaired
  **Protocol v4** is available only as an explicit USB-only option.

## Controller Options (Preferences)

- **Keys (`S D F J K L`):** Click any slot and press a letter or number (all six
  must be unique). Test custom keys in Notepad or a text editor before opening
  the game.
- **Don't use the phone's internet** *(USB cable only)*: Prevents Windows or
  Linux from routing PC internet traffic over the phone's cellular data while
  USB tethering is active, and restores original settings safely on Stop or
  after a crash. On Linux, requires NetworkManager 1.44+ and `rndis_host`; use
  **Check again** after reconnecting.
- **Separate fast same-lane taps (beta):** Spaces rapid same-lane re-presses and
  second-finger same-lane landings by 2 ms so state-polling games recognize fast
  re-taps without delaying slides or cross-lane notes.
- **Save a latency report when stopping** *(off by default)*: Records schema-2
  session health and incidents in memory and writes them only after **Stop**.
  Click **Open report folder** after stopping; enable **Preferences ->
  Diagnostics** on Android too for cross-device correlation (see the
  [Diagnostics Guide](docs/guides/diagnostics.md)).
- **Protocol v4** *(USB cable only, off by default)*: Explicit legacy unpaired
  USB mode for migration. Never available over Wi-Fi.
- **Paired phone -> Forget:** Clears the remembered peer so you can pair a
  different device.

During play, the launcher displays **Waiting for your phone…**, **Connected**,
**Reconnecting…** (held keys have already been released; no need to restart),
and **Stopping…**.

## Troubleshooting

- **Phone does not connect:** Verify the USB cable supports data (not
  charge-only), toggle USB tethering off/on, and make sure both devices use the
  same release, same transport, and have **Start** active. On Wi-Fi, keep both
  devices on the same private subnet with router client/AP isolation disabled.
  Allow inbound UDP port `42825` in your firewall on the selected private/USB
  interface, and close any second instance of Doritrack.
- **Windows launcher does not open:** Install or update the Microsoft Edge
  WebView2 Runtime (normally preinstalled on Windows 10/11).
- **Keys work in Notepad but not in the game:** On Windows, accept the UAC
  administrator prompt when launching `HolodoriUsbController.exe` so keys can
  reach an elevated game.
- **Fast re-tap on one lane is missed:** Turn on **Preferences -> Separate fast
  same-lane taps (beta)** on the PC and test again.
- **Antivirus flags the controller:** Some antivirus products (including
  Microsoft Defender's heuristic/ML checks) may flag unsigned portable
  executables. Verify the download's SHA-256 against the release page or the
  ZIP's `SHA256SUMS.txt`.
- **Linux launcher or keys issues:** See
  [Linux troubleshooting](docs/guides/linux-setup.md#troubleshooting) for
  `/dev/uinput` permissions, Wayland/NVIDIA graphics notes, and NetworkManager
  tether checks.
- **Android APK refuses to install (signature conflict):** Uninstall any old
  v0.4.x or debug-signed alpha APK first, install the release-signed APK, and
  pair again.

## Documentation Map

Start at [`docs/README.md`](docs/README.md) for the full index, or jump
directly to a topic:

- **Architecture & Engineering Handbook** *(Problem -> Constraints -> Solution -> Trade-offs)*:
  - [System Architecture](docs/architecture.md)
  - [1. Input Semantics](docs/engineering/input-semantics.md)
  - [2. Transport and Latency](docs/engineering/transport-and-latency.md)
  - [3. Security and Pairing](docs/engineering/security-and-pairing.md)
  - [4. Host OS and Tethering](docs/engineering/host-os-and-tethering.md)
  - [5. Diagnostics and Validation](docs/engineering/diagnostics-and-validation.md)
- **Protocol Specifications:**
  - [Protocol v6 Specification](docs/protocol/v6.md) &
    [v6 Test Vectors](docs/protocol/v6-test-vectors.md)
  - Legacy references: [Protocol v5](docs/legacy/protocol-v5.md),
    [v5 Test Vectors](docs/legacy/protocol-v5-test-vectors.md),
    [Protocol v4](docs/legacy/protocol-v4.md)
- **Guides & Policies:**
  - [Linux Setup Guide](docs/guides/linux-setup.md) ·
    [Diagnostics Guide](docs/guides/diagnostics.md) ·
    [Privacy Policy](PRIVACY.md)
- **Developers & Packaging:**
  - [Android Companion App](android-app/README.md) ·
    [Packaging Overview](packaging/README.md) ·
    [Android Release Signing](packaging/ANDROID_SIGNING.md) ·
    [Microsoft Store (MSIX)](packaging/MICROSOFT_STORE.md) ·
    [Engineering Contract](AGENTS.md)

## For Developers

Doritrack consists of a native Rust host (`native-host/`), a Java Android app
(`android-app/`), a Tauri v2 launcher (`tauri-launcher/`), and offline Python
diagnostic tools (`tools/`), engineered around an **8.333 ms** (120 Hz) design
budget.

Set up the [Android release signing key](packaging/ANDROID_SIGNING.md) first,
then build a release bundle:

```powershell
# Windows portable ZIP + signed standalone APK
.\packaging\build-experimental.ps1 `
  -CargoHome "$env:USERPROFILE\.cargo" `
  -JavaHome $env:JAVA_HOME `
  -AndroidSdk $env:ANDROID_SDK_ROOT
```

```sh
# Linux x86_64 bundle
packaging/build-linux.sh
```

Run the native test suite:

```sh
cargo test --manifest-path native-host/Cargo.toml --all-targets
```

See [System Architecture](docs/architecture.md#building-and-running-tests-from-source)
for the full Android, launcher, loopback benchmark, and tool test commands.

## License

[MIT](LICENSE). Use of this tool remains subject to the game's terms and
competitive rules.
