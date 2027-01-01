# Problem 2: Transport and Latency — Sub-8.333 ms Lossless Delivery Over Local UDP

## The Problem

A 120 Hz rhythm game advances one frame every **8.333 ms**. Every millisecond
between finger contact and Windows/Linux key injection eats directly into timing
judgment and hand-eye feel. At the same time, rhythm-game input is **lossless
ordered state**: dropping one slide sample or reordering a tap-up ahead of a
tap-down breaks combos, and a stuck key after a cable pull ruins the song.

Standard networking approaches fail both ways:

- **TCP is too slow to recover.** Kernel congestion control, Nagle/delayed-ACK
  interactions, and minimum retransmission timeouts (typically tens to hundreds
  of milliseconds) turn a single dropped packet into a catastrophic stall, and
  stream framing does not let the application discard a dead session cleanly.
- **Unreliable UDP drops slides and reorders taps.** Treating touch packets like
  lossy mouse deltas loses intermediate lanes, duplicates or reverses presses,
  and leaves keys stuck if an `ACTION_UP` vanishes.
- **Naive UDP reliability wastes airtime and stalls fresh input.** Sending one
  encrypted datagram per historical touch sample, ACKing every redundant twin,
  re-sending already-buffered frames behind a gap, or sending two copies of
  every stationary-hold heartbeat saturates Wi-Fi queues and delays new taps
  behind old insurance traffic.
- **Over-persistent retry replays late notes.** Retrying queued input across a
  real USB unplug or multi-second Wi-Fi dropout injects seconds-old taps after
  reconnection.

## Constraints

- **Live design budget: 8.333 ms** (one 120 Hz frame) for healthy delivery,
  corrupt-first-copy recovery, one-copy-loss recovery, and **both-immediate-copy
  loss recovery** via the 2 ms (USB) / 4.0 ms (Wi-Fi) repair timer.
- **No intentional batching, debounce, polling bridge, or wait to fill a
  packet.** Sending is always event-driven.
- **Zero heap allocations, formatting, sorting, logging, or file I/O on the live
  path.**
- **MTU safety:** Every datagram must fit within **1,200 bytes** (comfortably
  below Ethernet/RNDIS/Wi-Fi MTU so IP fragmentation never occurs).
- **Cryptographic nonce safety:** Every datagram — including immediate twins and
  repairs — must consume a fresh 64-bit packet number and AEAD nonce (see
  [Security and Pairing](security-and-pairing.md)).
- **Explicit link boundaries:** Stationary holds must survive without `MOVE`
  events; real disconnects must release OS input immediately and reconstruct
  still-held fingers without replaying stale history.

## How We Solve It

Protocol v6 ([normative spec](../protocol/v6.md)) implements a custom
loss-aware, ordered datagram layer over UDP port `42825`, paired with
zero-allocation Rust host processing and an event-driven Android `SendQueue`.

### 1. ACK-After-OS-Sink (End-to-End Durability)

```mermaid
sequenceDiagram
    participant A as Android SendQueue
    participant H as Native Host (OrderedFrames)
    participant S as OS Input Sink (SendInput / uinput)

    A->>H: HPT6 Copy 1 (seq 42, pkt #100)
    A->>H: HPT6 Twin Copy 2 (seq 42, pkt #101)
    H->>H: Verify AEAD + 1024-pkt replay window
    H->>H: Insert seq 42 in 256-slot reorder ring
    H->>S: Submit ordered key changes (retry up to 8 ms)
    S-->>H: Accepted
    H->>H: Commit seq 42 (cumulative = 42)
    H->>A: HPA6 ACK (cumulative = 42, selective = 0)
    Note over H: Twin pkt #101 arrives < 1 ms later -> deduplicated, unchanged ACK suppressed
    A->>A: Retire seq 42 from SendQueue
```

The host advances its cumulative sequence and sends `HOST_ACK` **only after
`sink.accept()` succeeds** (`native-host/src/input.rs::commit_ready`). If the OS
temporarily rejects or partially accepts a batch, the host retries for up to
`8 ms` (`SINK_STALL_TIMEOUT`) without advancing `OrderedFrames`. Parsing or
buffering a packet never counts as delivery.

### 2. Sending Policy: Immediate Copies, First-Copy Priority, and Zero-Wait Packing

[`SendQueue.java`](../../android-app/app/src/main/java/dev/holodori/trackpad/SendQueue.java)
is a preallocated **256-slot ring** (`MAX_HOST_WINDOW = 256`; negotiated window
is currently `128`). Frames are never coalesced or evicted individually; filling
all 256 slots aborts the session cleanly rather than losing input history.

