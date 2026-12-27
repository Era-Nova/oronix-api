# Oronix API (`oronix-api`) — Contributor & AI Agent Guide

`oronix-api` (`today.honkai.oronix.api`, `minSdk=29`, `targetSdk=35`) is the standalone, **zero-`INTERNET`** Android hardware & automation companion APK and portable pure-C11 Linux CLI suite (`cli/` → static `aarch64-linux-musl` multi-call `oronix-api-tools` + 24 optional `termux-*` compat applets) for [Oronix (`Era-Nova/oronix`)](https://github.com/Era-Nova/oronix).

---

## 1. Non-Negotiable Architectural & Security Redlines

All 5 static gates in `./tools/check-arch.sh` and all 7 binary gates in `tools/verify-apk.py` **must always pass**:

1. **Zero Gradle, zero Android NDK, zero AndroidX, pure Java 11 (APK) + portable C11 (CLI)**:
   - Built strictly with `Makefile` + `aapt2` + `javac --release 11 -Xlint:deprecation` + `R8` (`d8.jar`) / `d8` + `zipalign` + `apksigner`.
   - Zero `androidx.*`, zero `android.app.AlertDialog`, zero `android.widget.Spinner` anywhere in the repo.
   - Zero wildcard internal imports (`import today.honkai.oronix...*;`). Every `.java` file's `package` must match its directory path.
2. **Zero `INTERNET` permission & strict closed permission allowlist**:
   - `AndroidManifest.xml` MUST declare **ZERO `INTERNET`** permission (physical offline isolation) and **ZERO** SMS / Call Log / Contacts / Accessibility permissions in v1.
   - Every `<uses-feature>` must set `android:required="false"`.
   - Built APK must contain **0** `lib/` or `*.so` entries and **0** `NATIVE` DEX methods.
   - Built APK bundles the static `aarch64-linux-musl` multi-call CLI asset at `assets/bin/arm64-v8a/oronix-api-tools` (DEFLATE, ELF64 LE `EM_AARCH64`, **0 `PT_INTERP`**, **0 `DT_NEEDED`**).
3. **Manifest hardening & exact 6 components**:
   - `package="today.honkai.oronix.api"`, `minSdkVersion="29"`, `targetSdkVersion="35"`, `allowBackup="false"`, `fullBackupContent="false"`, `extractNativeLibs="false"`, `usesCleartextTraffic="false"`, `<queries>` only `today.honkai.oronix`, `<meta-data today.honkai.oronix.api.PROTOCOL_VERSION="1"/>`.
   - Exact components: `ApiBridgeSetupActivity` (exported), `ApiBridgeIpcService` (exported), `ApiBridgeActionActivity` (exported, translucent, `excludeFromRecents="true"`, `noHistory="true"`, guarded by 128-bit single-use `actionToken`), `ApiBridgeForegroundService` (not exported), `ApiShareProvider` (not exported, `grantUriPermissions="true"`), `ApiNotifyActionReceiver` (not exported).
4. **Pure-JVM zero-Android boundary**:
   - Every `*Logic.java` under `java/today/honkai/oronix/api/` and all tests under `test/` must contain **0** `android.*` and **0** JUnit references (`make test` runs on host JDK 11+ without `android.jar`).
5. **Runtime security, FD ownership & concurrency invariants**:
   - **Pre-Parcel caller auth**: `ServiceStub.onTransact()` and `CallbackStub.onTransact()` verify `Binder.getCallingUid()` via `ApiBridgeVerifier.verifyPeer()` **before reading any Parcel byte**.
   - **Zero generic `Parcelable`/`Bundle` gadgets**: only primitive fields, bounded UTF-8 strings (`<= 65536`), and `ParcelFileDescriptor` (closed unconditionally in `finally`).
   - **Companion-owned per-domain policy ceiling**: 5 domains (`device`, `ui`, `location`, `camera`, `nearby`) with `POLICY_OFF (0)` / `POLICY_ASK (1)` / `POLICY_ALLOW (2)` editable only locally in `ApiBridgeSetupActivity`.
   - **Strict leaf mutex**: `ApiBridgeHub` locks must NEVER be held across Binder IPC, Android system manager calls, `PackageManager`, `BroadcastReceiver` registration, camera/sensor callbacks, or disk I/O.
   - **Zero FD / listener leaks**: cancel hooks clean up `SensorManager`, `LocationManager`, `CameraDevice`, `ImageReader`, `BluetoothLeScanner`, `ParcelFileDescriptor`, and `ApiBridgeForegroundService` leases on call finish, `TX_CANCEL`, or `DeathRecipient`.
6. **Secrets hygiene**:
   - **Never** read, print, log, or commit `keystore.properties`, `*.jks`, or `~/.config/nix-config/secrets/`.

---

## 2. Frozen Contract Sync Workflow

The 4 vendored Java contract files (`CompanionPackageVerifier.java`, `ApiBridgeLogic.java`, `ApiBridgeProtocol.java`, `ApiBridgeVerifier.java`) and `cli/jx_vapi_proto.h` form the frozen v1 contract synced byte-for-byte with `wmdroid` (`make check-sync WMDROID_DIR=../../wmdroid`). Never break `PROTOCOL_VERSION = 1` descriptors, transaction codes, or `struct vapi_msg_hdr` (24B) layout.

---

## 3. Common Commands

```bash
./tools/check-arch.sh                                      # 5-point static architecture & manifest gate
make test                                                  # Pure-JVM Logic tests (no android.jar)
make test-cli                                              # Host C11 CLI build + mock server test suite (-Werror)
python3 -m unittest tools/test_gen_release_manifest.py -v  # Release manifest generator tests
make api-tools-asset                                       # Static aarch64-linux-musl oronix-api-tools
make apk                                                   # Signed Release APK + 7-point binary gate
make apk BUILD_TYPE=debug                                  # Debug APK
make verify-apk                                            # Re-run 7-point binary gate
```
