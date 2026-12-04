# Problem 1: Input Semantics — Preserving Rhythm-Game Touch Play on PC

## The Problem

*hololive Dreams (holodori)* is designed around spatial mobile multi-touch
charts: quick taps, sustained holds, fast cross-lane slides, multi-finger
chords, and rapid same-lane re-taps. Community feedback on the Steam PC release
consistently highlights that standard desktop keyboard controls flatten those
gestures into wide static key zones.

Turning an Android touchscreen into a PC six-lane keyboard controller looks
simple on the surface — "send the key under the finger" — until you play an
actual chart. Naive touch-to-key bridges fail in at least seven distinct ways:

1. **Android touch batching hides fast slides.** Between display frames, Android
   bundles intermediate touch coordinates inside `MotionEvent` history rather
   than firing separate callbacks. Reading only the latest coordinate teleports
   across lanes and drops slide checkpoints.
2. **Coarse coordinate jumps open no-key gaps.** Even with full history, a fast
   swipe can jump from lane 1 straight to lane 4. Releasing lane 1 before
   pressing lanes 2, 3, and 4 drops a moving hold.
3. **Multi-finger chords collide on shared lanes.** If finger A holds lane 3
   while finger B taps or slides through lane 3, a naive boolean key map
   releases lane 3 when finger B lifts — breaking finger A's hold.
4. **Edge drift drops outer-lane holds.** Players routinely drift slightly
   outside the painted play rectangle during intense charts. Treating
   out-of-bounds movement as a lift kills outer holds.
5. **Ergonomic thumb play splits the physical surface.** Playing with thumbs on
   a landscape phone is uncomfortable when all six lanes sit tightly together,
   yet splitting them into two three-lane clusters creates a dead center gap
   that can break cross-center slides or shift the lane 3/4 boundary
   asymmetrically.
6. **OS submission order does not guarantee game recognition.** When a burst is
   repaired over UDP, or when two fingers alternate on one lane, a key-up and
   key-down can reach Windows microseconds apart. A state-polling game engine
   only sees "still pressed" and misses the second note. Likewise, a second
   finger landing on an already-held lane produces only a repeat key-down unless
   split cleanly.
7. **System gestures, low refresh rates, and live UI redraws steal playability.**
   Android's back-swipe edge gestures can interrupt outer-lane slides, 60 Hz
   display modes add touch-to-callback jitter, and redrawing touch feedback on
   the UI thread competes directly with frame capture.

## Constraints

- **Keyboard mode (`S D F J K L`, configurable to 1–16 unique ASCII alphanumeric
  keys) is the live gameplay baseline** on both Windows and Linux.
- **No game hooking or memory access.** All input must pass through ordinary OS
  APIs (`SendInput` on Windows, `/dev/uinput` on Linux, or `InjectTouchInput` in
  the Windows-only touch proof of concept).
- **Zero per-touch allocations and zero hot-path rendering** on both Android and
  the Rust host.
- **Bounded latency within one 8.333 ms (120 Hz) frame.** Any input shaping must
  never buffer for a full game frame or hold back slides.

## How We Solve It

### 1. Android Capture: Unbuffered History, Zero Allocations, Renderless Play

In [`TrackpadView.java`](../../android-app/app/src/main/java/dev/holodori/trackpad/TrackpadView.java)
and [`MainActivity.java`](../../android-app/app/src/main/java/dev/holodori/trackpad/MainActivity.java):

- **Unbuffered dispatch:** On Android 11+ (API 30+), `TrackpadView` requests
  `requestUnbufferedDispatch(InputDevice.SOURCE_CLASS_POINTER)` on window attach
  so Android delivers touch events immediately instead of holding them until the
  next VSync frame. On API 23–29, it calls `requestUnbufferedDispatch(event)` on
  every `ACTION_DOWN`.
- **Chronological history before current sample:** On every locked `ACTION_MOVE`
  with at least one captured pointer, `sendMoveFrames()` iterates
  `historyIndex = 0 .. event.getHistorySize() - 1` first (marking each with
  `FRAME_FLAG_HISTORICAL = 0x04` and `moreFollow = true`), then emits the
  current sample (`moreFollow = false`). Passing `moreFollow` lets
  `SecureTransport` enqueue every sample of one `MotionEvent` before waking the
  writer thread once, so they pack cleanly into one datagram without adding any
  wait.