- **Two immediate copies for new touch input:** Every new gameplay frame gets an
  immediate first copy and an immediate separately encrypted redundant twin
  (`IMMEDIATE_COPIES = 2`). A single lost or corrupted datagram never waits for
  the repair timer (2 ms USB / 4.0 ms Wi-Fi).
- **First copies preempt older owed twins:** When multiple frames sit in the
  queue, `SendQueue.nextBatch()` scans ahead for `sendCount == 0` frames before
  falling back to `sendCount == 1` twins — so fresh finger landings never queue
  behind insurance copies of older frames.
- **Zero-wait multi-frame packing (`1..16` frames per `HPT6` record):**
  `nextBatch()` packs consecutive already-queued frames in the **same send
  state** (all first copies, all twins, or all due repairs) up to `16` frames or
  `1,104` payload bytes (`1,200 - 48 header - 16 tag - 32 prefix`) behind one
  AEAD header and tag. `TrackpadView` queues all historical + current samples of
  one `MotionEvent` before a single writer notification. History that exceeds
  the record limits continues in the next datagram without an artificial wait.
- **Single-copy 12 ms hold heartbeats with 5 ms repair:** Each fresh full
  snapshot starts a `12 ms` interval (`HoldHeartbeat.INTERVAL_NANOS`) when the
  writer selects its first copy, preventing phantom heartbeats between 120 Hz
  (`8.33 ms`) or 90 Hz (`11.11 ms`) slide callbacks. Twins and repairs leave the
  deadline unchanged. When the interval expires with a finger still held and the
  queue empty, Android sends one `ACTION_HEARTBEAT` and starts the next
  interval. Because healthy USB/Wi-Fi RTTs (`2.3–4.3 ms`) exceed `2 ms`,
  single-copy heartbeats repair at `5 ms` (`HEARTBEAT_REPAIR_NANOS`), still
  inside the `8.333 ms` frame budget and 6× below the `32 ms` host watchdog
  while avoiding spurious heartbeat repairs. Frequent movement already sustains
  the hold. A session-start `CANCEL` alone leaves reconstruction due
  immediately.
- **Fair transport-aware gameplay repair alternation with ordered hole
  packing:** Any gameplay frame still unacknowledged and not marked `held`
  becomes repair-eligible `2 ms` (`REPAIR_NANOS`) after its last send on USB or
  `4.0 ms` (`WIFI_REPAIR_NANOS`) on Wi-Fi (single-copy heartbeats use `5 ms`).
  Selection and the writer's sleep calculation pick the earliest true deadline
  among eligible frames, breaking ties by sequence order, then expand backward
  first and forward across consecutive already-due unheld frames (up to `16`
  frames / `1,104` bytes) so an overdue multi-frame backlog repairs in sequence
  order in a single datagram instead of many small reverse-ordered datagrams.
  Overdue repairs alternate with new first-copy bursts (`!lastWasRepair`) so a
  dense slide cannot starve an old missing sequence.

### 3. Reordering, Selective ACKs, and Twin Suppression

```mermaid
sequenceDiagram
    participant A as Android SendQueue
    participant H as Native Host

    A-xH: HPT6 seq 50 (Copy 1 & Copy 2 both lost)
    A->>H: HPT6 seq 51 (Copy 1 arrives)
    H->>H: Buffer seq 51 behind gap (expected = 50)
    H->>A: HPA6 ACK (cumulative = 49, selective bit 0 = 1 -> holds seq 51)
    A->>A: Mark seq 51 held (stop repairing seq 51)
    Note over A: 2 ms (USB) / 4.0 ms (Wi-Fi) elapses, or SACK triggers fast repair
    A->>H: HPT6 Repair (seq 50 ONLY, pkt #115)
    H->>H: Commit seq 50, then drain & commit buffered seq 51
    H->>A: HPA6 ACK (cumulative = 51, selective = 0)
    A->>A: Retire seq 50 and seq 51
```

- **Fixed 256-slot reorder ring (`OrderedFrames`):** Buffers out-of-order
  sequences ahead of `expected` without allocating. Duplicates (`seq < expected`
  or already buffered) are never applied twice.
