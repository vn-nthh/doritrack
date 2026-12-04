# Microsoft Store Packaging (MSIX)

MSIX is the Windows Store packaging standard. Microsoft signs Store packages
for free after certification and delivers updates through the Store, avoiding
the need for a purchased code-signing certificate for Store installs (see
Microsoft's [signing FAQ](https://learn.microsoft.com/en-us/windows/apps/publish/faq/get-started-with-the-microsoft-store)).

GitHub Releases continues to distribute the portable Windows ZIP and standalone
signed Android APK separately. The unsigned MSIX is a Partner Center submission
artifact (kept in GitHub Actions artifacts, not public GitHub Releases); Store
signing does not sign the separate portable executables.

## Package Contents and Capabilities

`packaging/build-microsoft-store.ps1` verifies `BUILD-INFO.txt` and **every**
file in `SHA256SUMS.txt` of a pre-built Windows x64 portable bundle, then packs
its exact binaries with the Windows SDK's `MakeAppx.exe` and validates the
archive with `packaging/test-microsoft-store.ps1`:

- **Included files:** `HolodoriUsbController.exe`,
  `Windows/holodori-native-host.exe` (SHA-256 verified identical to the portable
  bundle), `LICENSE`, `BUILD-INFO.txt`, `AppxManifest.xml`, and
  `Assets/{Square44x44Logo,Square150x150Logo,StoreLogo}.png`.
- **Excluded:** Android APKs, `holodori-touch-probe.exe`,
  `holodori-touch-smoke.exe`, certificates, and development installers.
- **Target OS:** `x64` Windows 10 version 2004 (build `19041`) and later
  (`MaxVersionTested="10.0.26100.0"`).
- **Icons:** Taskbar/Start tiles use `PC Logo Taskbar.png`; the package logo
  uses `PC Logo - App Store.png`. In Partner Center **Store listings -> Store
  logos**, upload [`assets/icons/store-listing-300.png`](../assets/icons/store-listing-300.png)
  as the **1:1 App tile icon (300 x 300 pixels)** (see
  [Store image requirements](https://learn.microsoft.com/en-us/windows/apps/publish/publish-your-app/msix/screenshots-and-images)
  and [icon regeneration](../assets/icons/README.md)).
- **Capabilities:** Declares `runFullTrust` and `allowElevation`, preserving
  `HolodoriUsbController.exe`'s `requireAdministrator` manifest for elevated-game
  input and USB route recovery.

> **Restricted capability approval required:** Microsoft requires advance
> contact at `reportapp@microsoft.com` justifying `allowElevation` before Store
> publication (see Microsoft's
> [capability reference](https://learn.microsoft.com/en-us/windows/apps/package-and-deploy/app-capability-declarations)).
> Passing `MakeAppx` and `test-microsoft-store.ps1` does not imply Store
> certification.
>
> *Suggested justification summary:* Doritrack is an unofficial Android phone
> controller whose Rust host injects ordinary Windows keyboard input, including
> into elevated games. Its optional local-only USB mode temporarily removes
> default routes on the discovered tether adapter and restores them on Stop or
> crash recovery. It installs no driver and never opens, reads, or hooks any
> game process.

## WebView2 Prerequisite

Both the portable build and MSIX rely on the system Evergreen WebView2 Runtime.
`packaging/msix/AppxManifest.xml` declares `Microsoft.WebView2` (`>= 109.0.1518.0`)
as an `ExternalDependency` for Microsoft App Installer, which Store and
PowerShell installs ignore (see Microsoft's
[external dependency rules](https://learn.microsoft.com/en-us/uwp/schemas/appxpackage/uapmanifestschema/element-win32dependencies-externaldependency)).
Keep WebView2 documented as a prerequisite (normally preinstalled on Windows
10/11; otherwise available from the
[Evergreen Runtime download](https://developer.microsoft.com/en-us/microsoft-edge/webview2/)).

## Development Validation Build

Install the Windows 10/11 SDK (`MakeAppx.exe`) plus normal build/signing tools,
then run from the repository root:

```powershell
$version = (Get-Content VERSION -Raw).Trim()
.\packaging\build-experimental.ps1 -Name "Doritrack-v$version"
.\packaging\build-microsoft-store.ps1 -Development
```

- `-Development` forces the isolated test identity `Doritrack.PackagingTest` /
  `CN=Doritrack Packaging Test` / `Doritrack (packaging test)`, accepts `-alphaN`
  versions, overrides production env vars, and outputs under
  `build/msix/<Name>-msix-test/` ending in `-msix-test-unsigned.msix`. Never
  submit a test-identity package to Partner Center.
- On a Windows machine with Developer Mode enabled, register the generated loose
  layout without trusting any certificate:
  `Add-AppxPackage -Register build\msix\<Name>-msix-test\layout\AppxManifest.xml`.
  Remove `Doritrack.PackagingTest` after testing.
- Run the **Windows App Certification Kit (WACK)** and verify launch, pairing,
  Stop, **Open report folder**, USB route recovery, upgrade, and uninstall on
  Windows 10/11 alongside the checks in [`AGENTS.md`](../AGENTS.md).

## Production Identity and Store Submission

1. Reserve the app as an **MSIX app** in Partner Center.
2. Add the exact Product identity fields as GitHub Actions **repository
   variables** (identifiers, not signing secrets):

   | Repository variable | Partner Center field |
   |---|---|
   | `DORITRACK_MSIX_PACKAGE_NAME` | `Package/Identity/Name` |
   | `DORITRACK_MSIX_PUBLISHER` | `Package/Identity/Publisher` (including `CN=`) |
   | `DORITRACK_MSIX_PUBLISHER_DISPLAY_NAME` | Publisher display name |

3. Complete the `allowElevation` review and Store listing.
4. On a stable `vX.Y.Z` tag, `.github/workflows/windows-release.yml` builds the
   production MSIX under `build/msix/<Name>-store/` (`-store-unsigned.msix` +
   `.sha256`) and uploads it as the `Doritrack-MSIX-submission-<sha>` artifact
   for direct upload to Partner Center. (Alpha versions and missing identity
   fail closed for production builds; branch and alpha CI runs validate with
   `-Development`.)

### MSIX Version Mapping

App version `Major.Minor.Patch` maps to MSIX `(Major + 1).Minor.Patch.0`
(e.g., `0.5.2` -> `1.5.2.0`, `1.0.0` -> `2.0.0.0`), keeping the first component
nonzero, the Store-reserved fourth component zero, and package versions
monotonically increasing across the `0.x -> 1.x` transition (see Microsoft's
[package requirements](https://learn.microsoft.com/en-us/windows/apps/publish/publish-your-app/msix/app-package-requirements)).

## Diagnostics and Report Paths

After **Stop**, **Preferences -> Open report folder** opens:

- **Portable:** `%LOCALAPPDATA%\Doritrack\Logs`
- **MSIX:** `%LOCALAPPDATA%\Packages\<PackageFamilyName>\LocalState\Logs`

The native host resolves its package family name dynamically via
`GetCurrentPackageFamilyName`, so reports survive updates and avoid
elevated/unelevated virtualization splits. Copy Store reports elsewhere before
resetting or uninstalling the app if you want to keep them.
