# Problem 5: Diagnostics and Validation — Measuring Latency Without Perturbing It

## The Problem

Rhythm-game latency bugs are notoriously hard to diagnose because the act of
observing them easily corrupts either gameplay or the evidence:

1. **Hot-path telemetry causes the hitches it looks for.** Formatting text,
   allocating JSON, locking mutexes, sorting percentiles, or writing disk logs
   on the receive or send thread injects scheduling spikes right into gameplay.
2. **`RTT / 2` hides asymmetric stalls and clock drift.** Phone and PC monotonic
   clocks have unrelated origins and slightly different rates. Dividing a duplex
   round trip by two fabricates a smooth one-way estimate that masks severe
   forward-only stalls (or ACK-only stalls) and disguises clock uncertainty.
3. **Averages and percentiles hide single-note hitches.** One 25 ms stall during
   a 3-minute song breaks a full combo even when `p99` looks healthy at 1.2 ms.
   Conversely, flat counters ("12 repairs, 1 worst frame") lack the before/after
   timeline needed to tell whether the cause was Android dispatch, Wi-Fi loss,
   an ordering hole, or an OS sink stall.
4. **Accepted-only statistics hide failures, and mixed populations skew results.**
   Counting only successfully committed frames hides drops, discards, and sink
   failures. Mixing historical `MotionEvent` batch samples, heartbeats, or
   retransmitted duplicates into current-event latency or receive cadence
   corrupts both numbers.
5. **Loopback checks get mistaken for universal physical proof.** A 0.03 ms
   software loopback test verifies that host crypto, ordering, and planning stay
   inside budget — it does **not** prove physical phone touch scan rate, Wi-Fi
   airtime, or game-observed timing.

## Constraints

- **Observation only:** Diagnostics must never alter delivery, ACK progress,
  replay timing, watchdogs, pairing, or OS input submission.
- **Zero hot-path allocations, syscalls, formatting, or I/O:** Disabled host
  diagnostics allocate nothing and spawn no worker; enabled diagnostics publish
  fixed-size numeric records only and format/write files exclusively after Stop.
- **Strictly bounded memory and disk:** Saturation drops diagnostic records
  only (never gameplay) and visibly reports incomplete coverage.
- **Privacy by design:** Numeric evidence records never store touch coordinates,
  lane keys, pairing secrets, IP addresses, SSID/BSSID, or location.

## How We Solve It: Schema-2 Diagnostics

### 1. Decoupled Lock-Free Producer Rings and Stop-Only Analysis

```mermaid
flowchart LR
    subgraph HotPath["Live Input Threads (Zero Alloc / Zero I/O)"]
        HP["Native Host Receive Thread"]
        AQ["Android Queue Lock Producers"]
        AW["Android Writer Thread"]
    end

    subgraph Rings["Bounded Numeric Rings (12 x u64 = 96 B/record)"]
        HR["Host SPSC Ring\n16,384 slots (1.5 MiB)\nAcquire/Release, no CAS/mutex"]
        AR1["Android Queue Ring\n8,192 slots (768 KiB)"]
        AR2["Android Writer Ring\n8,192 slots (768 KiB)\n1 CAS at thread start"]
    end

    subgraph Workers["Background Analysis Workers (Lowered Priority, 4 ms Poll)"]
        HW["Host Worker\n2,049-bin log histograms,\nclock-interval model,\n256 x 512 incident store"]
        ADW["Android Worker\n8 metrics, 256 incidents,\n2 s env sampler"]
    end

    subgraph Stopped["Written Only After Stop"]
        HF["host.txt + host.json"]
        AF["android.txt + android.csv\n(.tmp staged, 8-run retention, SAF ZIP)"]
        COR["tools/diagnostic_report.py\nOffline correlated JSON + Markdown"]
    end

    HP --> HR --> HW --> HF
    AQ --> AR1 --> ADW
    AW --> AR2 --> ADW
    ADW --> AF
    HF --> COR
    AF --> COR
```