- **64-bit selective ACK bitmap + SACK-accelerated hole repair:** Every
  `HOST_ACK` carries a `u64` bitmap where bit `i` reports that the host already
  holds `cumulative + 2 + i` behind the missing `cumulative + 1` frame. Android
  marks those frames `held` in `SendQueue`, skips them during repair, and
  retires them only when the cumulative ACK advances past them. When a frame
  newly transitions to `held`, any earlier unheld hole whose last send strictly
  preceded the held frame's first send becomes eligible for one immediate
  single-shot fast repair (`fastRepairDue`), waking the writer immediately to
  close lost-heartbeat or lost-touch holes on SACK arrival without waiting out
  the 2 ms / 4.0 ms / 5 ms timer (duplicate SACKs never re-trigger it, and
  selective ACKs never satisfy the 64 ms progress watchdog).
- **One ACK per record + `< 1 ms` (USB) / `< 2 ms` (Wi-Fi) twin suppression:**
  Unlike v4/v5 (which sent two redundant ACKs per frame), v6 sends **one**
  `HOST_ACK` per received record after processing all its frames. If a record
  changes neither `cumulative` nor `selective_ack`, arrives within
  `DUPLICATE_ACK_HOLDOFF` (`1 ms` on USB) or `WIFI_DUPLICATE_ACK_HOLDOFF`
  (`2 ms` on Wi-Fi) after that identical ACK was sent, **and** its authenticated
  sender-attempt timestamp is also within that holdoff, the host treats it as
  the immediate redundant twin and suppresses the duplicate ACK. A genuine
  repair (`2 ms` on USB, `4.0 ms` on Wi-Fi) advances the sender-attempt
  timestamp by at least the repair interval and gets an immediate insurance ACK
  even under asymmetric forward-path jitter — capped at one burst-compressed
  repeat ACK per holdoff window so a stall-recovery burst drain does not flood
  identical ACKs, while a lost ACK still costs at most one repair and **never**
  delays input that was already committed.

### 4. Liveness Watchdogs and Clean Failure Boundaries

Doritrack strictly separates **traffic** (duplicates, malformed packets, idle
pings, future frames stuck behind an ordering hole) from **committed input
progress**.

| Timer | Owner | Trigger condition | Action |
|---|---|---|---|
| **2 ms (USB) / 4.0 ms (Wi-Fi)** | Android (`SendQueue`) | Gameplay frame unacked & not `held` since last send, or sooner when a SACK exposes an earlier hole | Send fresh encrypted repair (alternating fairly with new bursts) |
| **5 ms** | Android (`SendQueue`) | Single-copy heartbeat unacked & not `held` for 5 ms since last send, or sooner when a SACK exposes the hole | Send fresh encrypted repair |
| **12 ms** | Android (`SecureTransport`) | Held contacts, empty queue, 12 ms since last fresh snapshot selection | Enqueue single-copy full-state `ACTION_HEARTBEAT` |
| **32 ms** | Host (`secure_host`) | `sink.has_active_input()` & no ordered frame committed for 32 ms | Release all OS input (`cancel_with_deadline` 8 ms), send best-effort `HOST_AUTH_ABORT`, tear down session |
| **64 ms** | Android (`SecureTransport`) | Active path & (no cumulative ACK advance for 64 ms **OR** oldest pending frame age >= 64 ms) | Drop entire queued gameplay session, send best-effort `PHONE_AUTH_ABORT`, reconnect cleanly |
| **80 ms (Wi-Fi) / 500 ms (USB)** | Android & Host | Idle session after seq-0 `CANCEL` commits (anchored to latest ping or ACK progress) | Phone sends 1 `PHONE_PING` copy on Wi-Fi (keeps mobile Wi-Fi out of 100–200 ms PSM sleep) or 2 copies on USB; host replies with 2 `HOST_PONG` copies; both revalidate interface binding every 500 ms |
| **2 s** | Android & Host | Idle session with no new committed frame or advancing `PING`/`PONG` ID for 2 s | Expire idle session cleanly (duplicate ping IDs never extend deadline; idle pings never extend active 32 ms/64 ms watchdogs) |
| **5 s** | Host & Android | Handshake incomplete or seq-0 `CANCEL` uncommitted for 5 s | Abandon provisional connection |

### 5. Fast Outage Recovery Without Late-Note Replays

