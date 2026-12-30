# MiCamTV Architecture

`MiCamTV` (`com.aistudio.micamera.tvkqmx`, Android 14 / API 34, `armeabi-v7a`) is a pure-Kotlin Android TV / Google TV live viewer for Xiaomi cameras (validated on MJSXJ18CM), ported from the `miCam` Android phone app without native `.so` P2P libraries.

---

## 1. System Overview & Target Invariants

| Concern | Contract |
| --- | --- |
| **Application ID / Namespace** | `com.aistudio.micamera.tvkqmx` / `com.example` (versioning verified up to `0.0.14` in recent traces) |
| **Runtime & ABI** | Android 14 (`minSdk = 34`, `targetSdk = 34`), `armeabi-v7a` only |
| **Protocol stack** | Pure Kotlin (zero native `.so` files, zero Robolectric in unit tests, zero Room/Firebase/Media3 bloat) |
| **Cloud region** | Xiaomi India (`https://i2.api.io.mi.com`) with smartcamera fallbacks |
| **Storage** | Atomic Tink AES256-GCM encrypted JSON vault (`micam_tv_vault.aead`) backed by Android Keystore (`android-keystore://micam_tv_master_key`) |
| **Dual-camera Spotlight** | Strictly **360p** (`640x360`), audio muted and released |
| **Single-camera Fullscreen / PTZ** | **2K** (`2304x1296`) with HW-stall fallback to 360p (15s retry cooldown) |
| **Floating Overlay PiP** | Strictly **360p** (`640x360`), audio muted, top-left (`Gravity.TOP or Gravity.START`, `24dp` overscan margin) |
| **TV Ambient Mode** | Never sets `FLAG_KEEP_SCREEN_ON`; stops all streams on background `onStop()` unless Overlay PiP is active |

### High-Level Data Flow

```text
Xiaomi Cloud (i2.api.io.mi.com)
  └─ QR Auth + ENCRYPT-RC4 signed POSTs (miss_get_vendor / get_p2p_info)
       └─ TinkVaultStore (session + camera records + X25519/HSalsa20 MISS tickets)
            └─ CameraStreamSession (1 per camera)
                 ├─ Cs2LanTransport (CS2+TCP preferred, CS2+UDP fallback, 1s keepalive)
                 │    ├─ ch=0 (CH_CMD): Cs2StreamChannel (dropOldestOnFull=false)
                 │    └─ ch=2 (CH_MEDIA_RX): Cs2StreamChannel (dropOldestOnFull=true)
                 ├─ MissProtocol (0x100 plaintext auth -> 0x1001 ChaCha20 commands & media)
                 ├─ HevcDecoderLadder (1 HandlerThread actor/cam, HW c2.mtk.hevc.decoder -> SW fallback)
                 └─ OpusAudioPlayer (lazy, muted in Spotlight & PiP)
```

---

## 2. Wire Protocol & Crypto Stack

### 2.1 Cloud Authentication & `miss_get_vendor` (`XiaomiCloudApi.kt`)

- **Region & Endpoints** (tried in order, each with `ext_hex_apppub` then `ext_b64_apppub`):
  1. `https://i2.api.io.mi.com/app/v2/device/miss_get_vendor`
  2. `https://i2.business.smartcamera.api.io.mi.com/app/v2/device/miss_get_vendor`
  3. `https://i2.business.smartcamera.api.io.mi.com/miot/camera/app/v2/get_p2p_info`
- **MiIO `ENCRYPT-RC4` signing:**
  - `nonce12 = 8 random bytes || BE32(epochMs / 60_000)`
  - `signedNonce = SHA-256(ssecurity || nonce12)`
  - Signature path strips the leading `/app` prefix (`normalizeSignaturePath`).
  - `rc4_hash__` (plaintext) = `Base64(SHA-1("POST&<path-no-app>&data=<plainJson>&<signedNonceB64>"))`
  - Both `data` and `rc4_hash__` are encrypted with fresh `RC4-drop1024(signedNonce)` streams.
  - `signature` = `Base64(SHA-1("POST&<path-no-app>&data=<encData>&rc4_hash__=<encRc4Hash>&<signedNonceB64>"))`
  - HTTP response body is Base64-decoded and decrypted with `RC4-drop1024(signedNonce)`.
- **Request variants fixing `code=-6`:**
  - Sends `did`, `model`, `support_vendors="CS2_TUTK_MTP"`, `public_key` (hex), `req_key` (16 random bytes as hex), `p2pkey_version=1`, `miss_version="3.2.7.0"`, `app_pubkey` (hex in `ext_hex_apppub`, Base64 in `ext_b64_apppub`), and optional `token` (`deviceToken`) when non-blank.
