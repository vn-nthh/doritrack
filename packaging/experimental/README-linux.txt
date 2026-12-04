DORITRACK - LINUX PORTABLE BUNDLE (PROTOCOL V6)
===============================================

This bundle uses authenticated Protocol v6 over an explicitly selected USB
tethering or Wi-Fi / local-network link on x86_64 Linux. Keys are delivered
through the kernel uinput virtual keyboard (keyboard mode only; Windows Touch
injection is Windows-only). USB mode accepts only Android tethers backed by the
kernel rndis_host driver. Legacy Protocol v4 is available only as an explicit,
unpaired USB-only migration option and never runs on Wi-Fi.

ONE-TIME LINUX SETUP (SEE Docs/guides/linux-setup.md FOR FULL DETAILS):
  1. Grant your user account /dev/uinput access via a dedicated uinput group
     (do not use the broad `input` group, and never use MODE="0666"):
       getent group uinput >/dev/null || sudo groupadd --system uinput
     Create /etc/udev/rules.d/99-holodori-uinput.rules containing:
       KERNEL=="uinput", SUBSYSTEM=="misc", GROUP="uinput", MODE="0660", OPTIONS+="static_node=uinput"
     Then run:
       sudo udevadm control --reload-rules && sudo udevadm trigger
       sudo usermod -aG uinput "$USER"
     Log out and log back in for the group change to take effect.
  2. Allow inbound UDP port 42825 only on your USB-tether or private LAN
     interface (ufw example):
       sudo ufw allow in on <interface> to any port 42825 proto udp

INSTALL ANDROID APP:
  1. Install the matching release-signed Doritrack Android APK from the same
     release (or Android/Doritrack.apk if built with --android-sdk).
  2. If upgrading from v0.4.x or an early debug-signed alpha, uninstall the old
     APK first, install the release-signed APK, and pair again.
  3. For USB: connect a data cable and enable Android USB tethering.
     For Wi-Fi: connect both devices to the same private local subnet.

START PLAYING:
  1. Run ./HolodoriUsbController from this folder (no sudo needed).
  2. Choose "USB cable" or "Wi-Fi" on both the PC and phone.
  3. On first use, click Pair on both devices. Tap the eight numbered lanes
     shown on the PC in order on the phone, confirm the phone displays
     "Pattern matched", then click Approve on the PC.
  4. Open Preferences to customize lane keys (default S D F J K L) or options:
     - "Don't use the phone's internet" (USB cable only, requires
       NetworkManager 1.44+, one active rndis_host tether, nmcli, and
       iproute2): updates ipv4/ipv6.never-default via version-guarded
       NetworkManager calls without raw route mutation, and verifies all
       routing tables. Use "Check again" after reconnecting. On NM 1.44-1.56,
       a remaining IPv6 default keeps protection pending and blocks Start;
       reconnect and click "Check again" or upgrade to NM 1.58+.
     - "Separate fast same-lane taps (beta)": adds a fixed 2 ms gap on fast
       same-lane re-taps without delaying slides.
     - "Save a latency report when stopping" (off by default): writes schema-2
       reports after Stop to $XDG_STATE_HOME/holodori/logs (or
       ~/.local/state/holodori/logs).
  5. Click Start on both devices with the same transport selected.
  6. Arrange and lock the play area on the phone (or enable Thumb mode in phone
     Preferences), then play.
  7. Click Stop when finished. Held keys are released safely.

RUNTIME & GRAPHICS NOTES:
  - Uses your distribution's GTK 3 and WebKitGTK 4.1 libraries.
  - On Wayland with the proprietary NVIDIA driver, the launcher automatically
    sets __NV_DISABLE_EXPLICIT_SYNC=1 unless you override it. On other graphics
    stacks hitting Wayland Error 71, try:
      WEBKIT_DISABLE_DMABUF_RENDERER=1 ./HolodoriUsbController
  - Protocol v6 stores pairing credentials in the desktop Secret Service /
    keyring and fails closed rather than writing plaintext keys.

CONNECTION & DIAGNOSTICS NOTES:
  - Discovery uses HPP6 envelopes; authenticated gameplay uses HPT6/HPA6
    ChaCha20-Poly1305 records (fresh nonce per datagram, 1-16 already-queued
    frames per record, 64-bit selective ACK, 2 ms repair, UDP port 42825).
  - Cumulative ACK advances only after both EV_KEY and SYN_REPORT reach uinput.
  - 32 ms host active-input stall or 64 ms phone backlog triggers a clean
    boundary: held keys release, old gameplay drops, and a fresh Noise IK
    session + sequence-0 CANCEL restores only still-held fingers.
  - Schema-2 reports use directional clock-uncertainty bounds (never RTT/2),
    separate current/historical/control/failed populations, and 32 ms clustered
    incidents. Correlate stopped PC JSON and Android ZIP reports offline with
    tools/diagnostic_report.py.

SAFETY AND SCOPE:
  - Sends ordinary Linux uinput keyboard events only. Never opens, reads, or
    modifies the game process.

DOCUMENTATION INCLUDED IN THIS BUNDLE:
  - Docs/README.md                     Full documentation index
  - Docs/guides/linux-setup.md         Expanded Linux setup & troubleshooting
  - Docs/architecture.md               System architecture & problem map
  - Docs/engineering/                  Problem-to-solution engineering handbook
  - Docs/protocol/v6.md                Normative Protocol v6 specification
  - Docs/protocol/v6-test-vectors.md   Frozen interoperability test vectors
  - Docs/guides/diagnostics.md         Report capture & correlation guide
  - Docs/legacy/protocol-v4.md         Explicit USB-only legacy v4 reference

Verify packaged files against SHA256SUMS.txt.
