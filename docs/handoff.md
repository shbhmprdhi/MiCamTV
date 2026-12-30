# MiCamTV Agent Handoff Playbook

Practical continuation guide for engineers and AI agents working on `MiCamTV` (`com.aistudio.micamera.tvkqmx`, Android 14 / API 34, `armeabi-v7a`). For wire formats and subsystem design, see [`ARCHITECTURE.md`](../ARCHITECTURE.md). For end-user TV setup, see [`README.md`](../README.md).

---

## 1. Non-Negotiable Invariants

- **Do not change:** `minSdk = 34`, `targetSdk = 34`, `abiFilters = ["armeabi-v7a"]`, AI Studio `signingConfigs` (`release` / `debugConfig`), `TinkVaultStore` encryption, `LogSanitizer`, `RemoteHotkeyService`, `HotkeyController`, or the verified `miss_get_vendor` / `CS2` / `MISS` 3.2.7.0 wire protocol.
- **Do not add:** Robolectric, extra third-party dependencies, native `.so` libraries, SoftAP binding, `bindProcessToNetwork()`, RDT/Timeline, 2-way PTT, `FLAG_KEEP_SCREEN_ON`, or process kills (`Process.killProcess`, `System.exit`, `exitProcess`).
- **Quality caps:** Dual-camera Spotlight strictly **360p** (`640x360`, muted); single-camera Fullscreen/PTZ **2K** (`2304x1296`) with 360p fallback; Overlay PiP strictly **360p** top-left (`Gravity.TOP or Gravity.START`, `24dp` margin).
- **Security hygiene:** Never commit or log real credentials, tokens, `ssecurity`, `serviceToken`, `sign`, keys, DIDs, UIDs, or private LAN IPs. Keep zero hardcoded LAN IPs under `app/src`.
- **Versioning note:** App versioning has been verified up to `0.0.14` in recent traces (check CI/override flags `appVersionCode` / `appVersionName` in `app/build.gradle.kts`).

---

## 2. Resolved Root Causes (Do Not Regress)

| Issue Observed | Root Cause | Fix & Guardrail |
| --- | --- | --- |
| `miss_get_vendor` `code=-6` | Missing `model`, `support_vendors`, and `app_pubkey` fields or wrong signature path | Send `ext_hex_apppub` and `ext_b64_apppub` variants across all 3 India endpoints; strip `/app` prefix during MiIO SHA-1 signing (`XiaomiCloudApi.kt`). |
| `invalid_fields` on vendor parse | Vendor params nested under `result.vendor.vendor_params.<vendor>`, integer vendor enums, or `device_public` / Base64 keys | Traverse all candidate objects + sub-objects + vendor arrays; decode 64-char hex or 32-byte Base64 pubkeys and hex/Base64 signatures (`parseMissTicketResponse`). |
| `peer_close` at ~6.0s (`v5`: `6181ms`, `v6`: `6177ms`) | Missing proactive TCP keepalive pings while streaming | Send `MSG_PING` (`F1 E0 00 00`) immediately after TCP `connect_ok` and every `1000ms` both inline on `MSG_DRW` and via daemon ticker `cs2-ping-<gen>`; treat `0xE1` as ACK, never close (`Cs2LanTransport.kt`). |
| `idrDrop=44` and MediaTek codec config issues (`v6`) | `max-input-size` too small (`262144`), no `KEY_LOW_LATENCY`, `MAX_QUEUED_FRAMES = 8` overflow triggering `idrGate.reset()` | Set `KEY_MAX_INPUT_SIZE = maxOf(w*h, 1MB)`, `KEY_LOW_LATENCY = 1` (retry without it on throw), `MAX_QUEUED_FRAMES = 24`, `STALL_TIMEOUT_MS = 5000L`, and first-stall HW retry (`HevcDecoderLadder.kt`). |
| `v7` black Fullscreen (~9s) after Overlay PiP dismiss | Single-slot `SurfaceTracker` cleared the still-live Fullscreen `TextureView` surface when dismissing the overlay | Separated `surfaces` (base) and `overlaySurfaces` in `SurfaceTracker`; `detachOverlayCameraSurface()` restores the live base surface (`step=restore_base`). |
| `v8` `idrDrop=50` (~4.7s black) on surface attach | `attachSurface(newSurface)` queued behind `configureCodec()`, reset `idrGate` right after the first IDR queued, and never called `setOutputSurface()` | Added `SurfaceAttachPolicy` in `HevcDecoderLadder.kt`: active codecs hand off seamlessly via `MediaCodec.setOutputSurface(surface)` (fallback release + reset only on exception); reset `firstFrameReported`/`lastRenderedAtMs` on detach. |

---

## 3. TCL Android 14 Quirks & Permission Persistence Matrix

