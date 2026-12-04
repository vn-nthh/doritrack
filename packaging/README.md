# Packaging and Release Distribution

Doritrack builds four release deliverables from the same source revision so
Noise identities, discovery confinement, interoperability vectors, status
tokens, and crash recovery stay coordinated across PC and Android:

| Target | Script | Output | Notes |
|---|---|---|---|
| **Windows portable ZIP + standalone APK** | `packaging/build-experimental.ps1` | `release/<Name>-windows-x64.zip` + `release/<Name>-android.apk` | Portable Windows bundle contains launcher, native host, touch diagnostic tools, `Docs/`, and `tools/diagnostic_report.py` — **not** the APK (users download both assets from the same release). |
| **Linux x86_64 bundle** | `packaging/build-linux.sh` | `release/<Name>-linux-x64.tar.gz` | Launcher, native host, `Docs/`, `tools/diagnostic_report.py`, and optional `Android/Doritrack.apk` when `--android-sdk` + `--java-home` are provided. |
| **Standalone signed Android APK** | `packaging/build-signed-apk.ps1` | `release/Doritrack-v<Version>-release-signed.apk` (+ `.sha256`, `.signing.txt`) | Also bootstraps the persistent release signing key with `-InitializeKey`. |
| **Microsoft Store MSIX** | `packaging/build-microsoft-store.ps1` | `build/msix/<Name>-<store\|msix-test>/*.msix` (+ `.sha256`) | Packages checksum-verified binaries from the Windows portable bundle; unsigned submission artifact signed by Microsoft after Store certification. |

## Prerequisites

1. Configure the persistent [Android release signing key](ANDROID_SIGNING.md)
   once (`.\packaging\build-signed-apk.ps1 -InitializeKey` on Windows, or
   `DORITRACK_*` environment variables). Distribution scripts enforce
   `requireReleaseSigning` and reject debug-signed APKs.
2. See [Microsoft Store packaging](MICROSOFT_STORE.md) for Windows SDK
   `MakeAppx.exe`, Partner Center identity variables, and restricted-capability
   (`allowElevation`) requirements.
3. See [App icons](../assets/icons/README.md) if regenerating icon assets or
   Store listing tiles.

## CI Workflows

- **`.github/workflows/windows-release.yml`:** Runs on pushes to `master`,
  `v*` tags, and manual dispatch. Restores the release keystore from GitHub
  Actions secrets, runs `build-experimental.ps1`, validates/builds the MSIX
  (production identity only on stable tags with Partner Center `vars.*` set;
  otherwise `-Development` validation MSIX), uploads Actions artifacts, and
  publishes GitHub Releases (ZIP + APK only, never MSIX) on `v*` tags using
  `packaging/release-notes/<tag>.md`.
- **`.github/workflows/linux-build.yml`:** Runs on pull requests, pushes to
  `master`, `v*-alpha*` tags, and manual dispatch on Ubuntu 24.04. Runs
  `cargo-audit`, native tests/Clippy/loopback checks, Python diagnostic tests,
  launcher tests/audit/Clippy, unsigned Android validation, `git diff --check`,
  and `build-linux.sh` (skipping APK packaging so Android always comes from the
  signed Windows release pipeline).

## Report Storage Locations

Host latency reports are written only after **Stop** (never into the
installation folder):

- **Portable Windows:** `%LOCALAPPDATA%\Doritrack\Logs`
- **Microsoft Store MSIX:** `%LOCALAPPDATA%\Packages\<PackageFamilyName>\LocalState\Logs`
- **Linux:** `$XDG_STATE_HOME/holodori/logs` (fallback `~/.local/state/holodori/logs`)

Use **Preferences -> Open report folder** after stopping (or `--metrics-file
PATH` on the CLI). Reports survive app updates; MSIX reset or uninstall can
remove package data.

## Pre-Publication Checklist

Before publishing a release, pass every automated validation gate in
[`AGENTS.md`](../AGENTS.md) and verify on real Windows, Linux, and Android
hardware:

- Pairing and remembered Noise IK sessions stay confined to the explicitly
  selected **USB cable** or **Wi-Fi** interface.
- Protocol v6 never accepts legacy v4 gameplay on the Wi-Fi listener.
- The launcher transitions cleanly through **Waiting for your phone…**,
  **Connected**, **Reconnecting…**, and **Stopping…**.
- Killing the Windows host during **Don't use the phone's internet** leaves a
  registry recovery journal, and the next launcher start restores original
  routes (requesting admin elevation when needed).
- A generic USB Ethernet/NCM adapter is never mutated before phone discovery.
- On a disposable Windows test adapter, a replacement route installed after
  capture is preserved during normal Stop and crash recovery; unplugging before
  cleanup defers the journal until the same adapter reconnects without touching
  another adapter that reused its interface index.
- Real phone/cable/PC and phone/router/PC soaks stay inside the **8.333 ms**
  design budget and verify in-game tap, hold, slide, and chord recognition.

## Release Notes Policy

Published tags and `packaging/release-notes/*.md` files are immutable. Always
add a new release-notes file for a new version rather than editing an already
published one.
