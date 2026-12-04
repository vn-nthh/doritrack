# Linux Setup and Troubleshooting

This guide covers Linux-specific setup, permissions, firewall rules,
NetworkManager tether isolation, and graphics troubleshooting for Doritrack.
Linux supports **six-lane keyboard mode** (`uinput`) on `x86_64` PCs; Windows
Touch injection is Windows-only.

## Requirements

- An `x86_64` Linux desktop PC.
- An Android phone connected by **USB tethering** (data cable) or on the same
  private **Wi-Fi / local network**.
- `sudo` access once to configure `/dev/uinput` permissions and firewall rules.
  Normal play runs completely unelevated.
- System **GTK 3** and **WebKitGTK 4.1** runtime libraries for the Tauri
  launcher (package names vary by distribution).
- **NetworkManager 1.44 or newer**, `nmcli`, and `iproute2` (`ip`) only if you
  use the optional **Don't use the phone's internet** toggle.

### Building the Linux bundle from source

Prebuilt Linux downloads are not published on GitHub Releases yet. Build a
portable `release/<name>-linux-x64.tar.gz` bundle from the repository root:

```sh
packaging/build-linux.sh
```

Required build tools: Rust stable (`rustfmt`, `clippy`), Node.js/npm, C build
tools, and Tauri's Linux development packages (on Ubuntu 24.04:
`build-essential`, `iproute2`, `libdbus-1-dev`, `libxdo-dev`, `libssl-dev`,
`libayatana-appindicator3-dev`, `librsvg2-dev`, `libwebkit2gtk-4.1-dev`,
`libjavascriptcoregtk-4.1-dev`, `libgtk-3-dev`, `libsoup-3.0-dev`). Passing
`--android-sdk` and `--java-home` optionally builds the Android APK too; run
`packaging/build-linux.sh --help` for details.

## One-Time Setup

### 1. Grant `/dev/uinput` permission via a dedicated group

Doritrack delivers lane keys through Linux's kernel `uinput` virtual keyboard.
Use a dedicated `uinput` group — **do not** add yourself to the broad `input`
group (which often allows reading physical keyboards and mice), and **never**
use a world-writable rule such as `MODE="0666"`.

> Access to `/dev/uinput` lets software running under your user account inject
> keyboard or pointer input. Grant it only to trusted local accounts.

1. Create the dedicated system group if it does not exist:

   ```sh
   getent group uinput >/dev/null || sudo groupadd --system uinput
   ```

2. Create `/etc/udev/rules.d/99-holodori-uinput.rules` with this exact rule:

   ```text
   KERNEL=="uinput", SUBSYSTEM=="misc", GROUP="uinput", MODE="0660", OPTIONS+="static_node=uinput"
   ```

   `OPTIONS+="static_node=uinput"` ensures permissions are set reliably even
   when the `uinput` kernel module loads on demand.

3. Reload udev rules and add your account to the `uinput` group:

   ```sh
   sudo udevadm control --reload-rules && sudo udevadm trigger
   sudo usermod -aG uinput "$USER"
   ```

4. **Log out and log back in** so your desktop session picks up the new group.

5. Verify permissions:

   ```sh
   ls -l /dev/uinput
   ```

   Expected output looks like:
   `crw-rw---- 1 root uinput 10, 223 ... /dev/uinput`.

### 2. Allow UDP port 42825 on your selected interface

Allow inbound UDP port `42825` **only** on the USB-tether interface or your
trusted private local-network interface — never expose it broadly on public
networks.

With `ufw`:

```sh
sudo ufw allow in on <interface> to any port 42825 proto udp
```

With `firewalld`:

```sh
sudo firewall-cmd --zone=<zone> --add-port=42825/udp --permanent
sudo firewall-cmd --reload
```

Use `ip link` or `nmcli device` to check the interface name or zone.

## Starting a Play Session

1. Unpack the Linux bundle and install the matching Android APK on your phone.
2. Run `./HolodoriUsbController` from the bundle folder and open **Doritrack**
   on your phone.
3. Choose **USB cable** or **Wi-Fi** on both devices.
   - For USB, connect a data cable and enable Android **USB tethering**.
   - For Wi-Fi, connect both devices to the same private local subnet.
4. On first use, press **Pair** on both devices, tap the eight numbered lanes
   shown on the PC in order on the phone, verify the phone shows **Pattern
   matched**, and click **Approve** on the PC.
5. Open **Preferences** to customize the six lane keys (`S D F J K L` by
   default) or options, then click **Start** on both devices.
6. Arrange and lock the phone's play area (or enable **Thumb mode** in phone
   Preferences), then play.
7. Click **Stop** when finished.

Neither the launcher nor the native host needs `sudo` during play. Your desktop
may show a NetworkManager/polkit authorization prompt if you toggle **Don't use
the phone's internet**.

## Keeping the PC Off the Phone's Internet

USB tethering can install a default route through the phone, sending your PC's
internet traffic over mobile data. To isolate USB tethering to the local
controller link, open **Preferences** (with **USB cable** selected) and turn on
**Don't use the phone's internet**.

### Requirements for the automatic toggle

- **NetworkManager 1.44 or newer** (1.58+ recommended for full DHCPv6 reapply
  support).
- **Exactly one** active Android USB tether using the kernel `rndis_host`
  driver.
- `nmcli` and `iproute2` (`ip`) installed in root-owned system directories
  (`/usr/bin`, `/usr/sbin`, `/bin`, `/sbin`, or `/run/current-system/sw/bin`).
- Approving any NetworkManager/polkit prompt.

