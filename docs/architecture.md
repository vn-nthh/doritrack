# System Architecture

Doritrack is a latency-sensitive rhythm-game input device built from three
coordinated components: an **Android multi-touch companion**, a **native Rust
input host**, and a **Tauri desktop launcher**. It exists so players running the
Steam PC version of *hololive Dreams (holodori)* can play with the multi-touch
gesture vocabulary of mobile charts — taps, stationary holds, continuous slides,
and independent multi-finger chords — using ordinary operating-system input.

## Scope and Safety Boundaries

Doritrack sends ordinary Windows (`SendInput` / optional desktop Windows Touch
injection) and Linux (`uinput`) input events. It **never** opens the game
process, reads or patches game memory, hooks rendering or input APIs,
synthesizes game-network packets, or claims injected touch is indistinguishable
from physical digitizer hardware.

**Keyboard mode (`--mode keys`, default lanes `S D F J K L`) is the current
gameplay baseline** on both Windows and Linux. Windows Touch injection
(`--mode touch`) is a Windows-only proof of concept and diagnostic path.

## End-to-End Architecture

```mermaid
flowchart LR
    subgraph Phone["Android App (Java, minSdk 23 / targetSdk 35)"]
        ME["MotionEvent\n(unbuffered history + current)"]
        TT["ThumbTransform\n(optional split-surface map)"]
        SQ["SendQueue\n(256-slot ring, 1-16 frame packing)"]
        ST["SecureTransport\n(Noise XX/IK, ChaCha20-Poly1305)"]
        AD["DiagnosticWorker\n(optional, off hot path)"]
        ME --> TT --> SQ --> ST
        SQ -. "lock-free / ring events" .-> AD
    end

    subgraph Link["Explicitly Selected Local UDP :42825"]
        UDP["USB tethering (RNDIS / Android 15 local USB)\nOR same-subnet Wi-Fi / LAN"]
    end

    subgraph PC["PC Host (Windows 10/11 or Linux x86_64)"]
        SH["holodori-native-host (Rust)\nAEAD verify + 1024-pkt replay window"]
        OF["OrderedFrames\n(256-slot reorder ring, exact-once)"]
        KS["KeyboardSink\n(ref-counted lanes, slide walk,\noptional 2 ms repress spacer)"]
        OS["OS Input Sink\nWin32 SendInput / Linux uinput"]
        HD["DiagnosticWorker\n(optional 16k SPSC ring)"]
        TL["Tauri Launcher\n(UI, pairing approval, route policy,\ncrash key-release failsafe)"]

        SH --> OF --> KS --> OS
        SH -. "16,384 x 96 B SPSC" .-> HD
        TL <-- "stdin commands / stdout HPT_* tokens" --> SH
    end

    ST == "HPT6 encrypted touch records\n(1-16 frames, fresh nonce/copy)" ==> UDP
    UDP ==> SH
    OS -. "ACK only after OS accepts" .-> SH
    SH == "HPA6 encrypted cumulative +\n64-bit selective ACK" ==> UDP
    UDP ==> ST
```

## Component Boundaries

| Component | Location | Language / Stack | Owns | Explicitly avoids |
|---|---|---|---|---|
| **Android app** | [`android-app/`](../android-app/) | Java, Android SDK 35, `noise-java`, Android Keystore | Unbuffered `MotionEvent` capture, play-area & thumb geometry, retained `SendQueue`, Noise XX/IK + AEAD, explicit USB/Wi-Fi `Network` binding, optional sender diagnostics | Per-touch allocations, UI rendering while locked, background location/SSID/BSSID scanning, coalescing or dropping frames |
| **Native host** | [`native-host/`](../native-host/) | Rust 2024, `snow`, `chacha20poly1305`, `blake2`, `windows-sys` / `libc` / `secret-service` | Interface-confined UDP listener, AEAD & replay defense, sequence reordering, keyboard/touch OS sinks, watchdogs, Windows route-policy journal, Linux read-only route verification, SPSC diagnostics | UI rendering, JSON/logging/file I/O on the live path, heap allocations after connection setup, opening the game process |
| **Desktop launcher** | [`tauri-launcher/`](../tauri-launcher/) | Tauri v2 (Rust + vanilla HTML/CSS/JS) | 4-screen setup/pair/play UI, lane-key config, local pairing approval, Windows elevation & orphaned route recovery, Linux NetworkManager 1.44+ `never-default` policy, Windows crash key-release failsafe | Touching live gameplay frames, polling or buffering input, mutating raw Linux routes |
| **Offline tools** | [`tools/`](../tools/) | Python 3 stdlib | Joining stopped host JSON and Android ZIP/CSV/TXT schema-2 reports (`diagnostic_report.py`), regenerating synthetic fixture suites | Live network communication, cloud upload |

