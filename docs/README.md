# Doritrack Documentation

Doritrack turns an Android phone into a low-latency, six-lane multi-touch
controller for [hololive Dreams (holodori)](https://store.steampowered.com/app/4282500/hololive_Dreams/)
on Windows and Linux.

> **Branch baseline:** Documentation in this repository describes the current
> **v0.6 (`protocol-v6`)** working tree. The latest published stable GitHub
> release is **v0.5.2** (protocol v5); see the [root README](../README.md) for
> download links and upgrade notes.

## Reading Paths

- **Players:** Start with the [README](../README.md) ([日本語](../README.ja.md)),
  [Linux Setup Guide](guides/linux-setup.md) if you are on Linux, and the
  [Diagnostics Guide](guides/diagnostics.md) if you are troubleshooting hitches
  or latency.
- **Engineers & reviewers:** Read [System Architecture](architecture.md) first,
  then work through the five problem-to-solution engineering chapters below.
- **Protocol implementers:** Read the normative
  [Protocol v6 Specification](protocol/v6.md) alongside its frozen
  [Protocol v6 Test Vectors](protocol/v6-test-vectors.md).
- **Release & packaging maintainers:** See the [Android App Guide](../android-app/README.md),
  [Packaging Guide](../packaging/README.md),
  [Android Release Signing](../packaging/ANDROID_SIGNING.md),
  [Microsoft Store MSIX](../packaging/MICROSOFT_STORE.md), and
  [App Icons](../assets/icons/README.md).

## Problem-to-Solution Engineering Handbook

Every subsystem in Doritrack exists to solve a specific failure mode of turning
a phone into a rhythm-game input device within one 120 Hz frame (**8.333 ms**).
Each engineering chapter is structured as **Problem -> Constraints -> Design ->
Trade-offs and Limits**:

| Problem domain | Core question solved | Document |
|---|---|---|
| **1. Input semantics** | How do multi-touch taps, holds, chords, slides, edge drifts, thumb splits, and fast same-lane re-taps become faithful OS key/touch input? | [Input Semantics](engineering/input-semantics.md) |
| **2. Transport & latency** | How do we get lossless, ordered, sub-8.333 ms delivery and clean disconnect recovery over USB and Wi-Fi UDP without TCP stalls or late-note replays? | [Transport and Latency](engineering/transport-and-latency.md) |
| **3. Security & pairing** | How do we authenticate and encrypt local input without passwords, cloud services, broadcast tracking IDs, or silent protocol downgrades? | [Security and Pairing](engineering/security-and-pairing.md) |
| **4. Host OS & tethering** | How do we deliver keys into elevated games, protect scheduling from jitter, and keep USB tethering off the PC's internet with crash-safe recovery? | [Host OS and Tethering](engineering/host-os-and-tethering.md) |
| **5. Diagnostics & validation** | How do we measure directional latency bounds and capture hitch context with zero hot-path overhead — and validate honestly without overselling loopback results? | [Diagnostics and Validation](engineering/diagnostics-and-validation.md) |

## Complete Document Index

### User & Platform Guides
- [README](../README.md) — Overview, v0.5.2 downloads, quick start, options, and troubleshooting.
- [README (日本語)](../README.ja.md) — Japanese player guide.
- [Linux Setup Guide](guides/linux-setup.md) — `uinput` udev rules, firewall, NetworkManager tether isolation, graphics workarounds, and Linux troubleshooting.
- [Diagnostics Guide](guides/diagnostics.md) — Capturing, exporting, and offline-correlating schema-2 reports, with synthetic [healthy](diagnostic-examples/healthy-correlated.md) and [degraded](diagnostic-examples/degraded-correlated.md) examples.
- [Privacy Policy](../PRIVACY.md) — Local-only data handling and retention practices.

### Architecture & Engineering
- [System Architecture](architecture.md) — End-to-end data flow, component boundaries, invariants, and source layout.
- [Input Semantics](engineering/input-semantics.md)
- [Transport and Latency](engineering/transport-and-latency.md)
- [Security and Pairing](engineering/security-and-pairing.md)
- [Host OS and Tethering](engineering/host-os-and-tethering.md)
- [Diagnostics and Validation](engineering/diagnostics-and-validation.md)

### Protocol Specifications
- [Protocol v6 Specification](protocol/v6.md) — Normative specification for Doritrack v0.6+.
- [Protocol v6 Test Vectors](protocol/v6-test-vectors.md) — Frozen Rust/Android cryptographic and wire test vectors.

### Legacy & Historical Protocol References
- [Protocol v5 Specification](legacy/protocol-v5.md) — Exact reference for published v0.5.0–v0.5.2 releases.
- [Protocol v5 Test Vectors](legacy/protocol-v5-test-vectors.md) — Frozen v0.5.x interoperability vectors.
- [Protocol v4 Specification](legacy/protocol-v4.md) — Reference for published v0.4.x releases and the explicit USB-only legacy mode.

### Component, Packaging & Contract Docs
- [Android Companion App](../android-app/README.md) — Android build, test, and module guide.
- [Packaging Overview](../packaging/README.md) — Portable ZIP, APK, Linux tarball, MSIX, and pre-release checks.
- [Android Release Signing](../packaging/ANDROID_SIGNING.md) — Persistent release keystore setup and CI secrets.
- [Microsoft Store (MSIX)](../packaging/MICROSOFT_STORE.md) — Store packaging, capability review, and versioning.
- [App Icons](../assets/icons/README.md) — Icon source assets and regeneration commands.
- [Product Brief](../PRODUCT.md) — Target users, design principles, and accessibility contract.
- [Engineering Contract](../AGENTS.md) — Non-negotiable gameplay invariants, latency contract, and validation gates.