| Location | Capacity / Bounds | Saturation & Threading Behavior |
|---|---|---|
| **Native producer ring** (`metrics.rs`) | `16,384 × 96 B` (`Event([u64; 12])`) | Lock-free SPSC Acquire/Release; zero CAS, mutex, syscall, wakeup, or heap allocation on `push()`. Overflow drops diagnostic events only and records exact drop count + `[first, last]` local timestamps. |
| **Android producer rings** (`DiagnosticRecorder.java`) | Two `8,192 × 96 B` primitive `long[]` rings (`queue` + `writer`) | `queue` producers reuse the already-held `queueLock`; `writer` uses one startup CAS (`writer.claimed`), never per frame (overlapping reconnect writers increment `writerCoverageUnavailable`). Unauthenticated control drops use an `AtomicLongArray(3)`. |
| **Native & Android workers** | `128`-record rolling history; max `256` incidents × `512` evidence rows (Android total evidence cap `32,768`) | Lowered priority (`THREAD_PRIORITY_LOWEST` / `nice +10` on host; `THREAD_PRIORITY_BACKGROUND` on Android). Polls every `4 ms` (scheduling diagnostics only — never batches or delays gameplay). Drained and written strictly after Stop. |
| **Logarithmic histograms** | `2,049` integer bins per metric (32 subdivisions/octave across full `u64` ns range, exact `0..32` ns) | No ~524 ms clipping. Exact `max_ns`, strict `> budget_ns` count (`8,333,333 ns` default, `--warn-ms` override), and `invalid` count are independent of bins. Quantiles report enclosing intervals; `p99` suppressed below 1,000 samples and `p99.9` below 10,000. No warmup samples are silently discarded. |

### 2. What Latency Means — and Clock-Uncertainty Bounds Instead of `RTT / 2`

Every timestamp is defined at its true measurement boundary:

- **Android attempt time:** Immediately before AEAD encryption; socket return is
  local OS submission, not radio transmission.
- **Host receive time:** Userspace `recv` completion **before** authentication
  and parsing, not NIC arrival. Forward-path bounds therefore include
  encryption, kernel queueing, link transfer, and receive scheduling.
- **Host receive-to-ready:** Authentication, decoding, ordering, and scheduling.
- **Host sink duration:** Lane planning, native OS submission, partial
  acceptance, and retries. (Unchanged frames can commit with zero syscalls.)
- **Android event-to-cumulative-ACK:** Measured purely in the phone's monotonic
  clock — an exact upper bound on OS acceptance plus host feedback return,
  though a high ACK duration alone does not distinguish forward vs return delay.

To bound one-way forward and reverse paths without subtracting unrelated clock
origins or assuming symmetry, the host worker maintains a feasible clock-offset
interval `H - P` (`native-host/src/diagnostics.rs`):

```text
lower = host_control_send  - phone_control_receive - drift_allowance
upper = host_frame_receive - phone_attempt_send    + drift_allowance

forward_bound = host_frame_receive    - phone_attempt_send - [upper, lower]
reverse_bound = phone_control_receive - host_control_send  + [lower, upper]
```

- **Explicit assumptions:** Intersects constraints within a **1 s** window on the
  same session, expanding previous bounds by an assumed **1000 ppm** relative
  clock-rate bound (`elapsed / 1000 + 1 ns`). Control echoes older than **2 s**
  are counted separately (`clock_exchange_stale`). Repeated control echoes are
  excluded from reverse-path distributions. Inconsistent constraints invalidate
  the observation, emit an incident, and reset the interval.
- **Pre-API-34 quantization allowance:** Because wire frames carry no Android
  timestamp-resolution field, host event-to-sink lower bounds conservatively
  subtract `1 ms` (`1_000_000 ns`) plus `phone_age / 1000`.
