# App Icons

The source PNGs in this directory are unchanged copies of the supplied Doritrack
artwork:

| Source file | Original artwork | Target use |
|---|---|---|
| `android.png` | `Phone Logo.png` | Android launcher and adaptive icons |
| `pc.png` | `PC Logo Taskbar.png` | Windows/Linux launcher executable, taskbar, and Start menu |
| `store.png` | `PC Logo - App Store.png` | MSIX `StoreLogo.png` and Microsoft Store listing tile |

- **Android:** Uses density-specific launcher PNGs plus a hand-authored adaptive
  icon XML (`mipmap-anydpi-v26`) with a dark background and 15% foreground inset
  so the icon fits cleanly inside circular masks.
- **Desktop & MSIX:** The launcher uses a multi-size Windows `.ico`, desktop
  `.png`, and `Square44x44Logo.png` / `Square150x150Logo.png` from `pc.png`,
  plus `StoreLogo.png` (50x50) from `store.png`. Upload
  `assets/icons/store-listing-300.png` as Partner Center's **1:1 App tile icon
  (300 x 300 pixels)** (see [Microsoft Store packaging](../../packaging/MICROSOFT_STORE.md)).

## Regenerating Derived Icon Assets

Keep generated Android resources, `tauri-launcher/src-tauri/icons/*`, and
`store-listing-300.png` committed so ordinary builds do not require icon
generation.

With `tauri-launcher` npm dependencies installed, run from the repository root
in PowerShell (preserving hand-authored `mipmap-anydpi-v26` XML; the explicit
72 px commands correct this Tauri CLI version's 49 px legacy `hdpi` outputs):

```powershell
$Tauri = '.\tauri-launcher\node_modules\.bin\tauri.cmd'
& $Tauri icon assets/icons/pc.png --output build/logo-assets/pc
& $Tauri icon assets/icons/android.json --output build/logo-assets/phone
& $Tauri icon assets/icons/store.png --output build/logo-assets/store --png 50 --png 300
foreach ($Icon in @('icon.ico', 'icon.png', 'Square44x44Logo.png', 'Square150x150Logo.png')) {
    Copy-Item "build/logo-assets/pc/$Icon" "tauri-launcher/src-tauri/icons/$Icon"
}
Copy-Item build/logo-assets/store/50x50.png tauri-launcher/src-tauri/icons/StoreLogo.png
Copy-Item build/logo-assets/store/300x300.png assets/icons/store-listing-300.png
Get-ChildItem build/logo-assets/phone/android -Directory |
    Where-Object Name -ne 'mipmap-anydpi-v26' |
    Copy-Item -Destination android-app/app/src/main/res -Recurse -Force
& $Tauri icon assets/icons/android.png --output build/logo-assets/phone/hdpi --png 72
& $Tauri icon build/logo-assets/phone/android/mipmap-xxxhdpi/ic_launcher_round.png --output build/logo-assets/phone/hdpi-round --png 72
Copy-Item build/logo-assets/phone/hdpi/72x72.png android-app/app/src/main/res/mipmap-hdpi/ic_launcher.png
Copy-Item build/logo-assets/phone/hdpi-round/72x72.png android-app/app/src/main/res/mipmap-hdpi/ic_launcher_round.png
```