- **Response traversal fixing `invalid_fields`:**
  - Resolves vendor from string or integer enum (`4`/`5` → `"cs2"`, `1` → `"tutk"`, `3` → `"mtp"`).
  - Searches `result`, `result.vendor_params`, `result.vendor`, `result.vendor.vendor_params`, `result.p2p_info`, `result.data`, vendor-named sub-objects (e.g., `result.vendor.vendor_params.<vendor>`), and fallback vendor arrays (`vendors`, `list`, `vendor_list`).
  - Checks key aliases (`device_public_key`, `device_public`, `dev_public_key`, `public_key`, `pub_key`, `device_pubkey`) and accepts either 64-char hex or 32-byte Base64.
  - Checks sign aliases (`sign`, `signature`, `device_sign`, `auth_sign`) and normalizes to hex.
  - Checks `p2p_id` / `p2pid` / `p2pId` / `uid` / `did_str`, port (`port` / `lan_port` / `p2p_port`, default `32108`), and expiry (`expires` / `expire_time` / `expiretime`).
  - Derives the 32-byte MISS session key via exact NaCl `box.Precompute`: `HSalsa20(X25519(clientPriv, devPub), ByteArray(16))`.

### 2.2 CS2 LAN Transport & Framing (`Cs2Framing.kt`, `Cs2DataChannel.kt`, `Cs2LanTransport.kt`)

- **Interface policy:** Enumerates active non-loopback, non-virtual IPv4 interfaces (`wlan0`, `eth0`, etc.). Never uses SoftAP binding or `bindProcessToNetwork()`.
- **2-stage LAN dial (port `32108` default, 4 trials × `750ms` per stage):**
  1. **Stage 1 (`LAN_SEARCH`):** Sends `[0xF1, 0x30, 0x00, 0x00]` to cached private LAN IP (if any) and subnet broadcasts. Accepts a 24-byte `PUNCH_PKT` (`0xF1 0x41 0x00 0x14 <20B UID>`) or early ready packet (`0x42`/`0x43`) matching `expectedUid` (ignoring hyphens/case). Binary UID layout is `[8B prefix]-[BE32 serial]-[8B check]`.
  2. **Stage 2 (Echo):** Echoes the exact 24-byte `PUNCH_PKT` reply back to `(peerAddr, peerPort)`:
     - `0xF1 0x43` (`MSG_P2P_RDY_TCP`): closes UDP probe socket and opens TCP (`TCP_NODELAY`, `2 MiB` RX buffer). **Preferred** (2 TCP attempts before UDP fallback).
     - `0xF1 0x42` (`MSG_P2P_RDY`): keeps the exact `DatagramSocket` for `CS2+UDP` fallback.
- **Frame layouts:**
  - **DRW frame:** `[0xF1][0xD0][BE16 (12 + payload.size)][0xD1][ch][BE16 seq][BE32 (4 + payload.size)][BE32 cmd][payload]`
  - **TCP wrapper:** Prepends 8 bytes `[BE16 frameLen][0x68][00 00 00 00 00]`.
  - **DRW ACK (UDP):** `[0xF1, 0xD1, 0x00, 0x06, 0xD1, ch, 0x00, 0x01, BE16 seq]`
- **Channel reassembly (`Cs2StreamChannel`):**
  - Reassembles `[BE32 frameSize][frameBytes]` (max `4 MiB`) across split TCP reads or reordered UDP packets (`uint16` wrap-safe).
  - `CH_CMD` (`ch=0`): `maxQueuedFrames = 64`, `dropOldestOnFull = false`.
  - `CH_MEDIA_RX` (`ch=2`): `maxQueuedFrames = 96`, `dropOldestOnFull = true` so slow decoders never stall socket reads.
- **Keepalives & close handling:**
  - `MSG_PING` = `[0xF1, 0xE0, 0x00, 0x00]`; `MSG_PONG` = `[0xF1, 0xE1, 0x00, 0x00]`.
  - On TCP, sends `MSG_PING` immediately after `connect_ok` and every **`1000ms`** both inline on `MSG_DRW` and via a daemon ticker (`cs2-ping-<gen>`) stopped cleanly in `closeInternal()`.
  - Replies `MSG_PONG` to incoming `0xE0`; explicitly ignores `0xE1` (keepalive ACK, never treated as close).
  - Treats `0xF0` and `0xF1` as peer close and emits `event=cs2 step=peer_close code=0x<hex> pingsSent=<n>`.
  - `GenerationDisconnectGuard` (`AtomicBoolean` per generation) guarantees at most one disconnect callback per socket generation and ignores stale generations.

### 2.3 MISS 3.2.7.0 Session & Crypto (`HSalsa20.kt`, `ChaCha20.kt`, `MissProtocol.kt`)

