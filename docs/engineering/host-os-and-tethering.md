# Problem 4: Host OS Delivery, Scheduling, and Safe USB Tether Isolation

## The Problem

Even with clean touch semantics, a sub-8.333 ms transport, and authenticated
crypto, desktop operating systems introduce four hard real-world obstacles:

1. **OS input barriers and stuck keys:**
   - On Windows, User Interface Privilege Isolation (UIPI) silently drops
     `SendInput` calls from an unelevated app whenever the focused game runs as
     administrator. Furthermore, Windows leaves injected keys **stuck pressed**
     if the injecting process crashes or is force-killed.
   - On Linux, `/dev/uinput` is root-only by default, requires explicit
     `EV_KEY` + `SYN_REPORT` framing (partial odd-count writes leave an
     unsynchronized key event), and newly created virtual keyboards need udev
     discovery time.
2. **Game CPU load and OS timer coarseness:**
   - A 3D rhythm game's render/audio threads compete with the native host. At
     normal priority, a woken UDP input thread can sit waiting for a scheduler
     quantum.
   - On Windows 11, windowless background processes suffer execution-speed
     throttling (EcoQoS) and ignore global timer resolution requests, stretching
     1–4 ms socket wakeups to ~15.6 ms.
3. **USB tethering hijacks the PC's internet — and route mutation is dangerous:**
   - Turning on Android USB tethering installs a default IPv4/IPv6 gateway on
     the PC, routing Discord, streams, and game servers over mobile data.
   - Naively deleting default routes is hazardous: generic USB Ethernet/NCM
     dongles can be mistaken for phones, crashing mid-session leaves the phone's
     tether permanently broken, newer routes installed by DHCP or the user can
     be clobbered on rollback, and phones (notably Samsung) randomize their USB
     tether MAC address or IP subnet across reconnects.
4. **Desktop launcher ergonomics across OS quirks:**
   - The desktop UI must stay completely off the gameplay path while showing
     accurate phases (`Waiting`, `Connected`, `Reconnecting`, `Stopping`),
     handling Windows UAC elevation, Linux NetworkManager/polkit authorization,
     Wayland+NVIDIA WebKitGTK rendering crashes, and portable vs MSIX log paths.

## Constraints

- **No custom kernel driver** on Windows or Linux — rely strictly on inbox
  RNDIS/USB-network drivers and standard OS input APIs.
- **Fail-closed network policy:** Never touch an adapter until verified as the
  active Android tether; never delete unjournaled routes; never overwrite a
  concurrent external network change.
- **No root desktop launcher on Linux:** Keep the Linux launcher and native host
  unelevated; delegate route policy to NetworkManager/polkit and `/dev/uinput`
  access to a dedicated `uinput` group.
- **Zero UI or IPC overhead on the gameplay receive path.**

## How We Solve It

### 1. OS Input Delivery and Stuck-Key Failsafes

#### Windows (`native-host/src/keyboard/windows.rs`, `tauri-launcher`)
- **Physical scan codes via `SendInput`:** Maps each ASCII alphanumeric lane key
  via `MapVirtualKeyW(vk, MAPVK_VK_TO_VSC)` and submits `INPUT_KEYBOARD` with
  `KEYEVENTF_SCANCODE` (`wVk = 0`) using a preallocated `Vec<INPUT>`.
- **Elevation for elevated games:** Release builds of `HolodoriUsbController.exe`
  embed a `requireAdministrator` manifest (`tauri-launcher/src-tauri/build.rs`),
  and the Store MSIX declares `runFullTrust` + `allowElevation`, ensuring
  `holodori-native-host.exe` inherits elevation so UIPI never drops keys into an
  admin game. (Debug `cargo test` binaries omit the manifest so tests run
  unelevated.)
