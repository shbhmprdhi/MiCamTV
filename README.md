# MiCamTV

Android 14 (API 34, `armeabi-v7a`) Google TV client for Xiaomi cameras (`com.aistudio.micamera.tvkqmx`).

---

## 1. Prerequisites

- Windows PC with Android `platform-tools` (`adb`) downloaded and extracted.
- TCL Android 14 TV and PC connected to the same Wi-Fi/LAN network.
- APK file (`app-debug.apk` or release APK) copied into the `platform-tools` folder.

---

## 2. Enable Wireless Debugging & Pair (One-Time)

1. On the TV: **Settings → System → About → Android TV OS build** — press **OK** **7 times** to unlock Developer options.
2. Open **Settings → System → Developer options → Wireless debugging** and turn it **ON**.
3. Select **Pair device with pairing code** and note the **IP:Port** and **6-digit pairing code**.
4. In Windows Command Prompt inside `platform-tools`, run:

```bat
adb pair <TV_IP>:<PAIR_PORT> <6_DIGIT_CODE>
```

5. Back on the **Wireless debugging** screen, note the main **IP:Port** (different from the pairing port) and connect:

```bat
adb connect <TV_IP>:<CONNECT_PORT>
```

6. Verify that the TV shows as `device`:

```bat
adb devices
```

---

## 3. Install the APK via ADB

Installing via `adb install` avoids Android 14's **Restricted Settings** block triggered by sideloading through on-TV file managers or browsers.

Fresh install:

```bat
adb install app-debug.apk
```

Update existing install (keeps Xiaomi login):

```bat
adb install -r app-debug.apk
```

---

## 4. Grant Required Permissions & Flush to Disk (One-Time on Fresh Install)

Run these commands inside `platform-tools`:

```bat
adb shell appops set com.aistudio.micamera.tvkqmx ACCESS_RESTRICTED_SETTINGS allow
adb shell appops set com.aistudio.micamera.tvkqmx SYSTEM_ALERT_WINDOW allow
adb shell appops set com.aistudio.micamera.tvkqmx AUTO_START allow
adb shell appops write-settings
```

- `adb shell appops write-settings` forces an immediate flush to disk so permissions survive reboots on TCL Android 14 instead of being lost if the TV restarts before the OS writes pending changes.
- `SYSTEM_ALERT_WINDOW` powers the top-left 360p floating PiP overlay because TCL TV firmware disables native `FEATURE_PICTURE_IN_PICTURE`.

---

## 5. Enable Remote Hotkeys (Accessibility Service)

Either toggle **Settings → System → Accessibility → Mi Camera → ON** using the TV remote, or run:

```bat
adb shell settings put secure enabled_accessibility_services com.aistudio.micamera.tvkqmx/com.example.hotkey.RemoteHotkeyService
adb shell settings put secure accessibility_enabled 1
```

Verify binding (also useful after an `adb reboot` to confirm everything stayed bound):

```bat
adb shell dumpsys accessibility | findstr /i "Bound Enabled Crashed"
```

Confirm `RemoteHotkeyService` appears under both **Bound services** and **Enabled services** with `Crashed services:{}`.

---

## 6. Remote Button Mapping (`TCL BT_RC833A_B4`)

| Button | Action | Behavior |
| --- | --- | --- |
| **Blue** | `OPEN_SPOTLIGHT` | Open dual 360p Spotlight |
| **Green** | `PIP_GROUND` | Open Ground Floor in top-left 360p floating PiP |
| **Yellow** | `PIP_MAIN` | Open Main Floor in top-left 360p floating PiP |
| **Red** | `STOP_ALL` | Stop all streams, dismiss PiP, and close UI cleanly (keeps hotkeys active) |

---

## 7. Maintenance & Troubleshooting (When Permissions Need Re-Applying)

| Event | Status / What to Do |
| --- | --- |
| **Red button** | Permissions and Accessibility stay active. |
| **TV reboot** | Kept as long as `adb shell appops write-settings` was run. |
| **Force Stop (TV Settings)** | Disables Accessibility on Android 14 — avoid Force Stop; always close with the **Red** button. |
| **In-app / `adb install -r` update** | `appops` usually persist, but Accessibility often needs to be re-enabled on TCL TVs (re-run Step 5). |
| **Uninstall + fresh install** | All `appops` and Accessibility reset; re-run **Steps 4 and 5**. |

---

<details>
<summary><strong>8. Optional Diagnostics (Verbose Trace)</strong></summary>

Enable verbose tracing and clear the log buffer before reproducing an issue:

```bat
adb shell setprop log.tag.MiCamTrace VERBOSE && adb logcat -c
```

Dump the trace log to a file and reset tracing back to `WARN`:

```bat
adb logcat -d -v time -s MiCamTrace MiCamHotkey MediaCodec CCodec AndroidRuntime > micam_trace.txt && adb shell setprop log.tag.MiCamTrace WARN
```

</details>

---

## Architecture & Agent Handoff

- **[`ARCHITECTURE.md`](ARCHITECTURE.md)** — System overview, Xiaomi cloud / CS2 / MISS 3.2.7.0 wire protocol and crypto stack, `HevcDecoderLadder` pipeline, hotkey/overlay lifecycle, security boundaries, and `miCam` port mapping.
- **[`docs/handoff.md`](docs/handoff.md)** — Engineering handoff playbook with non-negotiable invariants, resolved root causes, TCL Android 14 quirks, verification commands, and open items.

