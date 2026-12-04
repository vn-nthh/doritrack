DORITRACK - WINDOWS PORTABLE BUNDLE (PROTOCOL V6)
=================================================

This bundle uses authenticated Protocol v6 over an explicitly selected USB
tethering or Wi-Fi / local-network link. USB uses Android's inbox USB
tethering and Windows' built-in RNDIS driver; Wi-Fi requires both devices on
the same private local subnet. Legacy Protocol v4 is available only as an
explicit, unpaired USB-only migration option.

INSTALL:
  1. Download the matching Doritrack-<release>-android.apk from the same
     release as this Windows ZIP and install it on your phone (this ZIP
     contains Windows files only).
  2. If Android reports a signature conflict with an older v0.4.x or early
     debug-signed alpha, uninstall the old app once, install the release-signed
     APK, and pair again.
  3. For USB: connect a data cable and turn on USB tethering in Android
     settings. For Wi-Fi: connect both devices to the same private subnet.

START PLAYING:
  1. Open HolodoriUsbController.exe and accept the administrator prompt.
  2. Choose "USB cable" or "Wi-Fi" on both the PC and phone.
  3. On first use, click Pair on both devices. Tap the eight numbered lanes
     shown on the PC in order on the phone, confirm the phone displays
     "Pattern matched", then click Approve on the PC.
  4. Open Preferences to customize the six lane keys (default S D F J K L) or
     enable optional features:
     - "Don't use the phone's internet" (USB cable only): prevents Windows from
       routing PC internet over mobile data and safely restores original routes
       on Stop or crash recovery.
     - "Separate fast same-lane taps (beta)": adds a fixed 2 ms gap on fast
       same-lane re-taps so polling games recognize them without delaying
       slides.
     - "Save a latency report when stopping" (off by default): writes schema-2
       diagnostics only after Stop.
  5. Click Start on both devices with the same transport selected.
  6. Arrange and lock the play area on the phone (or enable Thumb mode in phone
     Preferences), then play.
  7. Click Stop when finished. Held keys are released safely and any temporary
     USB tether route protection is restored.

PORTABLE WINDOWS NOTES:
  - Self-contained; no installer or custom driver is needed.
  - Uses the system Microsoft Edge WebView2 Runtime (normally included with
    Windows 10/11). Install or update WebView2 Runtime if the window does not
    open.

DIAGNOSTIC TOUCH-API SMOKE TEST (NO PHONE REQUIRED):
  1. Run Windows\holodori-touch-probe.exe.
  2. Run Windows\holodori-touch-smoke.exe.
  3. Expected: "Windows accepted DOWN + 48 UPDATE + UP touch frames".

CONNECTION & DIAGNOSTICS NOTES:
  - Protocol v6 uses UDP port 42825 confined strictly to your selected USB or
    private local-network interface. If Windows Firewall prompts, allow
    Windows\holodori-native-host.exe on that private/USB interface only.
  - Discovery uses HPP6 envelopes; authenticated gameplay uses HPT6/HPA6
    ChaCha20-Poly1305 records with a fresh packet number and nonce per datagram
    (1-16 already-queued frames per record, 64-bit selective ACK, and 2 ms
    repair).
  - Cumulative ACK advances only after Windows SendInput (or InjectTouchInput)
    accepts the ordered frame.
  - If no ordered frame commits for 32 ms while keys are held, the host
    releases all injected input. After 64 ms without cumulative ACK progress or
    backlog drain, the phone drops queued gameplay, reconnects with a fresh
    Noise IK handshake and sequence-0 CANCEL, and restores still-held fingers
    from the latest complete snapshot without replaying old notes.
  - If the native host ever exits unexpectedly, the launcher releases all six
    configured lane keys as a failsafe.
  - When "Save a latency report when stopping" is enabled, reports are written
    only after Stop to %LOCALAPPDATA%\Doritrack\Logs (open via Preferences ->
    Open report folder). Schema-2 reports record directional clock-uncertainty
    bounds (never RTT/2), separate current/historical/control/failed
    populations, environment readback, and 32 ms clustered incidents. Use
    tools\diagnostic_report.py to correlate host JSON with exported Android
    diagnostic ZIPs offline.

SAFETY AND SCOPE:
  - Sends ordinary Windows input only. Never opens, reads, or hooks the game
    process.
  - Legacy Protocol v4 (--legacy-v4) is unpaired, USB-only, and never runs on
    the Wi-Fi listener.

DOCUMENTATION INCLUDED IN THIS BUNDLE:
  - Docs\README.md                     Full documentation index
  - Docs\architecture.md               System architecture & problem map
  - Docs\engineering\                  Problem-to-solution engineering handbook
  - Docs\protocol\v6.md                Normative Protocol v6 specification
  - Docs\protocol\v6-test-vectors.md   Frozen interoperability test vectors
  - Docs\guides\diagnostics.md         Report capture & correlation guide
  - Docs\legacy\protocol-v4.md         Explicit USB-only legacy v4 reference

Verify packaged files against SHA256SUMS.txt.