- **Distinct populations (never mixed):**
  - Current gameplay vs historical `MotionEvent` batch samples vs heartbeats vs
    session-start `CANCEL` vs logical duplicates vs AEAD replays.
  - Event-to-sink outcomes are split into **definite budget violations**,
    **upper bound within budget**, **interval crossing budget (uncertain)**,
    **accepted with unavailable bounds**, and **rejected / sink-failed /
    discarded / unseen-at-host** (kept completely outside healthy latency
    distributions).

### 3. Incident Clustering and Offline Cross-Device Correlation

- **32 ms quiet-window clustering:** Related anomalies stay in one incident
  until `32 ms` pass with no new anomaly and no open ordering hole. Each
  incident preserves up to 128 preceding records plus surrounding evidence (up
  to 512 rows), causal stage tags, affected frame keys, and source-local
  timestamps.
- **Long-reconnect linking:** Recovery after a failure that outlasts the 32 ms
  quiet window links back to the original failed-boundary incident, separately
  marking the fresh-session `CANCEL` commit, first resumed OS commit, and
  reconstructed contact snapshot.
- **Offline join (`tools/diagnostic_report.py`):** Reads stopped host JSON and
  Android ZIP/CSV/TXT reports locally (64 MiB and 300,000-event bounds; reads
  ZIPs in memory with no extraction and no upload):
  - Normalizes signed Java 64-bit session/sequence IDs to unsigned `u64` and
    joins strictly on `(session, sequence)`.
  - Identifies the winning copy (`first`, `redundant`, or `repair`) **only** when
    exactly one Android attempt (`kind=21`) has `encryption_start == host
    winning_send`, labeling coarse-clock ties `"ambiguous timestamp"`.
  - Separates callback-to-queue, queue-to-first-selection, first-selection-to-send
    and winning seal/send time. The Android summary reports
    `current_callback_to_queue_ns` for current gameplay samples and
    `acked_current_queue_to_first_selection_ns` for those retired by an ACK.
    Queue time is captured under the lock before serialization, so the second
    interval includes framing and scheduling. It cannot isolate CPU wake time.
  - Flags copies of one frame whose Android attempts started at least 10 ms
    apart but whose host reads were less than 1 ms apart. This compares two
    local intervals. Sender work, transit and host scheduling can all contribute.
  - Merges cross-device incidents **only** when non-zero sessions match and
    affected sequence ranges overlap (never on shared pre-context alone).
  - Never labels missing host evidence as "packet loss"; distinguishes OS
    accepted, OS sink failed, sender ACK confirming prior acceptance, host
    committed despite sender discard (feedback trouble), and unknown bounded
    evidence.

### 4. Environment Readback and Explicit Coverage Limits

Both sides capture supporting environment state off the hot path (host at setup
and stop; Android every 2 seconds on the background worker, opening one
edge-triggered incident only when a new constraint appears):

- **Windows host readback:** Process priority class, input-thread priority,
  `mmcss_pro_audio_granted`, `ProcessPowerThrottling` control/state masks,
  `timer_period_1ms_granted`, and 3-sample `socket_1ms_timeout_us` probe.
  Thermal, NIC RSSI, and DSCP (`not_requested`) are explicitly labeled
  unavailable/unrequested.
- **Linux host readback:** `socket_1ms_timeout_us`, `dscp=ef_requested_v5` (for
  v6 `IP_TOS=0xB8`); priority readback, thermal, and NIC RSSI are explicitly
  labeled unavailable.
- **Android readback:** Thermal status (API 29+), power-save mode, interactive
  screen state, foreground importance, `WifiLock.isHeld()` (on Wi-Fi; `-1` on
  USB), selected-network RSSI and frequency (API 29+ `WifiInfo`, single link on
  MLO), `elapsedRealtimeNanos - nanoTime` suspend-clock delta, socket
  `getTrafficClass()` readback (`0xB8` requested), SDK version, and
  `MotionEvent` precision (`1 ns` on API 34+, `1,000,000 ns` below).
