# Problem 3: Security and Pairing — Passwordless Local Authentication

## The Problem

Doritrack's native host injects real OS keyboard events — on Windows, typically
from an **elevated** process so keys reach elevated games, and on Linux, through
`/dev/uinput`. Exposing an unauthenticated UDP port that turns datagrams into
keystrokes creates immediate security hazards, especially over Wi-Fi/LAN:

1. **Network impersonation:** Any other device on the Wi-Fi network (or even on
   an untrusted USB network) could spoof datagrams and type arbitrary commands
   into the user's PC.
2. **Passwords break usability:** Requiring users to type long random passphrases
   or manage TLS certificates on a landscape phone screen adds friction before
   every setup.
3. **Weak touch gestures are guessable:** A single simultaneous chord across six
   lanes has only `2^6 - 1 = 63` states (~5.98 bits). Six sequential taps yield
   only `6^6 = 46,656` states (~15.51 bits). An active MITM could guess either
   or probe prefixes.
4. **Trusting a network confirmation breaks MITM defense:** If the phone sends
   `PAIR_CONFIRM` after matching a pattern, an active MITM terminating its own
   provisional Noise channel can simply forge `PAIR_CONFIRM` directly to the PC.
5. **Nonce reuse breaks AEAD completely:** Retransmitting a frame with updated
   per-attempt timestamps under the same ChaCha20-Poly1305 nonce destroys
   confidentiality and authenticity.
6. **Silent downgrades and cross-interface leaks undo authentication:** If a
   Wi-Fi listener ever accepted legacy CRC-only v4 packets, or if discovery
   broadcasts leaked permanent device IDs or blindly listened on every VPN and
   virtual adapter, pairing would be bypassed or abused.

## Constraints

- **100% local:** No accounts, cloud relays, central servers, or internet
  dependency.
- **Minimal Android permissions:** No location access, no `NEARBY_WIFI_DEVICES`,
  no SSID/BSSID collection, and no nearby-network scanning.
- **Accessible ceremony:** First-use pairing must work without typing passwords,
  without timing precision, and without relying on color alone.
- **Fast reconnects:** Once paired, ordinary sessions must authenticate in one
  round trip without repeating the pairing ceremony — across both USB and Wi-Fi.
- **Verified standard cryptography only:** No custom cipher or handshake
  constructions — `snow` on Rust, `noise-java` for `Noise_XX` pairing on
  Android, and the frozen-vector-verified Ref10 X25519 / RFC 8439
  ChaCha20-Poly1305 / `Noise_IK` implementation on Android's gameplay hot path.

## How We Solve It

### 1. Explicit Transport Selection and Interface Confinement

Before **Pair** or **Start** activates, both devices require the user to choose
either **USB cable** or **Wi-Fi**. Selection is never automatic, never switches
silently mid-session, and an interface change tears down the session cleanly.

- **Windows host (`secure_host.rs::confine_socket`):** Binds the listener to the
  selected interface using `IP_IFLIST`, `IP_ADD_IFLIST`, and `IP_UNICAST_IF`,
  and additionally verifies ingress interface index on every datagram via
  `IP_PKTINFO` (`WSARecvMsg`).
- **Linux host:** Confines the socket with `SO_BINDTODEVICE` plus `IP_PKTINFO`
  verification. USB mode accepts **only** interfaces backed by the kernel
  `rndis_host` driver (rejecting generic CDC Ethernet/NCM adapters).
- **Host Wi-Fi / LAN filter:** Accepts a local-network session only when there
  is **exactly one** active, non-tether, non-loopback RFC1918/link-local IPv4
  adapter — explicitly excluding VPNs, tunnels, virtual hypervisor switches,
  Docker/WSL bridges, Bluetooth, and RNDIS adapters. Multiple ambiguous adapters
  fail closed.
- **Android socket binding (`NetworkBinding.java`):**
  - **Wi-Fi:** Requires exactly one physical `TRANSPORT_WIFI` `Network` with
    `NET_CAPABILITY_NOT_VPN` and `!TRANSPORT_VPN`, binds with
    `Network.bindSocket(socket)`, and restricts addresses to private IPv4
    subnets. Never falls through to cellular or a VPN.
  - **USB:** On Android 15+ (API 35+), matches `TRANSPORT_USB` +
    `NET_CAPABILITY_LOCAL_NETWORK` + `NET_CAPABILITY_NOT_VPN` (working across
    OEM names such as `ecm0` while rejecting upstream USB internet) and binds
    via `Network.bindSocket()`. On older Android versions, applies conservative
    interface-name priority (`rndis`/`ncm`/`usb tether` > `usbN` > `ethN`) while
    excluding upstream `ConnectivityManager` interfaces and cellular/Wi-Fi/VPN
    families. Requires exactly one unambiguous candidate.