- **High-resolution timestamps:** On Android 14+ (API 34+), `TrackpadView` reads
  `getEventTimeNanos()` / `getHistoricalEventTimeNanos()`. Earlier Android
  versions fall back to millisecond `getEventTime() * 1_000_000L` (explicitly
  accounted for in [diagnostics](diagnostics-and-validation.md)).
- **Preallocated capture arrays:** `TrackpadView` reuses fixed 16-contact arrays
  and a 256-byte `pointerDisposition` table (`POINTER_NONE`, `POINTER_CAPTURED`,
  `POINTER_IGNORED`) — zero objects allocated during play.
- **Renderless locked play:** While unlocked, the user can drag, resize, and
  rotate the play rectangle with corner/side handles; starting any edit emits an
  explicit `ACTION_CANCEL` boundary. Once locked, `onDraw()` renders **only the
  unlock button** and touch events never trigger `invalidate()`.
- **Window tuning for play:** `MainActivity` sets the UI thread to
  `THREAD_PRIORITY_URGENT_DISPLAY`, keeps the screen on in sticky immersive
  fullscreen, selects the highest refresh-rate display mode at the current
  physical resolution (`preferredDisplayModeId`) when play starts, and on
  Android 10+ (API 29+) excludes the entire locked play view from system edge
  gestures via `setSystemGestureExclusionRects()`.

### 2. Complete Contact Snapshots and Edge Clamping

Rather than sending fragile delta events ("finger 2 entered lane 4"), every
frame carries the **complete simultaneous snapshot** of up to 16 active contacts
(`pointer_id`, `flags`, normalized `x`, `y`, `pressure`, `touch_major`).

- When a captured finger drifts outside the painted play rectangle, Android
  clears `CONTACT_FLAG_INSIDE (0x01)` but **keeps `CONTACT_FLAG_TIP (0x02)` set**
  and continues transmitting un-clamped signed fixed-point coordinates
  (`x * 10,000` in `i16`, spanning `-3.2768 .. +3.2767`).
- On the host, [`KeyboardSink`](../../native-host/src/keyboard/mod.rs) treats
  any contact with `CONTACT_FLAG_TIP` as active regardless of
  `CONTACT_FLAG_INSIDE`, clamping `x` to `[0.0, 1.0]` via:
  ```text
  lane = min(floor(clamp(x, 0.0, 1.0) * lane_count), lane_count - 1)
  ```
- A drifting finger therefore stays locked onto the leftmost or rightmost edge
  lane until it physically lifts (`TIP` cleared) or disappears from the
  snapshot.
- Complete snapshots also make disconnect recovery trivial: after a fresh
  session-start `CANCEL`, a single full-state snapshot restores every still-held
  finger without replaying stale movements.

### 3. Thumb Mode: Two Physical Clusters, One Continuous Six-Lane Surface

[`ThumbTransform.java`](../../android-app/app/src/main/java/dev/holodori/trackpad/ThumbTransform.java)
lives entirely on Android — the wire protocol and host always see one standard
six-lane logical surface `[0.0, 1.0]`.

```mermaid
flowchart LR
    P1["Left Cluster\nphysical X in 0 .. leftEnd\n(lanes 1, 2, 3)"]
    PG["Center Gap\nphysical X in leftEnd .. rightStart\n(width 4%..30%, default 14%)"]
    P2["Right Cluster\nphysical X in rightStart .. 1\n(lanes 4, 5, 6)"]

    L1["Logical 0.000 .. 0.499\n(lanes 1-3)"]
    LG["Logical Bridge 0.499 .. 0.501\n(midpoint 0.500 = lane 3/4 boundary)"]
    L2["Logical 0.501 .. 1.000\n(lanes 4-6)"]

    P1 --> L1
    PG -- "New DOWN: ignored\nCaptured slide: linear bridge" --> LG
    P2 --> L2
```

- **Uncaptured gap rejection:** A fresh `ACTION_DOWN` / `ACTION_POINTER_DOWN`
  strictly inside `(leftEnd, rightStart)` is marked `POINTER_IGNORED` and emits
  no gameplay contact until that pointer lifts.