- **What cannot be verified automatically:** Game polling/recognition, display
  latency, AP WMM / QoS enforcement, hidden radio/driver queues, or whether
  `WifiLock.isHeld()` actually changed firmware radio policy. Environmental
  coincidence is supporting evidence, not automatic root-cause proof.

### 5. Numeric Evidence Schema Reference

Every diagnostic record holds 12 integers: `kind, local_ns, session, sequence,
a, b, c, d, e, f, g, h`. Host frame flags are `gameplay=1`, `historical=2`,
`heartbeat=4`, `session_start=8`.

| Kind | Owner | Payload fields (`a..h`) |
|---:|---|---|
| `1` / `13` | Host unique / logical duplicate | `event`, `callback`, `winning_send`, `echoed_host_send`, `phone_control_receive`, `sample_flags`, `action`, `contact_count` |
| `2` / `8` | Host accepted / sink failed | `ready_time`, `retry_count`, numeric OS error (`-1` if unavailable) |
| `3` | Host ordering hole | `expected_sequence`, `distance` |
| `4` | Host rejected / abandoned | Rejected frame evidence (use original kind-1 record for receive timing) |
| `5` / `10` | Host boundary / connection begin | `failed` flag on boundary |
| `6` | Host ACK submission | `duration`, `advanced` flag, `failed` flag, `submission_start` |
| `9` | Host ingress discard | Reason: `1` peer/interface, `2` AEAD replay, `3` bad tag, `4` header/connection |
| `11` / `12` | Host cancellation / watchdog | Release `duration` + OS error / watchdog reason |
| `20` | Android queued | `event`, `callback`, `sample_flags`, `pending_depth`, `window` |
| `21` | Android actual attempt | `encryption_start`, `queued_time`, `attempt_ordinal`, `failed` flag, `socket_return`, `repair_lateness`, `selection_time`, `wire_flags` |
| `22` | Android ACK decision | Progress (`0` repeat, `1` advance, `2` invalid future), `previous_progress_time`, `depth`, `oldest_queue_time`, `window`, `host_control_send` |
| `23` / `24` | Android retired / discarded | `queue_time`, `event`, `callback`, `sample_flags`, `first_selection`, `total_selections`, `pending_depth`, `cumulative_ack` |
| `25` | Android not queued | `event`, `historical` flag, reason (`1` inactive/boundary, `2` overflow), optional `depth`, `window` (sequence unassigned) |
| `26` | Android boundary | `failed` flag, `pending_count`, failure class (`0` unspecified, `1` timeout, `2` IO, `3` other) |
| `27` | Android environment | `thermal`, `power_save`, `interactive`, `foreground`, `wifi_lock_held`, `rssi_dbm`, `freq_mhz`, `elapsed_minus_mono_ns` |
| `28` / `29` | Android control drop / watchdog | Drop category (`0` tag, `1` replay, `2` malformed) + count / reason (`1` ACK timeout, `2` backlog age, `3` overflow, `4` idle expiry), `last_progress`, `depth`, `oldest_queue`, `window` |

Legacy USB v4 uses the host schema-2 report path (including parser discard
counters), but Android sender telemetry covers only the authenticated protocol;
do not interpret a v4 report as having phone-side coverage.

## Validation Methodology and Measured Evidence

### 1. Automated Verification Layers

- **Native Rust (`native-host`):** Unit and integration suites cover protocol v6
  and v4 framing, frozen Noise XX/IK/SAS/AEAD interoperability vectors, replay
  rejection, six-lane slide/chord/ref-count/re-press-spacer semantics, Linux
  `uinput` odd short-write recovery, Windows route-policy subset/MAC-rotation
  recovery, schema-2 diagnostics and SPSC wrap/saturation, and **zero gameplay
  heap allocations** (`allocation_check.rs`, 1,023 full-load frames on Windows
  and Linux).