- **Continuous revalidation:** Both endpoints revalidate the bound interface and
  address fingerprint every **500 ms** on background watchdog threads (off the
  gameplay hot path). A replaced `Network` — even with the same IP — ends the
  session cleanly.

### 2. Fixed Noise Suite and Transport-Bound Prologue

Protocol v6 eliminates unauthenticated cipher negotiation by fixing a single
modern suite:

- **First-use pairing:** `Noise_XX_25519_ChaChaPoly_BLAKE2s` (host = initiator,
  phone = responder).
- **Remembered sessions:** `Noise_IK_25519_ChaChaPoly_BLAKE2s` (phone =
  initiator, host = responder).

Both handshakes bind a prologue into the Noise transcript hash `h`:

```text
ASCII("holodori-phone-trackpad-v6") || 0x00 || transport (1=USB, 2=Wi-Fi) || exchange_id (16 B)
```

Binding `v6`, `transport`, and the phone's random 16-byte `exchange_id` into `h`
prevents cross-version confusion, cross-transport relay, and session splicing.
Public `HPP6` envelopes carry no permanent device identifiers; in Noise IK, the
phone's static X25519 key is encrypted inside message 1 before the host checks
it against the paired peer record.

### 3. First-Use Pairing: 8-Step Six-Lane SAS + Commit-Reveal + Local Approval

```mermaid
sequenceDiagram
    participant P as Android Phone (Responder)
    participant H as PC Host (Initiator)
    participant U as User

    Note over H: User clicks Pair -> stop session, open single 60 s window on selected interface
    P->>H: HPP6 PAIR_PROBE (fresh 16 B exchange_id)
    H->>P: HPP6 PAIR_OFFER (Noise XX msg 1)
    P->>H: HPP6 PAIR_CONTINUE (Noise XX msg 2)
    H->>P: HPP6 PAIR_CONTINUE (Noise XX msg 3)
    Note over P,H: Noise XX splits -> directional AEAD keys + handshake hash h

    P->>H: HPT6 PHONE_SAS_COMMITMENT = BLAKE2s(domain || 0x01 || h || R_phone)
    H->>P: HPA6 HOST_SAS_COMMITMENT  = BLAKE2s(domain || 0x02 || h || R_host)
    P->>H: HPT6 PHONE_SAS_REVEAL (R_phone)
    Note over H: Verify C_phone before revealing R_host
    H->>P: HPA6 HOST_SAS_REVEAL (R_host)
    Note over P,H: Verify C_host -> D = BLAKE2s(sas || h || R_phone || R_host)
    Note over P,H: Unbiased rejection sampling -> 8 lanes (1..6) = 20.68 bits

    H-->>U: Display 8 numbered lanes (1..6)
    U->>P: Tap all 8 lanes on phone (distinct down/up, no prefix oracle)
    Note over P: Compare all 8 locally against hidden expected pattern
    P-->>U: Show "Pattern matched"
    P->>H: HPT6 PHONE_PAIR_CONFIRM (encrypted)
    H-->>U: Show "Does your phone say Pattern matched?" + Approve button
    U->>H: Click local Approve (cannot be triggered by network!)
    H->>H: Persist paired phone public key
    H->>P: HPA6 HOST_PAIR_COMPLETE (3x fresh nonces)
    P->>P: Persist paired host public key
```

Every piece of this ceremony defends against a specific attack:

- **20.68 bits of one-shot authentication:** Eight sequential lane choices yield
  `6^8 = 1,679,616` states — slightly stronger than a six-decimal-digit
  Bluetooth numeric comparison (`10^6`).
- **Commit-reveal stops adaptive MITM bias:** Neither side learns the other's
  32-byte random nonce (`R_phone`, `R_host`) until both commitments bound to `h`
  are exchanged.
- **Unbiased lane derivation:** `D` is scanned as eight little-endian `u32`
  words, accepting the first word below `floor(2^32 / 6^8) * 6^8` (rehashing
  with `holodori-v5-sas-retry` if needed) so every 8-lane sequence is uniformly
  probable.
- **Zero prefix oracle and single attempt per Pair click:** The phone collects
  all eight distinct down/up taps locally without revealing whether early digits
  matched and without sending partial guesses. Any mismatch, timeout, or abort
  destroys provisional keys and closes the 60-second window.
- **Mandatory local host approval:** `persist_pairing_if_authorized()` requires
  **both** the encrypted `PHONE_PAIR_CONFIRM` **and** a local `approve` command
  from the PC user (`stdin` from the Tauri launcher) after the user verifies the
  real phone displays **Pattern matched**. A forged network `PAIR_CONFIRM` can
  never authorize a peer.
- **Not a secret key:** The 8-lane pattern is purely a Short Authentication
  String (SAS); it is never transmitted, stored, logged, or included in
  diagnostics.

### 4. Remembered Sessions: 1-RTT Noise IK