- **Three-layer stuck-key protection:**
  1. Active 32 ms host watchdog and graceful shutdown (`q\n` / `CTRL_CLOSE`
     blocked up to 4 s via `SetConsoleCtrlHandler`) call `cancel_with_deadline`
     (retrying for 8 ms).
  2. `Drop for KeyboardSink` retries `release_all()` for up to 8 ms.
  3. **Launcher crash failsafe:** If the host child exits with a non-zero status
     (crash or Task Manager kill), the Tauri launcher directly calls
     `holodori_native_host::keyboard::release_lane_keys(&lane_keys)` to send a
     `KEYEVENTF_KEYUP` for every configured lane key.

#### Linux (`native-host/src/keyboard/linux.rs`)
- **Dedicated `uinput` group:** Users install a udev rule granting `GROUP="uinput",
  MODE="0660", OPTIONS+="static_node=uinput"` (never the broad `input` group
  that can eavesdrop physical keyboards, and never `0666`). See the
  [Linux Setup Guide](../guides/linux-setup.md).
- **Virtual keyboard & atomic sync framing:** Creates `"Holodori lane keys"`
  (`BUS_VIRTUAL`) on `/dev/uinput`, maps lane characters to fixed QWERTY evdev
  keycodes (`S=31, D=32, F=33, J=36, K=37, L=38`), waits once for 300 ms so
  udev/compositors attach the device, and encodes every transition as two
  `input_event`s: `(EV_KEY, code, value)` + `(EV_SYN, SYN_REPORT, 0)`.
- **Odd short-write recovery (`PendingWrite`):** A transition counts as accepted
  only after **both** its `EV_KEY` and `SYN_REPORT` are written. If a non-blocking
  write finishes on an odd event boundary, the unsynchronized `EV_KEY` is held
  in `PendingWrite::Change` so the next retry writes only `[SYN_REPORT]` (and
  cancellation neutralizes an unsynchronized key-down with `[EV_KEY(up),
  SYN_REPORT]`).
- **Kernel auto-release:** Closing `/dev/uinput` on exit or crash automatically
  releases all keys in the kernel.

### 2. Host Scheduling and Timer Isolation (`native-host/src/platform.rs`)

All scheduling requests are startup-time, best-effort, and verified via readback
in diagnostic reports — with no busy-polling, core pinning, or system-wide power
plan changes:

| Mechanism | Platform | Purpose |
|---|---|---|
| `HIGH_PRIORITY_CLASS` + `THREAD_PRIORITY_HIGHEST` | Windows | Raises the host process and input thread to base priority 15 |
| MMCSS `AvSetMmThreadCharacteristicsW("Pro Audio")` | Windows | Lifts the input thread into the multimedia real-time priority band so a busy 3D game cannot stall UDP wakeups (readback: `mmcss_pro_audio_granted`) |
| `ProcessPowerThrottling` (`EXECUTION_SPEED \| IGNORE_TIMER_RESOLUTION`, state `0`) | Windows | Disables EcoQoS throttling and ensures Windows 11 honors `timeBeginPeriod(1)` for the windowless host process |
| `timeBeginPeriod(1)` RAII guard (`TimerResolution`) | Windows | Requests a 1 ms system timer period for watchdogs and 2 ms deferred re-press edges, restored automatically on exit |
| `setpriority(PRIO_PROCESS, 0, -10)` | Linux | Mild priority boost without requiring real-time `SCHED_FIFO` privileges |
| `THREAD_PRIORITY_LOWEST` / `nice +10` | Both | Keeps the background diagnostic worker strictly below gameplay |

At setup and stop, `platform::diagnostic_environment()` also runs a 3-sample
loopback `1 ms` UDP `recv` timeout probe (`socket_1ms_timeout_us`) to expose
actual OS timer wake behavior without running per frame.

### 3. Safe USB Tether Internet Isolation

#### Windows: Discovery-Confirmed, Registry-Journaled Route Policy (`tether_policy/windows.rs`)