- **Symmetric midpoint bridge for captured crossings:** Once captured in either
  cluster, every historical and current sample passes through
  `ThumbTransform.mapCapturedX(physicalX, gap)`:
  - `[0, leftEnd]` maps linearly to `[0, 0.499]`;
  - `(leftEnd, rightStart)` compresses linearly into `[0.499, 0.501]`;
  - `[rightStart, 1]` maps linearly to `[0.501, 1]`.
- Because `mapCapturedX` is continuous, strictly increasing, and maps physical
  `0.5` to exact logical `0.5`, sliding lane 3 -> 4 and lane 4 -> 3 both switch
  at the exact physical midpoint of the gap (even after `10,000x` `i16`
  quantization).
- Both `TrackpadView` and `PairingLaneView` use the same split geometry so lane
  numbers match during pairing and gameplay. Toggling thumb mode or gap width is
  only allowed while unlocked and emits `ACTION_CANCEL` before applying.

### 4. Host Six-Lane Planner: Reference Counting, Slide Interpolation, and Retries

[`native-host/src/keyboard/mod.rs`](../../native-host/src/keyboard/mod.rs)
separates pure, allocation-free lane planning (`plan_into`) from OS submission:

- **Two-pass action-pointer ordering:** Processes `frame.action_pointer_id`
  first, then all remaining contacts in frame order, then releases any
  previously owned pointer omitted from the complete snapshot — without sorting
  or allocating.
- **Per-lane reference counts (`lane_holds: Vec<u16>`):** Pressing a lane
  emits key-down only on `0 -> 1`; releasing emits key-up only on `1 -> 0`. One
  finger lifting never drops another finger's hold on the same lane.
- **No-gap slide interpolation (`move_pointer`):** If a pointer jumps from lane
  `current` to `destination`, the planner walks one lane at a time (`+1` or
  `-1`), calling **press `next` before release `current`** at every step. Even a
  single-sample jump from lane 1 to lane 6 emits `D↓ S↑ F↓ D↑ J↓ F↑ K↓ J↑ L↓ K↑`
  in one ordered batch with zero no-key gap.
- **Ownership-transfer continuity:** If one finger leaves a lane in the exact
  same frame another finger enters it (`before > 0 && after > 0`), transient
  UP/DOWN pairs caused by pointer iteration order are filtered out so the key
  remains continuously held.
- **Second-finger landing on a held lane:** When a new pointer lands via
  `ACTION_DOWN` on a lane already held by another finger:
  - **Default mode:** Emits a repeat `down: true` without synthesizing a key-up
    so the original hold is undisturbed.
  - **With re-press spacing (`--repress-gap-ms`):** Emits `down: false` followed
    by `down: true` so the spacer creates a clean release-then-press edge.
- **Partial-prefix submission retry (`PendingFrame`):** Preallocated to
  `MAX_CONTACTS * (2 * lanes + 1)` (208 changes for 6 lanes). If the OS accepts
  only `k` of `n` events, `KeyboardSink` updates `pressed` for the accepted
  prefix, withholds state commit, and returns an error so `commit_ready()`
  retries **only the remaining suffix** (`changes[k..]`) without duplicating
  already-submitted edges or advancing the protocol ACK. Unchanged frames commit
  with zero OS syscalls.

### 5. Same-Lane Re-Press Spacing (`RepressSpacer`, Beta)

Enabled via **Preferences -> Separate fast same-lane taps (beta)**
(`--repress-gap-ms 2`, CLI accepts `1` or `2` ms):

```mermaid
sequenceDiagram
    participant F as Ordered Touch Frames
    participant S as RepressSpacer (gap = 2 ms)
    participant OS as Windows SendInput / Linux uinput

    Note over F,OS: Example A: Repaired burst arrives with tap DOWN + UP in same instant
    F->>S: Lane 2 DOWN (touch=true), Lane 2 UP
    S->>OS: t = 0 ms: Lane 2 DOWN
    Note over S: UP trails finger-down press by 2 ms
    S->>OS: t = 2 ms: Lane 2 UP

    Note over F,OS: Example B: Second finger lands on already-held Lane 2
    F->>S: Lane 2 UP, Lane 2 DOWN (touch=true)
    S->>OS: t = 0 ms: Lane 2 UP
    Note over S: Re-press waits 2 ms so polling game sees release
    S->>OS: t = 2 ms: Lane 2 DOWN
```