- **Key derivation (`HSalsa20`):** 20-round HSalsa20 core with constant `"expand 32-byte k"` and 16-byte zero nonce — **no feed-forward addition** (matches NaCl `crypto_core_hsalsa20` / `box.Precompute`).
- **Stream cipher (`ChaCha20`):** RFC 8439 ChaCha20 with `iv12 = [0, 0, 0, 0] || nonce8` and `initialCounter = 0`.
  - `sealRaw`: `nonce8 || ChaCha20(key, iv12, 0, plaintext)`
  - `unsealRaw`: `ChaCha20(key, iv12, 0, sealed[8..end])`
- **Command handshake & allowlist:**
  - Pre-auth: plaintext `0x100` (`CMD_AUTH_REQ`) → `0x101` (`CMD_AUTH_RESP` expecting `"result":"success"`).
  - Post-auth: outer opcode `0x1001` (`CMD_ENC_WRAPPER`) wrapping `sealRaw(key, [BE32 op][jsonBytes])`.
  - Hard anti-brick allowlist (`ALLOWED_COMMANDS`): `0x100`, `0x101`, `0x102` (video start), `0x103` (video stop), `0x104` (audio start), `0x105` (audio stop), `0x112` (PTZ req), `0x113` (PTZ resp). All RDT, OTA, reset, format, and MIoT write commands throw `SecurityException`.
  - `PtzRateLimiter`: 1-in-flight + `350ms` cooldown per camera for `0x112`.
- **Media frames (`CH_MEDIA_RX`):**
  - 32-byte header: `codec = LE32(hdr, 4)` (`4` = H.264, `5` = HEVC), `tsMs = LE32(hdr, 8)`.
  - Decrypts `frame[32..end]` with `unsealRaw` **before** checking Annex-B start codes (`00 00 01` / `00 00 00 01`).

---

## 3. Media, Surface & Lifecycle Architecture

### 3.1 `HevcDecoderLadder.kt`

- One single-threaded `HandlerThread("hevc-<camLabel>")` actor per camera.
- **Codec selection:** Hardware first (`c2.mtk.hevc.decoder` on MediaTek TCL TVs; excludes `c2.android.*` / `omx.google.*`), falling back to `c2.android.hevc.decoder`.
- **MediaFormat tuning:**
  - `KEY_MAX_INPUT_SIZE = maxOf(width * height, 1_048_576)` (1 MB minimum; e.g., `2,985,984` for 2K).
  - `KEY_LOW_LATENCY = 1` with automatic one-shot retry without it if `configure()` throws.
- **Queueing & draining:**
  - Normalizes NAL start codes to canonical 4-byte Annex-B via `HevcParser.normalizeTo4ByteAnnexB()`.
  - `IdrGateStateMachine` gates decoding on IRAP + inline VPS/SPS/PPS and exact SPS resolution match.
  - `MAX_QUEUED_FRAMES = 24` with single-shot `pendingResync` guard so bursts never flood the actor queue.
  - `drainOutputs()` continues past `INFO_OUTPUT_FORMAT_CHANGED` (`-2`) and `INFO_OUTPUT_BUFFERS_CHANGED` (`-3`), breaking only on `INFO_TRY_AGAIN_LATER` (`-1`).
- **Stall policy (`DecoderStallPolicy`):**
  - `STALL_TIMEOUT_MS = 5_000L`, timer armed when the **first IDR is queued** (not during `configureCodec()`).
  - 1st failure/stall → `RETRY_HW`; 2nd consecutive stall → `SWITCH_SW`; 3rd → `QUALITY_STALLED` (downgrades 2K → 360p or reconnects). Any rendered frame clears `hwStallRetried`.
- **Seamless surface attachment (`SurfaceAttachPolicy`):**
  - Same surface or invalid non-null surface → `IGNORE`.
  - `null` surface → clear surface, reset `firstFrameReported`/`lastRenderedAtMs`, and release codec.
  - New valid surface with active codec → `MediaCodec.setOutputSurface(surface)` (zero-drop API 34 handoff without wiping `idrGate`); falls back to release + `idrGate.reset()` only if `setOutputSurface()` throws.
  - New valid surface with no active codec → resets `idrGate` only if not already awaiting IDR (`STORE_ONLY` otherwise).

### 3.2 Separate Surface Tracking (`MiCameraViewModel.kt`)

- `SurfaceTracker<Surface>` maintains **independent** `surfaces` (in-Activity `TextureView`) and `overlaySurfaces` (`OverlayPipController`) maps with reference-identity (`===`) detach checks.
- A background Activity `TextureView` cannot overwrite an active overlay surface.
- When Overlay PiP dismisses (`onStart` returning to Fullscreen), `detachOverlayCameraSurface()` resolves the still-live Activity `Surface` as fallback (`step=restore_base`) so the decoder never goes blank.

### 3.3 Camera Switch Ordering & Backoff