```mermaid
flowchart TD
    D["Phone discovered on USB tether\n(valid private prefix + GetBestInterfaceEx\n+ Android RNDIS adapter identity)"]
    R["Finish any deferred recovery\nfor this adapter & bound family"]
    C["Capture current DisableDefaultRoutes\n& exact PrefixLength==0 route multiset\n(IPv4 + IPv6)"]
    J["Write CRC-protected journal to 64-bit HKLM\n+ RegFlushKey + byte-exact readback"]
    M["Re-verify exact route multiset ->\nset DisableDefaultRoutes=true ->\ndelete ONLY journaled routes"]
    V["Post-verify: flag enforced &\nzero default routes remain"]
    S["Allow gameplay / IK reply"]
    E["Stop or Crash Recovery:\nMatch adapter (GUID + LUID + netGUID;\ntolerates MAC rotation) ->\nRestore flag only if owned;\nRestore missing routes ONLY if\ncurrent set is subset & gateway valid"]

    D --> R --> C --> J --> M --> V --> S --> E
```

Key safety guarantees on Windows:

- **No speculative mutation:** Adapters are never modified while waiting for a
  phone. Protection starts only after discovery confirms the exact Android
  tether adapter (`adapter_name` GUID, `luid`, `network_guid`, MAC, private
  prefix, and `GetBestInterfaceEx` match). Every IP helper query/mutation checks
  the adapter's exact `LUID` so an adapter replacement reusing an interface
  index can never be touched.
- **Tamper-resistant machine journal:** Before mutating anything, the host
  writes a versioned, CRC-32-protected binary record (`HPTP` v1) to 64-bit
  `HKLM\SOFTWARE\Holodori\PhoneTrackpad\RoutePolicy` (machine-admin writable
  only, also visible under over-the-shoulder UAC), flushes with `RegFlushKey`,
  and reads it back byte-for-byte.
- **Transactional IPv4 + IPv6 protection with subset rollback:** Before deleting
  any default route, the host re-verifies that the live route multiset still
  matches the captured snapshot (failing closed if an unjournaled route
  appeared). On Stop or crash recovery, it clears `DisableDefaultRoutes` only if
  this policy changed `false -> true`, and restores missing captured routes
  **only when** live routes are a subset of the captured set and the gateway is
  still valid (skipping stale DHCP gateways via the interface's `Tcpip` registry
  settings rather than resurrecting dead next hops).
- **Crash, unplug, MAC-rotation, and family-absence resilience:**
  - Startup, Pair, Start, and child exit all invoke `recover_orphaned_policy()`.
  - Recovery matches `(adapter_name, luid, network_guid)` **without** requiring
    the same MAC address or interface index, surviving Android/Samsung
    per-session MAC randomization.
  - If the adapter is unplugged, or an earlier-protected address family (such as
    IPv6) is no longer bound on the adapter, its journal is **deferred** rather
    than deleted or treated as a Start-blocking error for unaffected families or
    Wi-Fi mode. If recovery needs elevation, the launcher enters
    `recovery-needs-admin` and offers **Restart as admin**.

#### Linux: Zero Raw Route Mutation via NetworkManager 1.44+ (`linux_network_manager.rs`, `tether.rs`)

Linux never adds or deletes raw kernel routes and never elevates the launcher or
host:

1. **Exact `rndis_host` identity:** Enumerates sysfs devices where
   `device/subsystem == "usb"` and `device/driver == "rndis_host"`, requiring
   **exactly one** active NetworkManager-connected device (state `100`, valid
   UUID, valid D-Bus object path). Re-verifies full sysfs `InterfaceIdentity`
   (index, name, device path, driver, MAC) before and after every step.
2. **Trusted system binaries:** Resolves `nmcli` and `ip` only from fixed system
   paths (`/usr/bin`, `/usr/sbin`, `/bin`, `/sbin`, `/run/current-system/sw/bin`),
   verifying root ownership (`uid == 0`) and non-group/world-writable permissions
   on both the binary and every ancestor directory, with `LC_ALL=C` and a 64 KiB
   output cap.