## Five Engineering Problems and How We Solve Them

Doritrack's design is driven by five distinct technical problems. Each has a
dedicated engineering chapter laying out the failure modes, constraints,
mechanisms, and limits in full detail:

1. **[Input Semantics](engineering/input-semantics.md)** — Translating physical
   multi-touch gestures into six-lane keyboard events (or Windows Touch) without
   losing fast slides, breaking shared holds, dropping edge drags, distorting
   thumb-split crossings, or producing microsecond re-presses invisible to a
   polling game.
2. **[Transport and Latency](engineering/transport-and-latency.md)** — Delivering
   ordered, lossless contact snapshots inside one **8.333 ms** (120 Hz) frame
   budget over unreliable UDP, repairing two-copy loss at 2 ms, minimizing radio
   and host overhead through multi-frame packing and selective ACKs, and turning
   real disconnects into clean boundaries that never replay stale notes.
3. **[Security and Pairing](engineering/security-and-pairing.md)** — Protecting an
   OS input-injection port over USB or LAN with Noise XX/IK and
   ChaCha20-Poly1305, using a transcript-bound 8-step 6-lane Short
   Authentication String (~20.68 bits) plus mandatory local host approval instead
   of typed passwords, strict interface confinement, OS-backed secret storage,
   and zero silent downgrades to legacy v4.
4. **[Host OS and Tethering](engineering/host-os-and-tethering.md)** — Getting
   injected keys past Windows UIPI elevation and Linux `/dev/uinput`
   permissions, shielding the input thread from game scheduling jitter (MMCSS
   `Pro Audio`, HighQoS, 1 ms timer period), and preventing USB tethering from
   hijacking the PC's internet via crash-safe Windows registry journaling or
   version-guarded Linux NetworkManager policies.
5. **[Diagnostics and Validation](engineering/diagnostics-and-validation.md)** —
   Measuring directional latency bounds without RTT/2 illusions or hot-path
   allocations via lock-free SPSC rings, explicit 1000 ppm clock-uncertainty
   intervals, 32 ms incident clustering, offline cross-device correlation, and
   honest separation of software loopback checks from physical hardware soaks.

## Non-Negotiable System Invariants

Every change to transport, input, pairing, or UI code must preserve twelve core
invariants (see [`AGENTS.md`](../AGENTS.md) for the full contract):

1. **Stationary holds are active input, not idleness.** Full-state 8 ms
   heartbeats sustain held fingers; lack of `MOVE` callbacks is never treated as
   a disconnect.
2. **Slides are history, not latest-value state.** Android copies every
   `MotionEvent` historical sample in chronological order; frames are never
   coalesced or evicted individually.
3. **Crossed lanes cannot disappear.** Large coordinate jumps walk every
   intermediate lane, pressing the next lane before releasing the previous one
   so slides never open a no-key gap.
4. **Multi-touch lane ownership is reference-counted.** Lifting or moving one
   finger never releases a lane still held by another finger.
5. **ACK means OS-sink acceptance.** The host advances its cumulative ACK only
   after Windows `SendInput`/`InjectTouchInput` or Linux `uinput` (`EV_KEY` +
   `SYN_REPORT`) accepts the ordered frame.
6. **Liveness means committed sequence progress.** Duplicates, future frames
   behind an ordering hole, idle `PING`/`PONG`, and bad packets never keep
   asserted input alive past the 32 ms host or 64 ms phone watchdogs.
7. **Failure is a clean boundary.** Outages release all injected OS input, reject
   delayed frames from the failed session, require a fresh Noise IK handshake
   and sequence-0 `CANCEL`, and reconstruct only still-held contacts from the
   latest snapshot.