- On PiP and Fullscreen switches (`HotkeyTransitionPlanner`, `NavigationAndQualityPolicy`), the outgoing camera is stopped (`0x103` + `decoder.stopCodec()`) **before** starting the incoming camera.
- Reconnects use exponential backoff guarded by `GenerationDisconnectGuard` so a single socket close never double-triggers backoff.

---

## 4. Hotkeys & Floating Overlay PiP

- **`RemoteHotkeyService` (`AccessibilityService`):**
  - `canRetrieveWindowContent="false"` (zero screen reading), zero sockets/decoders/loops.
  - Consumes only the 4 mapped TCL `BT_RC833A_B4` color keys (`ACTION_DOWN` with `repeatCount == 0`); returns `false` immediately for all other keys (including `BACK`, D-pad, Volume, Home).
- **Button map (`HotkeyActionMapper.kt`):**
  - **Blue** (`186` / scan `401`) → `OPEN_SPOTLIGHT` (dual 360p)
  - **Green** (`184` / scan `399`) → `PIP_GROUND` (360p top-left Overlay PiP)
  - **Yellow** (`185` / scan `400`) → `PIP_MAIN` (360p top-left Overlay PiP)
  - **Red** (`183` / scan `398`) → `STOP_ALL` (stop streams, dismiss PiP, close UI, keep hotkeys bound)
- **`OverlayPipController`:**
  - TCL Android 14 firmware reports `FEATURE_PICTURE_IN_PICTURE = false`, so floating PiP uses `TYPE_APPLICATION_OVERLAY` (`SYSTEM_ALERT_WINDOW`).
  - Non-focusable, non-touch-modal (`FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCH_MODAL | FLAG_LAYOUT_IN_SCREEN`), no `FLAG_KEEP_SCREEN_ON`, holds `applicationContext` only.
  - Top-left gravity (`Gravity.TOP or Gravity.START`), `24dp` overscan margin, 16:9 aspect ratio, `26%` screen width clamped to `240dp–380dp`.

---

## 5. Security Boundaries

- **Vault:** Credentials, `ssecurity`, `serviceToken`, and cached `MissTicket` keys live exclusively in Tink AES256-GCM encrypted `micam_tv_vault.aead` (atomic temp-file + `fsync` + rename). Zero plaintext token files or `SharedPreferences` secrets.
- **Session key zeroization:** `CameraStreamSession` wipes copied session key byte arrays with `fill(0)` on stop/release.
- **Log sanitization (`LogSanitizer.kt`):** Every `MiCamTrace` and warning log passes through `LogSanitizer.sanitize()`, redacting tokens, keys, cookies, `p2p_id`, `did`, `uid`, raw CS2 punch hex dumps, IPv4 addresses, and long secret-like strings (`>= 36` chars).
- **Verbose tracing (`MicamTrace.kt`):** Gated by `Log.isLoggable("MiCamTrace", Log.VERBOSE)` (`adb shell setprop log.tag.MiCamTrace VERBOSE`), which is RAM-only and automatically resets on reboot.
- **Anti-brick allowlist:** `MissProtocol.enforceAllowlist()` rejects any opcode outside the 8 allowed viewing/PTZ commands.

---

## 6. `miCam` Phone App → `MiCamTV` Module Mapping

| `miCam` Phone Concept | `MiCamTV` Equivalent | Notes / TV Differences |
| --- | --- | --- |
| `XiaomiCloudAuthClient` | `data/cloud/XiaomiCloudApi.kt`, `XiaomiQrAuthClient.kt` | QR login for TV; India `i2` endpoints; `ext_hex_apppub` / `ext_b64_apppub` |
| `Cs2Connection` | `protocol/cs2/Cs2LanTransport.kt` | LAN-only (`wlan0`/`eth0`), 1s keepalive ticker + inline ping, `GenerationDisconnectGuard` |
| `Cs2DataChannel` | `protocol/cs2/Cs2DataChannel.kt` | Split `Cs2DataChannel` (reorder) + `Cs2StreamChannel` (`BE32` framing, drop-oldest on media) |
| `MissWireCodec` | `protocol/miss/MissProtocol.kt`, `protocol/cs2/Cs2Framing.kt` | Hard anti-brick opcode allowlist + `PtzRateLimiter` |
| `MissCrypto` | `crypto/X25519.kt`, `HSalsa20.kt`, `ChaCha20.kt`, `Rc4.kt` | Pure Kotlin; no native `.so` |
| `Cs2MissClient` | `media/CameraStreamSession.kt` | Orchestrates quality caps, 8s zero-video watchdog, lazy `OpusAudioPlayer` |
| *Omitted on TV* | — | SoftAP binding, `bindProcessToNetwork()`, RDT / Timeline playback, 2-way talkback / PTT |
