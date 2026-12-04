# Diagnostics Guide

Doritrack's schema-2 diagnostics record timing distributions, directional
clock-uncertainty bounds, environment readback, and clustered hitch incidents
**without affecting live gameplay** — files are formatted and written only after
you press **Stop**.

For the full engineering design, clock-uncertainty math, memory bounds, and
12-column record schema, see
[Diagnostics and Validation](../engineering/diagnostics-and-validation.md).

## 1. Capturing Reports

### On the PC

1. Open **Preferences** in the desktop launcher (before clicking **Start**).
2. Enable **Save a latency report when stopping** (off by default).
   - If running `holodori-native-host` directly from the CLI, pass `--metrics`
     (and optionally `--metrics-file PATH` and `--warn-ms MS`, default `8.333`).
3. Play normally, then click **Stop**.
4. Open **Preferences -> Open report folder** to find the paired report files:
   - `holodori-metrics-<timestamp>.txt` (human-readable summary)
   - `holodori-metrics-<timestamp>.json` (schema-2 machine data for correlation)

Default host report locations (preserved across app updates):

| Distribution | Report directory |
|---|---|
| Windows portable ZIP | `%LOCALAPPDATA%\Doritrack\Logs` |
| Windows Microsoft Store (MSIX) | `%LOCALAPPDATA%\Packages\<PackageFamilyName>\LocalState\Logs` |
| Linux | `$XDG_STATE_HOME/holodori/logs` (fallback `~/.local/state/holodori/logs`) |

> Copy Microsoft Store reports elsewhere before an app reset or uninstall if you
> want to keep them.

### On Android (optional, recommended for full correlation)

Android sender diagnostics capture queue admission, actual encryption/send
attempts, repair lateness, ACK progression, discards, and Wi-Fi/thermal/power
state on the authenticated protocol (v6).

1. Before tapping **Start**, open **Preferences** in Doritrack on the phone.
2. Enable **Diagnostics** (off by default).
3. Play normally, then stop the session and give Android a moment to finish
   writing the stopped report.
4. Open **Preferences -> Diagnostic reports -> Export** and pick a destination
   to save `doritrack-android-diagnostics.zip`.

Android stores reports privately (`android-<epochMs>.txt` and `.csv`), retains
the last **8 runs** automatically, and never uploads anything.

> Legacy **Protocol v4** sessions still write host schema-2 reports, but Android
> sender telemetry only covers the authenticated protocol.

## 2. Correlating PC and Phone Reports Offline

Use [`tools/diagnostic_report.py`](../../tools/diagnostic_report.py) (also
included in release bundles under `tools/`) to join stopped host and phone
reports offline with Python 3 (standard library only, no network access):

```powershell
python tools/diagnostic_report.py `
  --host path\to\holodori-metrics-12345.json `
  --android path\to\doritrack-android-diagnostics.zip `
  --output build\joined.json
```

On Linux / macOS:

```sh
python3 tools/diagnostic_report.py \
  --host path/to/holodori-metrics-12345.json \
  --android path/to/doritrack-android-diagnostics.zip \
  --output build/joined.json
```

- Writes both `build/joined.json` and a human-readable `build/joined.md` next to
  it.
- Accepts multiple `--host` `.json` files and multiple `--android` `.zip`,
  `.csv`, or `.txt` files. When passing a standalone `.csv`, its sibling `.txt`
  file is loaded automatically for whole-run summary counts.
- Reads ZIP archives strictly in memory (up to 64 MiB / 300,000 events) without
  extracting files to disk.

## 3. Reading a Report Accurately

Keep these key distinctions in mind when interpreting results:

- **No `RTT / 2` point estimates:** Forward and reverse transport timing are
  shown as **lower/upper bounds** derived from a feasible clock-offset interval
  (assuming up to 1000 ppm relative clock drift). Wide bounds mean uncertainty,
  not necessarily high latency.
- **Populations stay separate:** Current touch samples, historical `MotionEvent`
  batch samples, 8 ms hold heartbeats, session-start `CANCEL` frames, logical
  duplicates, and failed/discarded frames each have their own counts and
  distributions.
- **Budget threshold:** The default warning budget is **8.333 ms** (one 120 Hz
  frame). Reports separate *definite* violations, *within-budget* upper bounds,
  *uncertain* intervals crossing 8.333 ms, and *unmeasurable* frames.
- **Percentiles require sample support:** `p99` is suppressed below 1,000
  samples and `p99.9` below 10,000. Single-frame hitches are captured in the
  **incidents** section (clustered with a 32 ms quiet window and up to 128
  preceding context records).
- **Missing evidence is not automatic packet loss:** Bounded incident retention
  or diagnostic ring overflow (visibly reported as dropped records) can omit
  healthy or saturated frames. Similarly, a frame committed on the host but
  discarded on Android indicates **ACK/feedback trouble**, not a dropped note.
- **OS acceptance is not game recognition:** Host sink timing ends when Windows
  `SendInput` or Linux `uinput` accepts the events; it cannot see the game's
  internal polling or display pipeline.
- **Privacy:** Numeric traces never record touch coordinates, lane keys, pairing
  secrets, IP addresses, SSID/BSSID, or location. Still review text summaries
  before posting them publicly on GitHub Issues.

## 4. Synthetic Example Reports

These fixtures are generated through the real production Rust and Android
analyzers (they are deterministic synthetic scenarios, not physical hardware
measurements):

- **Healthy session:**
  [Host text](../diagnostic-examples/healthy-host.txt) ·
  [Android text](../diagnostic-examples/healthy-android.txt) ·
  [Correlated Markdown](../diagnostic-examples/healthy-correlated.md)
- **Degraded session** (includes a 2 ms repair, an ordering hole, an aged
  sample, an OS sink failure, a 64 ms sender discard, and fresh-session `CANCEL`
  + snapshot recovery):
  [Host text](../diagnostic-examples/degraded-host.txt) ·
  [Android text](../diagnostic-examples/degraded-android.txt) ·
  [Correlated Markdown](../diagnostic-examples/degraded-correlated.md)

Regenerate all fixtures from the repository root:

```powershell
python tools/generate_diagnostic_examples.py --java-home .android-sdk/jdk17/jdk-17.0.20+8
```
