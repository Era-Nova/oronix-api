[← README](../README.md) | English | [简体中文](zh-CN/security-and-protocol.md)

# Security Architecture & Frozen Wire Protocols (v1)

Oronix API (`today.honkai.oronix.api`) is engineered around **zero-`INTERNET` physical offline isolation**, **Linux kernel UID separation**, **pre-Parcel mutual single-signer authentication**, **companion-owned 5-domain policy ceilings**, **Android 14/15 BAL-safe `actionToken` trampolines**, **on-demand hardware foreground services**, and two frozen v1 wire contracts shared byte-for-byte with [Oronix](https://github.com/Era-Nova/oronix) (`today.honkai.oronix`): **Binder IPC v1** (`ApiBridgeProtocol`) and **`VAPI_MAGIC` (`"API1"`)** (`cli/jx_vapi_proto.h`).

---

## 1. Process Isolation & Manifest Hardening

```mermaid
flowchart LR
    subgraph Guest["Linux Container (janux)"]
        CLI["oronix-api / 24 termux-* applets"]
    end

    subgraph Host["today.honkai.oronix (Linux UID A · Internet-Capable)"]
        Server["ApiServer (SOCK_SEQPACKET + SCM_RIGHTS)"]
        Client["ApiBridgeClient"]
        Server <--> Client
    end

    subgraph Companion["today.honkai.oronix.api (Linux UID B · Zero INTERNET)"]
        IPC["ApiBridgeIpcService (ServiceStub)"]
        Hub["ApiBridgeHub (Leaf Mutex + 5-Domain Policy + Audit)"]
        Setup["ApiBridgeSetupActivity (Local Policy & Permissions UI)"]
        Action["ApiBridgeActionActivity (128-bit actionToken Trampoline)"]
        FGS["ApiBridgeForegroundService (On-Demand FGS + Stop All)"]
        Share["ApiShareProvider (Read-Only O_NOFOLLOW)"]
        Recv["ApiNotifyActionReceiver (FLAG_IMMUTABLE Actions)"]
        IPC <--> Hub
        Setup --> Hub
        Hub --> Action
        Hub --> FGS
        Hub --> Share
        Recv --> Hub
    end

    CLI -- "VAPI_MAGIC ('API1') /run/user/0/api.sock" --> Server
    Client -- "IApiBridgeService (Pre-Parcel Single-Signer Auth)" --> IPC
    Hub -- "IApiBridgeCallback (FLAG_ONEWAY)" --> Client
```

### Static & Binary Hardening Invariants

Enforced statically by [`tools/check-arch.sh`](../tools/check-arch.sh) and on every built APK by [`tools/verify-apk.py`](../tools/verify-apk.py):

- **Zero `INTERNET` & strict 19-permission closed allowlist**: `AndroidManifest.xml` declares **0 `INTERNET`** permission and **0** `<permission*>` declarations. v1 explicitly forbids SMS (`READ_SMS`, `SEND_SMS`, `RECEIVE_SMS`), Call Log (`READ_CALL_LOG`, `WRITE_CALL_LOG`, `CALL_PHONE`), Contacts (`READ_CONTACTS`, `WRITE_CONTACTS`), and Accessibility (`BIND_ACCESSIBILITY_SERVICE`). Only the exact 19 hardware, FGS, and UI permissions below are permitted:
  - UI & device: `POST_NOTIFICATIONS`, `VIBRATE`, `USE_BIOMETRIC`
  - Location & Wi-Fi/Network: `ACCESS_NETWORK_STATE`, `ACCESS_WIFI_STATE`, `CHANGE_WIFI_STATE`, `ACCESS_COARSE_LOCATION`, `ACCESS_FINE_LOCATION`
  - Camera: `CAMERA`
  - Nearby hardware: `BLUETOOTH` (`maxSdkVersion="30"`), `BLUETOOTH_ADMIN` (`maxSdkVersion="30"`), `BLUETOOTH_SCAN`, `BLUETOOTH_CONNECT`, `NFC`, `TRANSMIT_IR`
  - Foreground services: `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_LOCATION`, `FOREGROUND_SERVICE_CAMERA`, `FOREGROUND_SERVICE_SPECIAL_USE`
- **Optional hardware features**: All 12 `<uses-feature>` declarations (`camera`, `camera.any`, `camera.flash`, `location`, `location.gps`, `location.network`, `wifi`, `bluetooth`, `bluetooth_le`, `nfc`, `consumerir`, `fingerprint`) set `android:required="false"`.
- **Exact 6 components with strict export discipline**:
  - Exported (3): `ApiBridgeSetupActivity` (`launchMode="singleTop"`), `ApiBridgeIpcService`, and `ApiBridgeActionActivity` (translucent, `excludeFromRecents="true"`, `noHistory="true"`, `taskAffinity=""`, guarded by single-use 128-bit `actionToken`).
  - Non-exported (3): `ApiBridgeForegroundService` (`foregroundServiceType="location|camera|specialUse"`, `PROPERTY_SPECIAL_USE_FGS_SUBTYPE`), `ApiShareProvider` (`authorities="today.honkai.oronix.api.share"`, `grantUriPermissions="true"`), and `ApiNotifyActionReceiver`.
- **Hardened `<application>` & metadata**: `package="today.honkai.oronix.api"`, `minSdkVersion="29"`, `targetSdkVersion="35"`, `allowBackup="false"`, `fullBackupContent="false"`, `extractNativeLibs="false"`, `usesCleartextTraffic="false"`, `<queries>` strictly limited to `today.honkai.oronix`, and `<meta-data android:name="today.honkai.oronix.api.PROTOCOL_VERSION" android:value="1" />`.
- **Pure Java 11 APK + verified static ARM64 CLI asset**: `0` `lib/` or `*.so` ZIP entries, `0` `NATIVE` DEX methods, `0` `Landroidx/` / `AlertDialog` / `Spinner` type references. Bundles the DEFLATE-compressed static `aarch64-linux-musl` multi-call binary at `assets/bin/arm64-v8a/oronix-api-tools` (verified by Gate 6 for `ELF64 LE EM_AARCH64`, `0 PT_INTERP`, and `0 DT_NEEDED`; never executed by the companion APK itself).

---

## 2. Pre-Parcel Mutual Single-Signer & Exclusive-UID Authentication

Both `ApiBridgeProtocol.ServiceStub.onTransact()` and `ApiBridgeProtocol.CallbackStub.onTransact()` invoke `isCallerAuthorized(Binder.getCallingUid())` **before reading a single Parcel byte**. Unauthorized callers receive `SecurityException` immediately.

Verification is performed by the shared `CompanionPackageVerifier` (via `ApiBridgeVerifier`):

1. Wraps `PackageManager` queries in `Binder.clearCallingIdentity()` / `Binder.restoreCallingIdentity()`.
2. Enforces multi-user / work-profile safe application UID checks: `uid >= FIRST_APPLICATION_UID && (uid % 100_000) >= FIRST_APPLICATION_UID && uid != Process.myUid()`.
3. Enforces exclusive single-package UID ownership (`getPackagesForUid(uid).length == 1` matching `today.honkai.oronix` or `today.honkai.oronix.api`).
4. Verifies `PackageManager.checkSignatures() == SIGNATURE_MATCH`, rejects multi-signer APKs (`signingInfo.hasMultipleSigners()` or `getApkContentsSigners().length != 1`), and performs constant-time SHA-256 comparison via `MessageDigest.isEqual()`.

In addition, the Binder wire format uses **zero generic `Parcelable` or `Bundle` deserialization gadgets**: every transaction carries strictly primitive `int32` fields, bounds-checked UTF-8 strings (`<= MAX_JSON_BYTES = 65536`), and optional `ParcelFileDescriptor` read directly via `ParcelFileDescriptor.CREATOR.createFromParcel()` with guaranteed `closeQuietly()` on every error path.

---

## 3. Runtime Security, Policy Ceiling, BAL-Safe UI & Resource Isolation

### Companion-Owned 5-Domain Policy Ceiling & Privacy Mode

- `ApiBridgeHub` persists `global_enabled` (default `true`) and `domain_policy_packed` in companion-private `apibridge_prefs`. Each of the 5 domains occupies 2 bits (`0 = POLICY_OFF`, `1 = POLICY_ASK`, `2 = POLICY_ALLOW`; invalid bit value `3` is normalized closed to `POLICY_OFF`).
- **Default ceilings**: `device = ALLOW (2)`, `ui = ASK (1)`, `location = OFF (0)`, `camera = OFF (0)`, `nearby = OFF (0)`.
- Only local user interaction in `ApiBridgeSetupActivity` can change the master switch or any domain ceiling. Oronix and Linux guests cannot escalate policy over IPC.
- Toggling the master switch off cancels all active calls (`ERR_DISABLED`); setting a domain to `POLICY_OFF` cancels all active calls in that domain (`ERR_POLICY_DENIED`). After a user approves a `POLICY_ASK` prompt, `ApiBridgeHub` re-evaluates policy under lock before dispatching the handler to close TOCTOU windows.
- **Privacy Mode gating**: When Oronix sets `INVOKE_FLAG_PRIVACY_LOCKED` (`1 << 2`), calls targeting any of the 4 privacy-sensitive domains (`ui`, `location`, `camera`, `nearby`) are rejected immediately with `ERR_PRIVACY_LOCKED` (`-EACCES`).

### BAL-Safe `ApiBridgeActionActivity` & 128-Bit `actionToken`

Android 14/15 enforces strict Background Activity Launch (BAL) restrictions. `ApiBridgeActionActivity` handles confirmation (`confirm`), user dialogs (`dialog`), biometric prompts (`biometric`), share choosers (`share`), and runtime permission prompts (`permission`) without violating BAL:

1. `ApiBridgeHub` mints a cryptographically random 128-bit lowercase hex `actionToken` (`ACTION_TOKEN_HEX_LEN = 32`, `ACTION_TOKEN_TTL_MS = 30_000` ms) and emits `EVENT_ACTION_REQUIRED` (`event_type = 2`) with `action_token`, `action_kind`, `component_package`, `component_class`, `extra_key` (`today.honkai.oronix.api.EXTRA_ACTION_TOKEN`), and `ttl_ms`.
2. When the host sets `INVOKE_FLAG_HOST_FOREGROUND` (`1 << 1`), Oronix launches `ApiBridgeActionActivity` from the foreground with `EXTRA_ACTION_TOKEN`.
3. When the host is backgrounded, `ApiBridgeHub` checks `POST_NOTIFICATIONS`: if granted, it posts a high-importance actionable notification (`FLAG_IMMUTABLE` `PendingIntent`s; deny/dismiss routed to non-exported `ApiNotifyActionReceiver`); if denied, the call fails immediately with `ERR_BACKGROUND_RESTRICTED` (`-EPERM`).
4. `ApiBridgeActionActivity.onCreate()` atomically claims the token (`AtomicBoolean claimed`). Missing, invalid, replayed, cancelled, or expired tokens terminate silently via `finish()` with zero UI rendered.

### On-Demand Hardware Foreground Service (`ApiBridgeForegroundService`)

- Hardware-intensive calls (`device.sensor.stream`, `location.get`, `location.watch`, `camera.photo`) acquire a reference-counted FGS lease (`FGS_MASK_SPECIAL_USE`, `FGS_MASK_LOCATION`, `FGS_MASK_CAMERA`).
- Before entering foreground, `ApiPolicyStateLogic.computeEffectiveFgsMask()` masks the requested types against currently granted runtime permissions and Android API level (falling back cleanly to `FOREGROUND_SERVICE_TYPE_SPECIAL_USE` on API 34+).
- Both `onTimeout(int)` and `onTimeout(int, int)` cancel all FGS-leased active calls (`ERR_TIMEOUT`) and stop the service.
- The persistent notification and `ApiBridgeSetupActivity` both provide a one-tap **Stop All** kill-switch that cancels all active calls and pending action prompts and stops `ApiBridgeForegroundService`.

### Hardened `ApiShareProvider` & Zero-Leak FD Handoff

- **`ui.share` staging (`ApiShareProvider`)**:
  - Copies caller-supplied `inPfd` into a private `0600` file under `<cacheDir>/share/<32hex>` created with `O_CREAT | O_EXCL | O_WRONLY | O_NOFOLLOW` (hard limit `64 MiB`, `30 min` TTL, max 16 staged files) and closes `inPfd` unconditionally in `finally`.
  - `insert()`, `update()`, and `delete()` throw `UnsupportedOperationException`.
  - `openFile(uri, mode)` strictly requires `mode = "r"`, validates authority (`today.honkai.oronix.api.share`) and 32-char hex token, verifies canonical containment inside `<cacheDir>/share`, calls `Os.lstat()` to reject symlinks, non-regular files, and expired files, opens with `O_RDONLY | O_NOFOLLOW`, and verifies `Os.fstat()` `(st_dev, st_ino)` matches `lstat` before returning `ParcelFileDescriptor.dup(rawFd)`.
- **`camera.photo` JPEG FD handoff (`CameraApiHandlers`)**:
  - Writes captured Camera2 JPEG bytes to a private `0600` temp file in `<cacheDir>`, opens a read-only `ParcelFileDescriptor`, immediately unlinks the path (POSIX keeps the inode alive until the FD closes), and delivers the FD via `TX_CB_RESULT`. `CallbackProxy.sendResult()` closes its local copy unconditionally in `finally`.

### Concurrency, Leaf Mutex & Deterministic Cleanup

- `ApiBridgeHub.lock` is a strict leaf mutex and is **never** held across Binder IPC (`linkToDeath`, `unlinkToDeath`, `FLAG_ONEWAY` callbacks), `SharedPreferences` I/O, Android system managers, `BroadcastReceiver` registration, callbacks, or cancel hooks.
- Bounded runtime limits: `MAX_CONCURRENT_CALLS = 16`, `MAX_AUDIT_ENTRIES = 64` (in-memory ring buffer), `MAX_JSON_DEPTH = 16`, `MAX_JSON_BYTES = 65536`.
- Fair exclusive resource gates (`camera_torch`, `dialog_ui`, `biometric`, `tts`, `vibrate`, `bt_scan`) prevent conflicting hardware operations and wake immediately on call cancellation.
- Per-call cancel hooks deterministically release `SensorManager`, `LocationManager`, `CameraDevice`, `ImageReader`, `BluetoothLeScanner`, `ParcelFileDescriptor`, pending `ApiBridgeActionActivity` prompts, and FGS leases on normal completion, `TX_CANCEL`, policy downgrade, or host `DeathRecipient`.

---

## 4. Frozen Binder IPC v1 Wire Contract (`ApiBridgeProtocol`)

| Constant | Value |
| :--- | :--- |
| `PROTOCOL_VERSION` | `1` (`today.honkai.oronix.api.PROTOCOL_VERSION`) |
| `SERVICE_DESCRIPTOR` | `"today.honkai.oronix.api.IApiBridgeService"` |
| `CALLBACK_DESCRIPTOR` | `"today.honkai.oronix.api.IApiBridgeCallback"` |

### `IApiBridgeService` (Host → Companion)

| Transaction | Code | Mode | Request Parcel *(after interface token)* | Reply Parcel |
| :--- | :--- | :--- | :--- | :--- |
| `TX_GET_STATUS` | `FIRST_CALL_TRANSACTION + 0` (`1`) | Sync | *(none)* | `noException`, `int32 protocolVersion`, `int32 statusFlags`, `int32 domainPolicyPacked` |
| `TX_REGISTER_SESSION` | `FIRST_CALL_TRANSACTION + 1` (`2`) | Sync | `int32 clientProtocolVersion`, `IBinder callbackBinder` | `noException`, `int32 protocolVersion`, `int32 sessionToken`, `int32 statusFlags`, `int32 domainPolicyPacked` |
| `TX_UNREGISTER_SESSION` | `FIRST_CALL_TRANSACTION + 2` (`3`) | `FLAG_ONEWAY` | `int32 sessionToken` | *(none)* |
| `TX_LIST_CAPABILITIES` | `FIRST_CALL_TRANSACTION + 3` (`4`) | Sync | `int32 sessionToken` | `noException`, `int32 statusFlags`, `int32 domainPolicyPacked`, `string capabilitiesJson (<= 65536)` |
| `TX_INVOKE` | `FIRST_CALL_TRANSACTION + 4` (`5`) | Sync accept | `int32 sessionToken`, `int32 callId`, `int32 invokeFlags`, `string method (<= 64)`, `string jsonArgs (<= 65536)`, `int32 hasFd (0\|1)`, optional `ParcelFileDescriptor` | `noException`, `int32 acceptCode` (`0 = INVOKE_ACCEPTED`) |
| `TX_CANCEL` | `FIRST_CALL_TRANSACTION + 5` (`6`) | `FLAG_ONEWAY` | `int32 sessionToken`, `int32 callId` | *(none)* |

### `IApiBridgeCallback` (Companion → Host)

| Transaction | Code | Mode | Request Parcel *(after interface token)* |
| :--- | :--- | :--- | :--- |
| `TX_CB_STATE_CHANGED` | `FIRST_CALL_TRANSACTION + 0` (`1`) | `FLAG_ONEWAY` | `int32 sessionToken`, `int32 statusFlags`, `int32 domainPolicyPacked` |
| `TX_CB_EVENT` | `FIRST_CALL_TRANSACTION + 1` (`2`) | `FLAG_ONEWAY` | `int32 sessionToken`, `int32 callId`, `int32 eventType`, `string jsonPayload (<= 65536)` |
| `TX_CB_RESULT` | `FIRST_CALL_TRANSACTION + 2` (`3`) | `FLAG_ONEWAY` | `int32 sessionToken`, `int32 callId`, `int32 resultCode`, `string jsonPayload (<= 65536)`, `int32 hasFd (0\|1)`, optional `ParcelFileDescriptor` |

### Bitfields & Constants (`ApiBridgeLogic`)

**`statusFlags`**:

| Bits | Mask | Constant | Meaning |
| ---: | :--- | :--- | :--- |
| `0` | `0x000001` | `STATUS_SERVICE_READY` | Companion hub initialized and ready |
| `1` | `0x000002` | `STATUS_GLOBAL_ENABLED` | Companion master switch is enabled |
| `2` | `0x000004` | `STATUS_FGS_ACTIVE` | One or more hardware FGS leases are active |
| `16..21` | `0x3F0000` | `STATUS_ACTIVE_CALLS_MASK` (`<< 16`) | Currently executing calls (`0..63`) |

**`domainPolicyPacked`**: 2 bits per domain at shift `domain * 2` (`0=device`, `1=ui`, `2=location`, `3=camera`, `4=nearby`): `0 = POLICY_OFF`, `1 = POLICY_ASK`, `2 = POLICY_ALLOW` (`3` clamped to `POLICY_OFF`).

**`invokeFlags`**: `INVOKE_FLAG_STREAM (1 << 0)`, `INVOKE_FLAG_HOST_FOREGROUND (1 << 1)`, `INVOKE_FLAG_PRIVACY_LOCKED (1 << 2)`.

**`eventType`**: `EVENT_DATA (1)`, `EVENT_ACTION_REQUIRED (2)`, `EVENT_PROGRESS (3)`.

**Protocol Result Codes & Linux `errno` Mapping**:

| Code | Constant | Name | Linux `errno` |
| ---: | :--- | :--- | :--- |
| `0` | `RESULT_OK` / `INVOKE_ACCEPTED` | `ok` | `0` |
| `1` | `ERR_DISABLED` | `disabled` | `-13` (`-EACCES`) |
| `2` | `ERR_POLICY_DENIED` | `policy_denied` | `-13` (`-EACCES`) |
| `3` | `ERR_NO_PERMISSION` | `no_permission` | `-1` (`-EPERM`) |
| `4` | `ERR_PRIVACY_LOCKED` | `privacy_locked` | `-13` (`-EACCES`) |
| `5` | `ERR_INVALID_ARGS` | `invalid_args` | `-22` (`-EINVAL`) |
| `6` | `ERR_UNKNOWN_METHOD` | `unknown_method` | `-38` (`-ENOSYS`) |
| `7` | `ERR_UNSUPPORTED` | `unsupported` | `-19` (`-ENODEV`) |
| `8` | `ERR_BUSY` | `busy` | `-16` (`-EBUSY`) |
| `9` | `ERR_TIMEOUT` | `timeout` | `-110` (`-ETIMEDOUT`) |
| `10` | `ERR_CANCELLED` | `cancelled` | `-125` (`-ECANCELED`) |
| `11` | `ERR_SECURITY` | `security_error` | `-13` (`-EACCES`) |
| `12` | `ERR_TOO_MANY_CALLS` | `too_many_calls` | `-11` (`-EAGAIN`) |
| `13` | `ERR_BACKGROUND_RESTRICTED` | `background_restricted` | `-1` (`-EPERM`) |
| `14` | `ERR_INTERNAL` | `internal_error` | `-5` (`-EIO`) |
| `15` | `ERR_USER_DENIED` | `user_denied` | `-13` (`-EACCES`) |

---

## 5. Frozen Native Unix Socket Protocol (`cli/jx_vapi_proto.h`)

Shared byte-for-byte with `wmdroid/janux/include/jx_vapi_proto.h` (`make check-sync`), used between `oronix-api-tools` inside the Linux container and Oronix host `ApiServer` over `AF_UNIX` `SOCK_SEQPACKET` + `SCM_RIGHTS` (default path `/run/user/0/api.sock`, read-only tools mount `/run/oronix/api-tools`):

- **Magic & limits**: `VAPI_MAGIC = 0x41504931U` (`"API1"`), `VAPI_PROTO_VER = 1U`, `VAPI_MAX_PAYLOAD_LEN = 65536U` (64 KiB), `VAPI_DEFAULT_TIMEOUT_MS = 15000U`, `VAPI_ACTION_TIMEOUT_MS = 65000U`.
- **Packet header (`struct vapi_msg_hdr`, exact 24 B, `_Static_assert`)**:
  ```c
  struct vapi_msg_hdr {
      uint32_t magic;       /* VAPI_MAGIC ("API1") */
      uint16_t version;     /* VAPI_PROTO_VER (1) */
      uint16_t msg_type;    /* VAPI_MSG_* */
      uint32_t flags;       /* VAPI_FLAG_* bitmask */
      uint32_t req_id;      /* Client-chosen non-zero request identifier */
      int32_t  err;         /* 0 on success, negative Linux errno on error */
      uint32_t payload_len; /* Trailing UTF-8 JSON bytes (<= VAPI_MAX_PAYLOAD_LEN) */
  };
  ```
- **Message types**:
  - `VAPI_MSG_REQ (1)`: Guest → Host JSON `{"method":...,"params":{...}}` + optional `SCM_RIGHTS` FD (e.g., `ui.share`).
  - `VAPI_MSG_RESP (2)`: Host → Guest final JSON `{"ok":...,"code":...,"data":...}` + optional `SCM_RIGHTS` FD (e.g., `camera.photo`).
  - `VAPI_MSG_EVENT (3)`: Host → Guest streaming or intermediate JSON event (`VAPI_EVENT_DATA = 1`, `VAPI_EVENT_ACTION_REQUIRED = 2`, `VAPI_EVENT_PROGRESS = 3`).
  - `VAPI_MSG_CANCEL (4)`: Guest → Host cancellation for an active `req_id` (emitted on `SIGINT`/`SIGTERM` or early stream termination).
- **Flags**: `VAPI_FLAG_HAS_FD (1 << 0)`, `VAPI_FLAG_STREAM (1 << 1)`, `VAPI_FLAG_EOF (1 << 2)`, `VAPI_FLAG_ACTION_WAIT (1 << 3)`.
- **Static multi-call binary (`cli/oronix_api_tools_main.c`)**: Combines `oronix-api` and all 24 `termux-*` compat applets (`cli/termux_compat.c`) into `assets/bin/arm64-v8a/oronix-api-tools`, dispatching on `basename(argv[0])` or `argv[1]`.