```mermaid
stateDiagram-v2
    [*] --> Connecting: Start (explicit USB or Wi-Fi)
    Connecting --> SessionStart: Noise IK msg 1 -> msg 2 (with 16 B session params)
    SessionStart --> LivePlay: Seq 0 ACTION_CANCEL (session_start) commits to OS sink
    LivePlay --> Recovering: 32 ms host stall / 64 ms phone backlog /\ninterface change / AUTH_ABORT
    Recovering --> Connecting: Release all OS input, drop old queue,\n4 ms -> 64 ms backoff, unicast-first IK retry
    SessionStart --> LivePlay: If fingers still held -> seq 1 full-state snapshot restores holds
    LivePlay --> Stopped: User Stop (2x best-effort AUTH_ABORT)
```

- **Zero artificial recovery sleep + immediate abort notice + in-transport
  recovery:** On Stop or host gameplay failure, the host sends two best-effort
  `HOST_AUTH_ABORT` datagrams so the phone disconnects immediately rather than
  waiting 64 ms (active) or 2 s (idle). On transient session boundaries,
  Android's `SecureTransport` recovers directly inside `controlLoop` instead of
  posting a 4 ms UI-thread reconnect and tearing down/respawning its threads: it
  revalidates the selected network, opens a fresh ephemeral UDP socket while
  transferring the held `WifiLock` without a release/reacquire gap, and starts a
  fresh Noise IK handshake immediately (falling back to exponential `4 -> 64 ms`
  backoff only if reconnection fails).
- **Precomputed fast-X25519 IK + direct BLAKE2s + standby socket + active-recovery
  retry cap + fast-path host listener reuse:** After establishing a live
  session, Android's background daemon thread pre-opens one standby bound
  `DatagramChannel`, runs a one-time ART JIT warmup (`FastNoiseIk.warmUpOnce()`)
  so even the first reconnect executes compiled ARM64 code instead of the ART
  interpreter, and precomputes one fresh `IK_MESSAGE_1` using `FastNoiseIk`
  (`FastX25519` zero-allocation Ref10 64-bit arithmetic, register-local
  `FastChaChaPoly`, and direct `Blake2sMessageDigest` instantiation avoiding
  Android's ~2–3.6 ms JCA `NoSuchAlgorithmException` fallback in
  `Noise.createHash("BLAKE2s")`). During transient recovery,
  `reopenForRecovery()` swaps straight to the pre-bound standby channel (using
  `NetworkInterface.getByName()` on Android 10–14 USB when a full enumeration
  succeeded within 500 ms, while `watchdogLoop` keeps running full 500 ms
  revalidation), cutting total Android recovery setup + DH + channel-split work
  from ~12–18 ms to ~2.5 ms. Within a `Start` session, Android sends the first
  reconnect attempt by unicast only to the cached host IP on the selected
  subnet, retrying at `4 -> 8 -> 16 -> 32 ms` during the first 500 ms of
  active-session recovery (avoiding a 100 ms silent gap after 140–200 ms Wi-Fi
  radio blackouts) before relaxing to `64 -> 100 ms` discovery pace. On the
  host side, `RememberedAcceptor` keeps the confined unconnected UDP listener
  on port `42825` open across clean timeouts and peer aborts and verifies a
  returning peer in ~0.1 ms (instead of ~4.1 ms `GetAdaptersAddresses`):
  `GetBestInterfaceEx` must match the listener's interface, and a connected
  ephemeral UDP socket must report the listener's address, so a new DHCP address
  on the same adapter is caught before IK message 2. This shortcut applies only
  within 500 ms of the last successful full validation. That time stays with the
  listener across sessions, so reusing the socket never postpones full adapter
  revalidation. The host also moves connection status prints off the
  `IK2 -> serve_gameplay` path and throttles verbatim `IK_CONTINUE` resends with
  the `1 ms` duplicate holdoff.
  Because IK encrypts the phone's identity and carries the host's 16-byte
  `SessionParameters` in IK message 2, gameplay starts in **1 RTT** with no
  separate `HELLO` phase.
- **Mandatory sequence-0 `CANCEL` + snapshot reconstruction:** Every new
  gameplay session generates a fresh random nonzero `session_id` and starts with
  sequence `0` = empty `ACTION_CANCEL` (`FRAME_FLAG_SESSION_START`). The host
  refuses to apply any sequence > 0 until sequence 0 commits and releases any
  residual OS state, and rejects any mid-connection session change. Meanwhile
  Android continuously updates its latest retained contact snapshot while
  offline, queuing it immediately as sequence `1` after the fresh `CANCEL` so a
  still-held finger recovers seamlessly without replaying old transitions.

### 6. Link-Layer and Host Hot-Path Optimizations