- **`FEATURE_PICTURE_IN_PICTURE` is `false`:** Native TV PiP fails; floating PiP must use `OverlayPipController` (`SYSTEM_ALERT_WINDOW` / `TYPE_APPLICATION_OVERLAY`).
- **Restricted Settings:** Installing via on-TV file managers/browsers blocks Accessibility on Android 14. Installing via `adb install` avoids it; `appops set ... ACCESS_RESTRICTED_SETTINGS allow` explicitly unlocks it.
- **Disk flush required:** `adb shell appops write-settings` must be run after granting `appops` so permissions persist across reboots on TCL Android 14.
- **RAM-only trace flag:** `adb shell setprop log.tag.MiCamTrace VERBOSE` resets to default on reboot.

| Event | `appops` | Accessibility (`RemoteHotkeyService`) | Action Needed |
| --- | --- | --- | --- |
| **Red button (`STOP_ALL`)** | Kept | Kept & bound | None |
| **TV reboot (`adb reboot`)** | Kept (if flushed) | Kept (if flushed) | None (verify via `dumpsys`) |
| **Force Stop (TV Settings)** | Kept | **Disabled** by Android 14 | Re-enable Accessibility; instruct users to use **Red** button |
| **In-app / `adb install -r` update** | Usually kept | Often disabled on TCL | Re-run Accessibility enable commands if unbound |
| **Uninstall + fresh install** | **Reset** | **Reset** | Re-run `appops` + `write-settings` + Accessibility commands |

---

## 4. Verification Commands

### Build & Pure-JVM Unit Tests

```bash
./gradlew testDebugUnitTest assembleDebug --no-daemon
```

Inspect test XML totals, APK size, ABIs, and confirm zero hardcoded LAN IPs:

```bash
python3 -c '
import glob, xml.etree.ElementTree as ET, zipfile, os
tests = failures = errors = 0
for p in sorted(glob.glob("app/build/test-results/testDebugUnitTest/TEST-*.xml")):
    r = ET.parse(p).getroot()
    tests += int(r.attrib.get("tests", 0))
    failures += int(r.attrib.get("failures", 0))
    errors += int(r.attrib.get("errors", 0))
print(f"TESTS={tests} FAILURES={failures} ERRORS={errors}")
apk = "app/build/outputs/apk/debug/app-debug.apk"
print(f"APK_MB={os.path.getsize(apk)/(1024*1024):.1f}")
with zipfile.ZipFile(apk) as z:
    print("ABIS=" + str(sorted({n.split("/")[1] for n in z.namelist() if n.startswith("lib/") and len(n.split("/")) > 2})))
' && (grep -rnIE --exclude-dir=build --exclude-dir=.gradle '\b(192\.168|10\.[0-9]{1,3}|172\.(1[6-9]|2[0-9]|3[0-1]))\.[0-9]{1,3}\.[0-9]{1,3}\b' app/src && echo "FOUND_LAN_IPS" || echo "CLEAN_NO_LAN_IPS")
```

Latest verified baseline: `70/70` unit tests passing, `63.2 MB` debug APK (`['armeabi-v7a']`), `CLEAN_NO_LAN_IPS`.

### On-TV Trace Capture & Reset (Windows CMD)

```bat
:: 1. Enable verbose tracing & clear buffer
adb shell setprop log.tag.MiCamTrace VERBOSE && adb logcat -c

:: 2. Reproduce issue on TV, then dump & reset to WARN
adb logcat -d -v time -s MiCamTrace MiCamHotkey MediaCodec CCodec AndroidRuntime > micam_trace.txt && adb shell setprop log.tag.MiCamTrace WARN

:: 3. Verify Accessibility binding after reboot or update
adb shell dumpsys accessibility | findstr /i "Bound Enabled Crashed"
```

---

## 5. Open Items to Verify on Device (`v9` Trace)

1. **Install fresh APK with `SurfaceAttachPolicy` + `SurfaceTracker` fixes:** Trace `v8` still logged `step=available` (not `step=overlay_available`) during Overlay PiP switches, indicating it ran the prior APK. Re-verify `overlay_available`, `restore_base`, and `step=surface_swap` on the latest build.
2. **Confirm zero `idrDrop=50` on cold PiP entry:** Verify `MediaCodec.setOutputSurface()` succeeds on `c2.mtk.hevc.decoder` without throwing into the release/reset fallback.
3. **Confirm `appops` + Accessibility persistence after `adb reboot`:** Verify `RemoteHotkeyService` stays under both `Bound services` and `Enabled services` with `Crashed services:{}`.
4. **Long-soak check:** Re-confirm zero `peer_close` drops across multi-minute 2K Fullscreen and dual 360p Spotlight sessions.