- **What gets spaced:** `needs_gap(previous_spaced, previous_touch, next)`
  enforces the fixed 1–2 ms separation whenever an edge is a re-press
  (`next.down`), follows an already-spaced edge, or releases a finger-down press
  (keeping a repaired single-burst tap visible to the game).
- **What stays unspaced:** Cross-lane taps and slide lane transitions
  (`touch = false`) emit immediately. Moreover, in `flush()`, a release never
  overtakes an earlier waiting press (`!press_waiting`), preserving the no-gap
  slide invariant.
- **Bounded delay and zero allocation:** Each lane buffers at most
  `MAX_WAITING_EDGES = 3` edges (preallocated `3 * lanes`). A 4th opposite edge
  cancels the newest waiting edge rather than growing the queue or adding
  unbounded lag. If an OS wakeup runs slightly late, remaining spaced followers
  push their deadline to `now + gap` so they never collapse onto the emitted
  edge.
- **Waking without spinning:** In protocol v6, `deferred_read_timeout()` trims
  the UDP socket timeout to the ceiling millisecond of `spacer.next_deadline()`
  (clamped to `1..4 ms`) so deferred edges flush promptly without busy-waiting.

### 6. Why the Pressure Filter Was Removed

Earlier v0.5.1 builds included an optional Android pressure calibration filter
using contact flag `0x04` (`CONTACT_FLAG_KEY_SUPPRESSED`) to ignore light
brushes. During the v0.6 latency audit it was removed completely:

- Holding back admission until pressure crosses a threshold can **only delay a
  key press or drop a light tap** — both directly harmful in rhythm games.
- Many Android touchscreens report constant or coarse pressure values, making
  brush/tap separation unreliable across hardware.
- **Backward compatibility:** Current Android builds never set `0x04`. Current
  hosts accept `0x04` and ignore it (treating every touching contact as keyboard
  input immediately) so phones running v0.6.0-alpha2 or earlier still connect,
  while continuing to reject all other undefined contact bits.

### 7. Windows Touch Injection Proof of Concept (`--mode touch`)

[`native-host/src/touch.rs`](../../native-host/src/touch.rs) maps the same
ordered `TouchFrame` stream onto Win32 `InitializeTouchInjection(16,
TOUCH_FEEDBACK_NONE)` / `InjectTouchInput` targeting a window rectangle
(defaulting to the sibling `holodori-touch-probe.exe` `WM_POINTER` receiver,
smoketested by `holodori-touch-smoke.exe`). It retries `ERROR_NOT_READY` for up
to 3 ms, injects an intermediate `UPDATE` if `ACTION_UP` moves coordinates, and
cancels active pointers on `Drop`. It remains a Windows-only diagnostic and
proof of concept, not the current gameplay baseline.

## Trade-Offs and Limits

- **OS acceptance is not game recognition.** Doritrack verifies that Windows
  `SendInput` or Linux `uinput` accepted the ordered events, not that the game's
  polling loop sampled every rapid transition.
- **Fixed 2 ms re-press spacing is a deliberate compromise.** Waiting an entire
  16.67 ms (60 Hz) or 8.333 ms (120 Hz) game frame would violate the latency
  budget; a 2 ms gap keeps re-taps separated across microsecond bursts while
  staying well inside one frame, though a low-FPS game can still occasionally
  miss a 2 ms release.
- **Same-lane overlapping fingers remain a physical-to-keyboard mismatch.** On a
  real touchscreen, two fingers on one lane are two distinct touch IDs; on a
  keyboard, there is only one scan code per lane, so default mode preserves the
  existing hold (repeat down) while beta spacing briefly releases and re-presses
  at the cost of a 2 ms interruption to the hold.
- **Thumb-mode cluster edges narrow lane 3/4 slightly.** Compressing the gap
  into `[0.499, 0.501]` shifts lane 3's right edge from `0.500` to `0.499` (a
  ~0.6% width difference), an imperceptible trade-off for symmetric bidirectional
  midpoint switching.