- **Zero-allocation native gameplay loop:** `secure_host` decrypts in place into
  a reused 1,200-byte datagram buffer, stores contacts inline (`[Contact; 16]`),
  uses fixed rings for reordering and diagnostics, and reuses lane plans and
  OS event buffers. A global-allocator test (`allocation_check.rs`) verifies
  **zero Rust heap allocations** across 1,023 frames of 16-contact chords,
  slides, cancellations, enabled diagnostics, and encrypted ACKs.
- **Separate directional cipher locks on Android:** `SecureProtocol.Channel`
  uses independent `sendLock` and `receiveLock` monitors so decrypting incoming
  ACKs never blocks encrypting outgoing touch frames.
- **Android 10+ Wi-Fi low-latency lock:** Wi-Fi bindings acquire
  `WIFI_MODE_FULL_LOW_LATENCY` for Pair and Start (including idle rests) and
  release it on close or binding replacement. USB never acquires it.
- **Android input and thread scheduling:** During locked gameplay,
  `MainActivity.dispatchTouchEvent()` routes `MotionEvent` callbacks directly to
  `TrackpadView.dispatchLockedTouch()` using cached layout window offsets
  (bypassing `DecorView`/`ViewGroup` traversal and touch-target allocation).
  `MainActivity` (on play start/resume/focus), the transport writer, and the
  control reader request `THREAD_PRIORITY_URGENT_AUDIO` (`-19`, falling back to
  `-16` then `-8`), the watchdog uses `-8`, and `DiagnosticWorker` runs at
  `THREAD_PRIORITY_LOWEST` (`19`) with a wakeable `100 ms` drain interval and
  per-binding cached `getTrafficClass()`. Touch producers wake the writer with
  `LockSupport.unpark()` outside `queueLock` so the waking writer does not
  immediately contend on the lock, and connected gameplay sockets use
  `DatagramChannel` with direct `ByteBuffer` I/O (~34% faster sends than
  `DatagramSocket`/`DatagramPacket`). On Windows hosts, MMCSS `"Pro Audio"` is
  elevated to `AVRT_PRIORITY_CRITICAL`.
- **DSCP EF (`0xB8`, Expedited Forwarding / voice queue):** Requested best-effort
  on Android v6 sockets (`setTrafficClass(0xB8)`) and Linux v6 host sockets
  (`IP_TOS = 0xB8`). Windows skips both `IP_TOS` (ignored without an admin QoS
  policy) and `qWave` `QOSTrafficTypeVoice` flows (interleaved hardware A/B
  testing showed downlink WMM `AC_VO` marking via `qWave` caused 200+ ms Wi-Fi
  downlink blackouts on consumer AP / Android power-save links).
- **Windows `SIO_UDP_CONNRESET` disabled:** Listener sockets disable WinSock's
  ICMP port-unreachable reset so a transient stray ICMP packet cannot kill an
  active session.

## Trade-Offs and Limits

- **8.333 ms is a design budget, not a universal hardware promise.** Software
  loopback measurements stay well below 8.333 ms even under two-copy loss (~2.5–3.1
  ms; see [Diagnostics and Validation](diagnostics-and-validation.md)), but real
  physical latency still depends on phone touch scan rate, Android OEM
  scheduling, USB RNDIS or Wi-Fi airtime, router/AP WMM behavior, Windows/Linux
  scheduling, and the game engine.
- **Single-copy heartbeats and transport-aware Wi-Fi repair trade-offs:**
  Losing a single heartbeat costs at most 5 ms until repair, or less when a
  selective ACK exposes the hole first (still far below the 32 ms host
  watchdog). On Wi-Fi, repairing gameplay frames at 4.0 ms (while keeping
  immediate Copy 2 at 0 ms and SACK fast repair) cuts spurious Repair #1 sends
  across typical 3.0–4.0 ms local 5 GHz RTTs at the cost of +2.0 ms if both
  immediate copies are simultaneously lost without a later frame triggering
  SACK recovery. USB remains at 2 ms.
- **No dynamic congestion control.** Doritrack relies on small fixed-rate local
  traffic, selective ACKs, and hard 32 ms / 64 ms failure cutoffs rather than
  slowing down rates — because slow rhythm-game input is useless.
- **Legacy v4 differences:** The explicit USB-only legacy mode
  ([`protocol-v4.md`](../legacy/protocol-v4.md)) uses CRC-32 without encryption,
  sends one frame per datagram, sends two copies of every ACK and heartbeat, has
  no selective ACK or `AUTH_ABORT`, and lacks Android 15 `Network.bindSocket`
  support.