3. **Version-guarded persistent + route-preserving live apply:** Requires
   NetworkManager **>= 1.44.0**. Reads profile `VersionId` before `GetSettings`,
   changes **only** `ipv4.never-default` and `ipv6.never-default`, writes via
   `Update2(..., UPDATE_TO_DISK, {version-id})`, and applies live via
   `Device.Reapply(..., PRESERVE_EXTERNAL_IP=1)` so external routes survive.
   D-Bus mutations use an extended timeout so interactive polkit prompts never
   race rollback.
4. **Independent kernel route verification:** Runs `ip -4/-6 route show table
   all default dev <iface>` and refuses to report protection active while any
   default route exists. On NetworkManager 1.44–1.56 (where a DHCPv6 reapply bug
   fixed in NM 1.58 can leave an IPv6 default route), the profile stays saved
   while the UI latches a **pending/mixed** state that blocks **Start** until
   reconnect and **Check again**.
5. **Pre-session native gate (`--local-only-tether`):** Before answering Noise
   IK message 2 (or v4 discovery ACK), `holodori-native-host` repeats the
   read-only `iproute2` and `rndis_host` identity check, preventing a
   reconnected unsafe tether from ever reaching input.
6. **Concurrent-edit-safe rollback:** If any step fails, rollback reverts only
   properties still equal to the values written by this operation; newer external
   NetworkManager edits are preserved and reported.

### 4. Desktop Launcher Architecture (`tauri-launcher`)

- **Pure 4-screen state machine (`src/flow.js`):** Derives `connect`, `pair`,
  `ready`, or `play` cleanly from backend `host_status` (polled every 250 ms)
  and user preferences (`localStorage`), disabling all Preferences controls
  while running and locking out `Start` whenever route recovery or Linux tether
  verification is unresolved.
- **Off-hot-path status IPC:** The native host emits deduplicated `HPT_STATUS`
  (`WAITING`, `CONNECTED`, `RECOVERING`, `STOPPING`, `PAIRING`) and `HPT_PAIR`
  tokens from a background stdout thread; the launcher maps boilerplate tokens
  to calm, accessible UI copy (`role="status"` / `role="alert"`, keyboard
  navigation, `prefers-reduced-motion`).
- **Linux Wayland + NVIDIA workaround:** Before starting Tauri on Linux, if
  `WAYLAND_DISPLAY` is set and `/sys/module/nvidia_drm` exists, the launcher
  automatically sets `__NV_DISABLE_EXPLICIT_SYNC=1` (unless already set) to
  prevent Wayland protocol error 71. `fit_window_to_content` also grows the
  initial compact GTK window cleanly to avoid DPI/Wayland sizing mismatch.
- **Persistent report locations (`metrics.rs::log_directory`):**
  - Portable Windows: `%LOCALAPPDATA%\Doritrack\Logs`
  - Microsoft Store MSIX: `%LOCALAPPDATA%\Packages\<PackageFamilyName>\LocalState\Logs`
    (resolved via `GetCurrentPackageFamilyName`, surviving updates and avoiding
    elevated/unelevated virtualization splits)
  - Linux: `$XDG_STATE_HOME/holodori/logs` (fallback `~/.local/state/holodori/logs`)

## Trade-Offs and Limits

- **Windows UAC prompt on every launch.** Release builds request elevation up
  front so users do not hit mysterious silent failures inside elevated games or
  crash-time route recovery; for Microsoft Store distribution, `allowElevation`
  requires advance restricted-capability approval from Microsoft.
- **Linux `rndis_host` exclusivity.** Rejecting `cdc_ncm` and `cdc_ether`
  prevents generic USB Ethernet dongles from being confused with phone tethers,
  at the cost of not supporting phones that expose only NCM on Linux.
- **Linux NetworkManager dependency for automatic isolation.** Systems using
  `systemd-networkd` or custom scripts cannot use the automatic checkbox and
  must configure their network manager's equivalent `never-default` rule
  manually.
- **Scheduling hints are best-effort.** `HIGH_PRIORITY_CLASS`, MMCSS `Pro Audio`,
  and `timeBeginPeriod(1)` reduce OS jitter dramatically under load, but cannot
  override hardware interrupt latency, DPC spikes, or GPU driver stalls.
