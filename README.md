<p align="center"><img src="assets/icon.svg" width="88" height="88" alt="Oronix API"></p>

<div align="center">

# Oronix API

Standalone, **zero-`INTERNET`** Android hardware & automation companion APK and portable pure-C11 Linux CLI suite for [Oronix](https://github.com/Era-Nova/oronix) (`today.honkai.oronix`), safely bridging sensors, notifications, dialogs, clipboard, share, biometrics, location, Wi-Fi, Camera2, Bluetooth LE, NFC, and Consumer IR to Linux containers with 24 optional `termux-*` compatibility applets.

English | [简体中文](README_zh.md) | [Releases](https://github.com/Era-Nova/oronix-api/releases) | [Docs](#documentation) | [Oronix Main App](https://github.com/Era-Nova/oronix)

`Android 10+ (API 29–35)` · `Pure Java 11 + Static ARM64 CLI Asset` · `Zero INTERNET / 0 Native .so` · `Binder IPC v1 / API1` · `GPL-3.0 / Commercial`

</div>

---

## Why a Separate Zero-Network Companion APK?

Linux containers running inside Oronix cannot invoke Android hardware and UI frameworks (`SensorManager`, `CameraManager`, `LocationManager`, `BluetoothLeScanner`, `BiometricPrompt`, `NotificationManager`, `ConsumerIrManager`) directly. However, granting camera, location, Bluetooth, and biometric permissions directly to the internet-capable main app (`today.honkai.oronix`) would expand the attack surface for every Linux workload running under its UID.

Oronix isolates Android hardware & UI automation into a dedicated, **zero-`INTERNET`** companion APK (`today.honkai.oronix.api`) for three reasons:

1. **Physical offline isolation (Zero `INTERNET`)**: `today.honkai.oronix.api` declares **no `INTERNET` permission** at all. The Android/Linux kernel blocks outbound network sockets from the companion UID, so hardware captures, sensor readings, and location fixes can never be exfiltrated directly by the companion.
2. **Strict Linux kernel UID boundary & local policy ceiling**: Oronix runs guest Linux workloads (including `--no-sandbox` browsers, Electron apps, and automation scripts) under `today.honkai.oronix`'s UID. Keeping hardware permissions, local per-domain policy ceilings (`OFF` / `ASK` / `ALLOW`), and user approval prompts behind a separate kernel UID enforces defense in depth.
3. **Zero permission bloat for users who don't need hardware APIs**: Users who only run standard Linux CLI or desktop apps in Oronix never install or grant Camera, Location, or Bluetooth permissions to the main app, and Oronix incurs zero wake/bind overhead when API Bridge is disabled.

---

## Security & Isolation Guarantees

| Guarantee | Mechanism |
| :--- | :--- |
| **Zero `INTERNET` & 19-Permission Closed Allowlist** | Declares **0 `INTERNET`** permission and a strict closed allowlist of **19** hardware/FGS/UI permissions (`AndroidManifest.xml`), with all 12 `<uses-feature>` entries marked `android:required="false"`. v1 explicitly forbids SMS (`READ_SMS`/`SEND_SMS`/`RECEIVE_SMS`), Call Log (`READ_CALL_LOG`/`WRITE_CALL_LOG`/`CALL_PHONE`), Contacts (`READ_CONTACTS`/`WRITE_CONTACTS`), and Accessibility (`BIND_ACCESSIBILITY_SERVICE`). Enforced statically (`tools/check-arch.sh`) and on built APKs (`tools/verify-apk.py`). |
| **Pre-Parcel Mutual Single-Signer & Exclusive-UID Auth** | Both `IApiBridgeService` (`ServiceStub`) and `IApiBridgeCallback` (`CallbackStub`) verify `Binder.getCallingUid()`, multi-user safe application UID, exclusive single-package UID ownership (`today.honkai.oronix` ↔ `today.honkai.oronix.api`), single-signer certificate (rejecting multi-signer APKs), and constant-time SHA-256 equality (`MessageDigest.isEqual()`) **before reading a single Parcel byte**. Zero generic `Parcelable`/`Bundle` deserialization gadgets. |
| **Companion-Owned 5-Domain Policy Ceiling** | Persists a master kill-switch plus per-domain ceilings (`OFF (0)` / `ASK (1)` / `ALLOW (2)`) across 5 domains in companion-private `apibridge_prefs`. Editable only locally in `ApiBridgeSetupActivity`; Oronix and Linux guests cannot escalate policy over IPC, and `ASK` approvals re-check policy before execution to close TOCTOU windows. |
| **BAL-Safe 128-Bit `actionToken` Trampoline** | `ApiBridgeActionActivity` (translucent, `excludeFromRecents="true"`, `noHistory="true"`) is gated by a single-use 128-bit lowercase hex `actionToken` (`30s` TTL). Missing, malformed, replayed, or expired tokens finish silently with zero UI. Foreground host sessions receive `EVENT_ACTION_REQUIRED` to launch the trampoline safely under Android 14/15 BAL rules; background sessions fall back to an actionable notification (`ApiNotifyActionReceiver`) or fail cleanly with `ERR_BACKGROUND_RESTRICTED`. |
| **On-Demand Hardware FGS & 1-Tap Stop All** | `ApiBridgeForegroundService` (`location\|camera\|specialUse`, non-exported) runs strictly on demand while hardware leases (sensors, location, camera) are active, dynamically masks `foregroundServiceType` against granted runtime permissions, handles Android 14/15 `onTimeout()`, and exposes a one-tap **Stop All** kill-switch in both the persistent notification and `ApiBridgeSetupActivity`. |
| **Hardened `ApiShareProvider` (`O_NOFOLLOW` + Inode Check)** | Non-exported read-only `ContentProvider` (`today.honkai.oronix.api.share`, `grantUriPermissions="true"`) staging shared files as `0600` under `<cacheDir>/share/<32hex>` (`<= 64 MiB`, `30 min` TTL, max 16 files). Every `openFile()` requires `"r"`, validates the 32-char hex token and canonical root containment, checks `Os.lstat()` non-symlink + `S_ISREG`, opens with `O_RDONLY \| O_NOFOLLOW`, and verifies `Os.fstat()` `(st_dev, st_ino)` equality against TOCTOU. |
| **Privacy Mode Gating** | When Oronix sets `INVOKE_FLAG_PRIVACY_LOCKED` (`1 << 2`), the companion immediately denies all 4 privacy-sensitive domains (`ui`, `location`, `camera`, `nearby`) with `ERR_PRIVACY_LOCKED` (`-EACCES`). |
| **Auditable Pure-Java R8 APK + Verified Static ARM64 CLI Asset** | Pure Java 11, Gradle-free, NDK-free, R8-shrunk release APK with **0** `lib/` or `*.so` entries, **0** `NATIVE` DEX methods, **0** AndroidX/`AlertDialog`/`Spinner` references, exact 6 components, and hardened Manifest (`allowBackup="false"`, `fullBackupContent="false"`, `extractNativeLibs="false"`, `usesCleartextTraffic="false"`). Bundles the DEFLATE-compressed static `aarch64-linux-musl` multi-call CLI at `assets/bin/arm64-v8a/oronix-api-tools` (verified by Gate 6 for `ELF64 LE EM_AARCH64`, `0 PT_INTERP`, `0 DT_NEEDED`; never executed by the companion APK itself). |

[Full Security Architecture & Frozen Protocol Reference →](docs/security-and-protocol.md)

---

## Capability Domains, Default Policies & Canonical v1 Methods

Oronix API organizes **32** canonical v1 methods across **2** system meta methods and **5** policy-controlled capability domains (`ApiBridgeLogic.java`):

| Domain | ID | Default Policy | Privacy-Sensitive | Canonical v1 Methods |
| :--- | :---: | :---: | :---: | :--- |
| **System** *(meta)* | — | Allowed when enabled | No | `system.status`, `system.caps` |
| **Device** (`device`) | `0` | **`ALLOW` (`2`)** | No | `device.info`, `device.battery`, `device.brightness`, `device.volume`, `device.vibrate`, `device.torch`, `device.tts`, `device.sensor.list`, `device.sensor.stream` |
| **UI & Interaction** (`ui`) | `1` | **`ASK` (`1`)** | Yes | `ui.toast`, `ui.notify.post`, `ui.notify.remove`, `ui.notify.list`, `ui.dialog`, `ui.share`, `ui.clipboard.get`, `ui.clipboard.set`, `ui.biometric` |
| **Location & Network** (`location`) | `2` | **`OFF` (`0`)** | Yes | `location.get`, `location.watch`, `network.info`, `wifi.info`, `wifi.scan` |
| **Camera** (`camera`) | `3` | **`OFF` (`0`)** | Yes | `camera.info`, `camera.photo` |
| **Nearby Hardware** (`nearby`) | `4` | **`OFF` (`0`)** | Yes | `bt.status`, `bt.scan`, `nfc.status`, `ir.frequencies`, `ir.transmit` |

**Policy modes**:
- **`OFF` (`0`)**: Fails closed immediately (`ERR_POLICY_DENIED` / `-EACCES`); switching a domain to `OFF` also cancels any active calls in that domain.
- **`ASK` (`1`)**: Prompts the user via the BAL-safe `ApiBridgeActionActivity` confirmation dialog before every call (`Allow Once` / `Deny`).
- **`ALLOW` (`2`)**: Executes directly (still subject to Android runtime permissions, Privacy Mode, exclusive hardware leases, and the companion master switch).

---

## Linux CLI (`oronix-api`) & 24 Optional `termux-*` Compat Applets

This repository ships a zero-dependency pure-C11 Linux CLI suite under [`cli/`](cli/), compiled into the static `aarch64-linux-musl` multi-call binary `oronix-api-tools` (`assets/bin/arm64-v8a/oronix-api-tools`, mounted read-only in Oronix containers at `/run/oronix/api-tools`) speaking the frozen `VAPI_MAGIC` (`"API1"`) `SOCK_SEQPACKET` + `SCM_RIGHTS` protocol over `/run/user/0/api.sock` (override via `--sock` or `$ORONIX_API_SOCK`):

### Native `oronix-api` CLI Examples

```bash
# Status, capabilities & device info
oronix-api status                                      # Companion status, active calls & domain policies
oronix-api caps                                        # Full registered methods, permissions & hardware flags
oronix-api device-info                                 # Device model, manufacturer & Android OS info
oronix-api battery                                     # Battery percentage, health, temperature & status

# Device controls & sensors
oronix-api brightness 180                              # Set screen brightness (0-255) or 'auto'
oronix-api volume music 10                             # Query all streams or set a stream's level
oronix-api vibrate -d 300                              # Vibrate for 300 ms (-f to force in silent mode)
oronix-api torch on                                    # Toggle camera flashlight (on|off)
oronix-api tts -l en "Build finished"                  # Speak text via Android TextToSpeech
oronix-api sensor -l                                   # List available hardware sensors
oronix-api sensor -s accelerometer -n 5 -d 200         # Stream 5 accelerometer readings at 200 ms interval

# UI, notifications, dialogs, share, clipboard & biometrics
oronix-api toast -s "Task completed"                   # Short Android toast
oronix-api notify post -t "Oronix" -c "Build done" -i build-1
oronix-api notify list && oronix-api notify remove build-1
oronix-api dialog confirm -t "Deploy?" -i "Continue?"  # confirm|text|radio|checkbox|spinner|date|time|sheet|counter
oronix-api share --file report.pdf -a send -t "Report" # Streams FD via SCM_RIGHTS -> ApiShareProvider
oronix-api clipboard-get --plain                       # Read clipboard as plain text (--raw for JSON envelope)
oronix-api clipboard-set "copied from linux"           # Write clipboard text (or pipe via stdin)
oronix-api biometric -t "Confirm signing"              # Native BiometricPrompt (+ device credential fallback)

# Location, network, camera & nearby hardware
oronix-api location -p auto -r once                    # Single fix (-r once|last|updates, -w to watch)
oronix-api network-info && oronix-api wifi-info        # Active network link properties & Wi-Fi state
oronix-api wifi-scan                                   # Wi-Fi scan results
oronix-api camera-info                                 # Camera2 characteristics & JPEG output sizes
oronix-api camera-photo -c 0 -o photo.jpg --quality 90 # Capture JPEG via unlinked FD + SCM_RIGHTS (use -o - for stdout)
oronix-api bt-status && oronix-api bt-scan -d 5000 --stream
oronix-api nfc-status
oronix-api ir-frequencies && oronix-api ir-transmit -f 38000 9000,4500,560,560

# Multi-call applet discovery
oronix-api list-applets                                # Prints oronix-api + all 24 termux-* compat applets
```

Global flags accepted by `oronix-api`: `--sock <path>`, `--timeout <ms>` (`0` = unlimited), `--raw` (full JSON envelope), `--plain` (plain text output where applicable), `-h`/`--help`, `-V`/`--version`.

### 24 Optional `termux-*` Compatibility Applets

When symlinked (or invoked via `oronix-api-tools <applet> ...`), `oronix-api-tools` provides drop-in flag and JSON compatibility for 24 `termux-api` commands (`cli/termux_compat.c`):

| Domain | Compatibility Applets |
| :--- | :--- |
| **Device (7)** | `termux-battery-status`, `termux-brightness`, `termux-volume`, `termux-vibrate`, `termux-torch`, `termux-tts-speak`, `termux-sensor` |
| **UI & Interaction (10)** | `termux-toast`, `termux-notification`, `termux-notification-remove`, `termux-notification-list`, `termux-dialog`, `termux-share`, `termux-clipboard-get`, `termux-clipboard-set`, `termux-fingerprint`, `termux-open-url` |
| **Location & Wi-Fi (3)** | `termux-location`, `termux-wifi-connectioninfo`, `termux-wifi-scaninfo` |
| **Camera (2)** | `termux-camera-info`, `termux-camera-photo` |
| **Nearby / IR (2)** | `termux-infrared-frequencies`, `termux-infrared-transmit` |

---

## Quick Start

Requires **Android 10+** (`API 29+`) and **[Oronix](https://github.com/Era-Nova/oronix)** (`today.honkai.oronix`, `v0.6.0-rc2` / `versionCode >= 37`) signed with the **same signing certificate**.

1. Install matching-signature `oronix-api-v*.apk` from [GitHub Releases](https://github.com/Era-Nova/oronix-api/releases) (or build locally with the same keystore).
2. Open **Oronix API** to confirm `Verified: today.honkai.oronix (matching signature)`, adjust per-domain policy ceilings (`OFF` / `ASK` / `ALLOW`) for the capabilities you want to expose, and grant only the Android runtime permissions you need.
3. Enable **API Bridge** in Oronix (and optionally enable `termux-*` compatibility symlinks), then invoke `oronix-api status` from any Linux container shell.

---

## Documentation

| Guide | Covers |
| :--- | :--- |
| [Security & Frozen Protocols](docs/security-and-protocol.md) | Zero-`INTERNET` UID isolation, 19-permission allowlist, pre-Parcel single-signer auth, 5-domain policy ceiling, BAL-safe `actionToken`, on-demand FGS, `ApiShareProvider`, Privacy Mode, Binder IPC v1, and `VAPI_MAGIC` (`"API1"`) wire specs |
| [Building from Source](docs/building.md) | Gradle-free / NDK-free APK build, C11 CLI build/test, signing chain, 5 static & 7 binary gates, contract sync, CI/Release |
| [Contributor & AI Agent Guide](AGENTS.md) | Non-negotiable architectural redlines, frozen contract sync workflow, and common commands |
| [Contributing](CONTRIBUTING.md) | Dual-licensing grant (`GPL-3.0-only` + commercial) and PR pre-flight checks |
| [Changelog](CHANGELOG.md) | Standalone release history and notable changes |

**Ecosystem repos**: [`Era-Nova/oronix`](https://github.com/Era-Nova/oronix) (Oronix main app) · [`Era-Nova/oronix-keyboard`](https://github.com/Era-Nova/oronix-keyboard) (KeyBridge companion) · [`Era-Nova/oronix-usbbridge`](https://github.com/Era-Nova/oronix-usbbridge) (UsbBridge companion) · [`Era-Nova/oronix-packages`](https://github.com/Era-Nova/oronix-packages) (Nix bases, drivers & `updates-v1.json`)

---

## Building from Source

Requires **JDK 11+** (JDK 21 recommended), **Android SDK** (`build-tools` + `android.jar`) and an `aarch64-linux-musl` C compiler (`MUSL_CC`, or `PREBUILT_API_TOOLS_ASSET`) for the APK, and a standard C11 compiler (`cc`) with `-pthread` for host Linux CLI builds/tests — **no Gradle and no Android NDK**.

```bash
./tools/check-arch.sh                                      # 5-point static architecture & manifest hygiene gate
make test                                                  # Pure-JVM Logic test suites (zero android.jar)
make test-cli                                              # Host C11 CLI build + mock SEQPACKET/SCM_RIGHTS test suite (-Werror)
python3 -m unittest tools/test_gen_release_manifest.py -v  # Release manifest generator unit tests
make api-tools-asset                                       # Build static aarch64-linux-musl oronix-api-tools asset
make apk                                                   # Build, R8-shrink, embed asset, sign & run 7-point gate -> build/oronix-api.apk
make apk BUILD_TYPE=debug                                  # Build debug APK (d8 --debug, unshrunk)
make check-sync WMDROID_DIR=../../wmdroid                  # Verify 4 Java contracts + cli/jx_vapi_proto.h match wmdroid
```

[Full build, signing & verification guide →](docs/building.md)

---

## License

Oronix API is dual-licensed under **GNU GPLv3 (`GPL-3.0-only`)** and a **Commercial License**:

- **Open-Source License (`GPL-3.0-only`)**: You are free to use, modify, and redistribute Oronix API under the terms of the [GNU General Public License v3.0](LICENSE) (`GPL-3.0-only`). Any distribution or derivative work incorporating Oronix API must also be licensed under `GPL-3.0-only` with full corresponding source code.
- **Commercial License**: If you want to embed, bundle, preinstall, or distribute Oronix API inside closed-source / proprietary products, commercial apps, or OEM device firmware without complying with `GPL-3.0-only` source-disclosure obligations, you must obtain a commercial license. For commercial licensing inquiries, please contact the author via [GitHub (@qrzbing)](https://github.com/qrzbing) or [Era-Nova/oronix](https://github.com/Era-Nova/oronix).
- **Trademarks**: The **Oronix** and **Oronix API** names, logo, and branding are not granted under GPL-3.0. Modified builds or unofficial redistributions must not use the Oronix name or icon in a way that suggests official endorsement.

Contributions are welcome — please see [CONTRIBUTING.md](CONTRIBUTING.md) before submitting a pull request.
