# Android Release Signing

Android requires a consistent private signing key across releases so users can
install updates in place. Without signing settings, Gradle still builds unsigned
release APKs for CI compile and lint checks, while distribution scripts
(`build-signed-apk.ps1`, `build-experimental.ps1`, and optional APK builds in
`build-linux.sh`) enforce `requireReleaseSigning` and fail closed against debug
or missing keys.

## First-Time Key Setup (Windows)

From the repository root:

```powershell
.\packaging\build-signed-apk.ps1 -InitializeKey
```

This creates the Git-ignored `.signing/` directory, locks its Windows ACL to
your user account **before** writing any secret, generates a 3072-bit RSA
PKCS#12 keystore valid for 10,000 days (`CN=Doritrack Release`, alias
`doritrack`) with a random 32-byte password, and writes:

- `.signing/doritrack-release.p12` — private key and public certificate.
- `.signing/android-release.properties` — keystore path, alias, and passwords.

> **Back up both files immediately** in an encrypted backup or password manager
> before publishing. Losing them prevents signing compatible updates for
> existing installations. Never commit, attach, publish, or paste either file.
> Do not run `-InitializeKey` again for later versions; the script refuses to
> overwrite existing keys or outputs.

The script then runs unit tests, debug and release builds, debug and release
lint, `apksigner` signature verification (rejecting `CN=Android Debug`),
`zipalign -c -P 16 4`, and version-metadata verification, writing the signed
APK plus `.sha256` and `.signing.txt` sidecars under `release/`.

## Subsequent Signed APK Builds

```powershell
# Build using VERSION and the default versionCode in android-app/app/build.gradle
.\packaging\build-signed-apk.ps1

# Override versionName / versionCode for a one-off build
.\packaging\build-signed-apk.ps1 -VersionName 0.6.0 -VersionCode 45
```

- Version overrides apply only to that build; they do not modify `VERSION`,
  tags, release notes, or desktop bundles. Always choose a `VersionCode`
  strictly higher than every previously published release.
- Choose a fresh `-OutputPath` to rebuild the same version without overwriting.
- Use `-JavaHome` and `-AndroidSdk` to override tool paths; otherwise the script
  uses environment variables and falls back to the repository's `.android-sdk/`.
- `build-experimental.ps1` and the optional Android step in `build-linux.sh`
  read the same Gradle signing configuration so all release artifacts share one
  signing identity.

## Using an Existing Key on Another Machine

Restore the two `.signing/` files from your backup, or set all four environment
variables below (environment variables take precedence over
`android-release.properties`; never pass secrets as CLI arguments or commit them
to Gradle files):

| Environment variable | Value |
|---|---|
| `DORITRACK_KEYSTORE` | Absolute path to `doritrack-release.p12` |
| `DORITRACK_STORE_PASSWORD` | Keystore password |
| `DORITRACK_KEY_ALIAS` | Key alias (`doritrack` for generated keys) |
| `DORITRACK_KEY_PASSWORD` | Key password |

In `android-release.properties`, file paths are relative to `android-app/` and
must use forward slashes (`../.signing/doritrack-release.p12`).

## GitHub Actions Secrets

`.github/workflows/windows-release.yml` restores this same keystore from
repository secrets (**Settings -> Secrets and variables -> Actions**), refuses
to publish if missing, and deletes the temporary keystore file in an
`if: always()` cleanup step. Linux CI only compiles unsigned APKs for build/lint
validation.

Required secrets:

- `DORITRACK_KEYSTORE_BASE64`: Base64-encoded contents of `doritrack-release.p12`
- `DORITRACK_STORE_PASSWORD`: `storePassword`
- `DORITRACK_KEY_ALIAS`: `doritrack`
- `DORITRACK_KEY_PASSWORD`: `keyPassword`

Upload from an authenticated GitHub CLI session in PowerShell without printing
secrets:

```powershell
$SigningRepo = 'vn-nthh/doritrack'
$SigningSettings = Get-Content .signing/android-release.properties -Raw | ConvertFrom-StringData
[Convert]::ToBase64String([IO.File]::ReadAllBytes(
    (Join-Path (Get-Location) '.signing/doritrack-release.p12'))) |
    gh secret set DORITRACK_KEYSTORE_BASE64 --repo $SigningRepo
if ($LASTEXITCODE -ne 0) { throw 'Keystore secret upload failed.' }
foreach ($Entry in @{
    DORITRACK_STORE_PASSWORD = $SigningSettings.storePassword
    DORITRACK_KEY_ALIAS = $SigningSettings.keyAlias
    DORITRACK_KEY_PASSWORD = $SigningSettings.keyPassword
}.GetEnumerator()) {
    $Entry.Value | gh secret set $Entry.Key --repo $SigningRepo
    if ($LASTEXITCODE -ne 0) { throw "Secret upload failed: $($Entry.Key)" }
}
$SigningSettings = $null
```

## Upgrading From Legacy Debug-Signed Alphas

Releases prior to v0.5.0 used an Android debug key. Users upgrading from those
builds must uninstall the old app once (clearing local settings and pairing)
before installing a release-signed APK. All releases signed with the persistent
release key update normally in place.

References:
[Android app signing](https://developer.android.com/studio/publish/app-signing) ·
[apksigner verification](https://developer.android.com/tools/apksigner).