- **Android (`android-app`):** JVM tests verify `SendQueue` priority/packing/2 ms
  repair/selective ACK, `ThumbTransform` midpoint symmetry, `SecureProtocol`
  interoperability against published Rust bytes, `NetworkBinding` Android 15+
  USB rules, and `DiagnosticRecorder` SPSC integrity. Device instrumentation
  tests verify real Android Keystore Cipher-generated IV round-trips and real
  `WIFI_MODE_FULL_LOW_LATENCY` lock lifecycle.
- **Launcher (`tauri-launcher`) & Tools (`tools/`):** Frontend state-machine and
  tether-policy tests, launcher Rust tests + strict Clippy, and Python offline
  correlator tests (including signed-ID normalization and coarse-clock tie
  handling).

### 2. Production Loopback Latency Benchmark (`protocol-v6`)

The ignored `secure_host::gameplay_tests::production_loopback_latency` test
measures the **full production path** starting before payload construction and
encryption, through real UDP sockets, real AEAD authentication, decoding,
`OrderedFrames`, six-lane planning, native event encoding, optional schema-2
diagnostics, and encrypted ACK generation. Only final OS submission is simulated
so tests do not type into other windows.

Latest Windows optimized loopback run (2026-11-20 latency-audit follow-up on
`protocol-v6`, **160 samples per cell including all startup samples**; observed
ranks, not population confidence intervals):

| Delivery scenario | Diagnostics | Median (ms) | Observed 99% rank (ms) | Maximum (ms) | Budget (8.333 ms) |
|---|---|---:|---:|---:|---|
| Healthy | off / on | 0.027 / 0.035 | 0.051 / 0.089 | 0.065 / 0.178 | Pass |
| Corrupt first copy | off / on | 0.028 / 0.043 | 0.147 / 0.099 | 0.241 / 0.108 | Pass |
| First copy lost | off / on | 0.030 / 0.035 | 0.141 / 0.387 | 0.567 / 0.433 | Pass |
| Both immediate copies lost (2 ms repair) | off / on | 2.510 / 2.517 | 2.911 / 2.789 | 3.133 / 2.955 | Pass |

The separate legacy v4 loopback fault check (`network::tests::loopback_fault_recovery_stays_inside_one_120_hz_frame`)
measured **0.0215 ms** corrupt-plus-redundant, **0.0084 ms** one-copy-loss, and
**2.0676 ms** both-copy-loss.

Earlier baseline runs on Debian WSL (v5 production loopback, simulated `uinput`)
similarly stayed inside budget (0.104 ms healthy max, 2.678 ms both-copy-loss
max).

Re-run locally without competing builds:

```sh
cargo test --release --manifest-path native-host/Cargo.toml --lib \
  secure_host::gameplay_tests::production_loopback_latency \
  -- --ignored --exact --nocapture --test-threads=1

cargo test --release --manifest-path native-host/Cargo.toml --lib \
  network::tests::loopback_fault_recovery_stays_inside_one_120_hz_frame \
  -- --ignored --exact --nocapture --test-threads=1
```

### 3. Required Physical Hardware Validation (Before Release Claims)

Software loopback checks **never** substitute for physical testing. Before
claiming hardware latency or shipping a stable release, validate on real
phone/cable/PC and phone/router/PC setups:

- Android device instrumentation (`./gradlew connectedDebugAndroidTest` for
  Keystore and `WifiLock`).
- Stationary holds, rapid same-finger and alternating-finger taps (with and
  without beta 2 ms re-press spacing), historical slide bursts, full-width
  slides across the thumb gap, and multi-finger chords.
- Sustained Wi-Fi congestion, directional packet/ACK loss, clean reconnect
  during active holds, screen/foreground transitions, battery saver, and thermal
  throttling.
- Windows MMCSS `Pro Audio` effect under real 3D game CPU/GPU load, plus direct
  in-game observation of tap/slide recognition.
- Correlated stopped host + Android reports via `tools/diagnostic_report.py`
  (see the [Diagnostics Guide](../guides/diagnostics.md)).