```mermaid
sequenceDiagram
    participant P as Android Phone (Initiator)
    participant H as PC Host (Responder)

    P->>H: HPP6 IK_MESSAGE_1 (encrypted phone static key, empty payload)
    Note over H: Decrypt and match paired phone static key
    Note over H: Verify interface, route, and --local-only-tether BEFORE replying
    H->>P: HPP6 IK_CONTINUE (Noise IK msg 2, encrypted 16 B SessionParameters)
    Note over P,H: Both split fresh directional AEAD keys; cached reply resent verbatim if msg 1 retries
    P->>H: HPT6 seq 0 ACTION_CANCEL (session_start, fresh session_id)
    H->>P: HPA6 HOST_ACK (cumulative = 0)
```

Pairing authorizes the **peer cryptographic identity**, not a single interface,
so a phone paired over USB can later connect over Wi-Fi (and vice versa) by
selecting that transport and running a fresh Noise IK handshake. Because the
host verifies the route and `--local-only-tether` policy *before* sending IK
message 2, a refused path never starts a session on the phone.

### 5. Per-Datagram AEAD Nonces and Authenticate-Before-Replay-Commit

Every post-handshake record (`HPT6` / `HPA6`) has a 48-byte public header
authenticated as AEAD Associated Data, followed by encrypted payload and a
16-byte ChaCha20-Poly1305 tag:

- **Strict nonce discipline:** Each direction starts at packet number `0` under
  its fresh Noise split key and burns `next_packet_number += 1` for **every**
  encrypted datagram — immediate copies, redundant twins, repairs, and failed
  socket writes alike. Re-sending an encrypted application datagram or reusing a
  nonce with updated timestamps is forbidden.
- **1,024-packet replay window (`[u64; 16]`):** Receivers check `would_accept()`
  before decrypting, verify the AEAD tag, and call `replay.commit(packet_number)`
  **only after** authentication succeeds. A spoofed or corrupted datagram with
  a high packet number can never advance the replay window or DoS future valid
  packets. Failed tags are silently dropped without an ACK.
- **No silent downgrade:** V6 never negotiates v4 or v5. Legacy v4 exists only
  behind an explicit USB-only UI/CLI opt-in (`--legacy-v4`), is rejected on
  Wi-Fi in CSS, JavaScript, Android, and Rust, and uses distinct magic bytes.

### 6. OS-Backed Key Storage and Revocation

Each installation generates one persistent X25519 static keypair and stores the
paired peer's public key using platform-native protection:

| Platform | Mechanism | Details |
|---|---|---|
| **Android** | Android Keystore (`CredentialStore.java`) | AES-256-GCM wrapping key (`doritrack-v5-wrap`, `setRandomizedEncryptionRequired(true)`), Cipher/Keystore-generated 12-byte IV saved with ciphertext in private `SharedPreferences`. Key unwrapped once per `Start` and zeroed on `close()`. |
| **Windows** | DPAPI (`credentials.rs`) | `CryptProtectData` (`CRYPTPROTECT_UI_FORBIDDEN`, domain entropy) saved to `%LOCALAPPDATA%\Holodori\doritrack-v5.credentials` with `sync_all()`. Plaintext buffers zeroized on drop. |
| **Linux** | Secret Service / Desktop Keyring (`credentials.rs`) | `secret-service` DH-encrypted session in the default keyring collection; fails closed if no keyring is available rather than writing a plaintext key to disk. |

Clicking **Forget** on either device clears the paired peer's public key while
preserving the installation's own identity keypair, taking effect immediately
before the next listener opens.

## Trade-Offs and Limits

- **A paired phone holds real input authority.** A compromised paired phone can
  inject any configured lane key while a session is active; Doritrack limits
  damage only to the configured lane keys (and clean release on Stop/disconnect),
  not arbitrary desktop control — except whatever those configured keys do in
  the focused window.
- **Physical shoulder-surfing during pairing.** If an attacker can view the PC
  display, operate the phone during the 60-second window, or trick the user into
  clicking **Approve** when the phone does not say **Pattern matched**, the SAS
  ceremony cannot stop them.
- **No DoS immunity on a shared LAN.** Authenticated encryption prevents forgery
  and eavesdropping even on an open LAN, but cannot prevent radio jamming or
  UDP flooding.
- **Lost final `PAIR_COMPLETE` is one-sided by design.** If the host saves the
  pairing after local **Approve** and all three `HOST_PAIR_COMPLETE` copies are
  lost, the user simply clicks **Forget** on the PC and pairs again — ensuring
  an unapproved identity can never silently become usable.
- **Legacy v4 trust boundary.** Explicit legacy v4 relies solely on USB
  interface/subnet confinement and IEEE CRC-32; any device able to send from the
  accepted USB tether subnet can inject input in v4 mode.