8. **No seconds-old gameplay replay.** Reliability repairs short packet loss;
   outages are abandoned at 64 ms rather than producing late notes.
9. **Authentication precedes action.** Discovery and incomplete handshakes can
   never reach an OS sink; v6 never silently downgrades and never accepts legacy
   v4 on Wi-Fi; remote `PAIR_CONFIRM` never replaces local host **Approve**.
10. **One AEAD nonce per datagram.** Every immediate copy and repair consumes a
    fresh monotonic 64-bit packet number and encrypts fresh per-attempt
    timestamps.
11. **Transport selection is explicit.** USB tethering and Wi-Fi / local network
    are chosen explicitly before Pair or Start; switching interface or transport
    is a clean session boundary.
12. **Thumb mode preserves touch history.** Physical-to-logical mapping runs on
    every historical and current Android sample before framing, keeping captured
    crossings monotonic across the center gap.

## Protocol Versions at a Glance

| Protocol | Releases | Transport | Crypto / Integrity | Status |
|---|---|---|---|---|
| **[Protocol v6](protocol/v6.md)** | v0.6.0-alpha1+ (current branch) | Explicit USB or same-subnet Wi-Fi | Noise XX/IK + ChaCha20-Poly1305, IK msg-2 session params, 1–16 frame records, 64-bit selective ACK, single ACK/progress, single-copy heartbeats | **Active default** (pairing-compatible with v5; wire-incompatible) |
| **[Protocol v5](legacy/protocol-v5.md)** | v0.5.0–v0.5.2 (latest stable) | Explicit USB or same-subnet Wi-Fi | Noise XX/IK + ChaCha20-Poly1305, separate `HELLO`, 1 frame/datagram, cumulative ACK only | Superseded on this branch; exact reference for v0.5.x |
| **[Protocol v4](legacy/protocol-v4.md)** | v0.4.x + explicit USB legacy opt-in | USB tethering only | IEEE CRC-32 only (no pairing or encryption) | Legacy migration mode; never exposed on Wi-Fi |

## Repository Layout

```text
.
├── android-app/            # Android Java companion (Gradle, SDK 35, minSdk 23)
├── native-host/            # Rust input host, Windows touch probe/smoke, unit & loopback tests
├── tauri-launcher/         # Tauri v2 desktop launcher (HTML/CSS/JS + Rust backend)
├── packaging/              # Windows ZIP, Linux tar.gz, signed APK, and MSIX build scripts & guides
├── tools/                  # Offline schema-2 diagnostic correlator & fixture generator
├── assets/icons/           # Source artwork and Store listing icons
├── docs/                   # This documentation tree (handbook, specs, guides, legacy, examples)
├── README.md / README.ja.md
├── PRIVACY.md / PRODUCT.md / AGENTS.md / VERSION
```

## Building and Running Tests from Source

### Native Host (Windows or Linux)

```sh
cargo test --manifest-path native-host/Cargo.toml --all-targets
cargo clippy --manifest-path native-host/Cargo.toml --all-targets -- -D warnings
cargo build --manifest-path native-host/Cargo.toml --release
```

Run the production v6 loopback latency and fault-injection suite (without
competing CPU load):

```sh
cargo test --release --manifest-path native-host/Cargo.toml --lib \
  secure_host::gameplay_tests::production_loopback_latency \
  -- --ignored --exact --nocapture --test-threads=1
```

### Android App

Requires JDK 17 and Android SDK Platform 35 (see [`android-app/README.md`](../android-app/README.md)):

```sh
cd android-app
./gradlew testDebugUnitTest testReleaseUnitTest assembleDebug assembleRelease lintDebug lintRelease
```

### Desktop Launcher

```sh
cd tauri-launcher
npm ci
npm test
npm run build
cargo test --manifest-path src-tauri/Cargo.toml --all-targets
cargo clippy --manifest-path src-tauri/Cargo.toml --all-targets -- -D warnings
```

### Offline Diagnostic Tools

```sh
python3 -m unittest discover -s tools -p "test_*.py" -v
```

For full release bundles, Android release signing, and Microsoft Store MSIX
builds, see [`packaging/README.md`](../packaging/README.md).