After plugging or reconnecting the phone, click **Check again** in Preferences.
**Start** remains disabled whenever the selected protection is pending, mixed,
or unverified, and the checkbox stays latched across a temporary disconnect so
an absent phone can never silently drop the guard.

### How it works safely (no raw route mutation)

The launcher resolves the active `rndis_host` NetworkManager profile by UUID and
edits **only** `ipv4.never-default` and `ipv6.never-default` using
NetworkManager's version-guarded `Update2` and route-preserving `Reapply`
(`preserve-external-ip`). It then runs `iproute2` across all routing tables and
refuses to report protection active while any IPv4 or IPv6 default route
remains. On failure, rollback reverts only values written by that operation so
concurrent external changes are preserved. Before acknowledging phone discovery,
`holodori-native-host --local-only-tether` repeats the read-only `rndis_host`
and `iproute2` check. See
[Host OS and Tethering](../engineering/host-os-and-tethering.md) for the full
engineering details.

### NetworkManager 1.44–1.56 DHCPv6 note

NetworkManager 1.58 fixed a DHCPv6 reapply case that could leave an IPv6 default
route behind (see the
[NetworkManager 1.58 release notes](https://networkmanager.dev/blog/networkmanager-1-58/)).
On 1.44–1.56, Doritrack detects any remaining route, saves the profile change,
and keeps the option in a pending state that blocks **Start**. Reconnect the
tether and click **Check again**, upgrade to NetworkManager 1.58+, or turn the
option off.

### Manual NetworkManager setup (or other network managers)

If you prefer configuring NetworkManager manually:

```sh
nmcli connection show
nmcli connection modify <tether-connection-name> ipv4.never-default yes ipv6.never-default yes
nmcli connection up <tether-connection-name>
```

On systems using `systemd-networkd` or another network manager, configure its
equivalent `never-default` / ignore-default-gateway option on the tether link.

## Tether Driver and Protocol Limits

- **USB (`rndis_host` only):** Both Protocol v6 and explicit legacy Protocol v4
  accept only Android tethers backed by the kernel `rndis_host` driver. Generic
  USB Ethernet and CDC NCM adapters are rejected deliberately.
- **Wi-Fi / local network:** Confined with `SO_BINDTODEVICE` + `IP_PKTINFO` to
  one unambiguous private non-VPN/non-virtual interface. Legacy v4 is never
  accepted on Wi-Fi.
- **Credential storage:** Protocol v6 stores installation credentials in the
  desktop Secret Service / keyring (and fails closed rather than writing a
  plaintext key if no keyring is unlocked).

## Latency Reports

When **Save a latency report when stopping** is enabled in Preferences, reports
are written only after **Stop** to:

- `$XDG_STATE_HOME/holodori/logs` (when `XDG_STATE_HOME` is set), or
- `~/.local/state/holodori/logs` otherwise.

Click **Open report folder** in Preferences after **Stop**, or see the
[Diagnostics Guide](diagnostics.md) to correlate PC and Android reports.

## Troubleshooting

### The phone does not connect

- Confirm the USB cable carries data (not charging-only) and toggle **USB
  tethering** off and back on.
- Check `ip link` / `ethtool -i <iface>` to confirm the tether uses the
  `rndis_host` driver (CDC NCM / generic USB Ethernet adapters are deliberately
  rejected).
- For Wi-Fi, confirm both devices share one private subnet, the router allows
  client-to-client traffic (guest/AP isolation is off), and no second active LAN
  adapter creates ambiguity.
- Confirm inbound UDP port `42825` is allowed on the active interface.
- Close any second copy of Doritrack; only one process can bind UDP `42825`.
- Make sure the same transport is chosen and **Start** (or **Pair**) is active
  on both devices.

### The launcher does not open or crashes on Wayland

Run `./HolodoriUsbController` from a terminal to read any error:

- **Missing shared library:** Install the named GTK 3 or WebKitGTK 4.1 package
  from your distribution.
- **Wayland `Error 71 (Protocol error)`:** On Wayland with the proprietary
  NVIDIA driver (`/sys/module/nvidia_drm`), the launcher automatically sets
  `__NV_DISABLE_EXPLICIT_SYNC=1` unless you already overrode it. On other
  graphics stacks, try:

  ```sh
  WEBKIT_DISABLE_DMABUF_RENDERER=1 ./HolodoriUsbController
  ```

  See Tauri's [Linux graphics guide](https://v2.tauri.app/develop/debug/linux-graphics/)
  for additional WebKitGTK workarounds.

### Lane keys do nothing

- Verify `ls -l /dev/uinput` shows `root uinput` with `crw-rw----`.
- Run `groups "$USER"` and confirm `uinput` appears (log out and back in if you
  just ran `usermod`).
- Test your configured keys in a plain text editor before launching the game.

### "Don't use the phone's internet" is unavailable or stays pending

- Connect **exactly one** active `rndis_host` USB tether, wait for
  NetworkManager to bring it up, and click **Check again**.
- The control is unavailable when zero or multiple RNDIS tethers are active,
  NetworkManager < 1.44 or stopped, `nmcli`/`ip` are outside root-owned system
  paths, or the controller is currently running.
- If it stays pending after enabling, reconnect the USB tether and click **Check
  again** (or upgrade to NetworkManager 1.58+ for DHCPv6 reapply support).

## Further Reading

- [System Architecture](../architecture.md)
- [Host OS and Tethering](../engineering/host-os-and-tethering.md)
- [Protocol v6 Specification](../protocol/v6.md)
- [Diagnostics Guide](diagnostics.md)
