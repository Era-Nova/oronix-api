[← README](../../README_zh.md) | [English](../security-and-protocol.md) | 简体中文

# 安全架构与冻结线缆协议规范（v1）

Oronix API（`today.honkai.oronix.api`）围绕 **零 `INTERNET` 物理断网隔离**、**Linux 内核 UID 隔离**、**读取 Parcel 前双向单签名鉴权**、**伴侣独占 5 域策略上限**、**Android 14/15 BAL-Safe `actionToken` 跳板**、**按需硬件前台服务** 以及与 [Oronix](https://github.com/Era-Nova/oronix)（`today.honkai.oronix`）逐字节同步的两套冻结 v1 协议设计：**Binder IPC v1**（`ApiBridgeProtocol`）与 **`VAPI_MAGIC`（`"API1"`）**（`cli/jx_vapi_proto.h`）。

---

## 1. 进程隔离与 Manifest 安全加固

```mermaid
flowchart LR
    subgraph Guest["Linux 容器 (janux)"]
        CLI["oronix-api / 24 个 termux-* 兼容命令"]
    end

    subgraph Host["today.honkai.oronix (Linux UID A · 可联网)"]
        Server["ApiServer (SOCK_SEQPACKET + SCM_RIGHTS)"]
        Client["ApiBridgeClient"]
        Server <--> Client
    end

    subgraph Companion["today.honkai.oronix.api (Linux UID B · 零 INTERNET)"]
        IPC["ApiBridgeIpcService (ServiceStub)"]
        Hub["ApiBridgeHub (叶互斥锁 + 5 域策略 + 审计)"]
        Setup["ApiBridgeSetupActivity (本地策略与权限面板)"]
        Action["ApiBridgeActionActivity (128 位 actionToken 跳板)"]
        FGS["ApiBridgeForegroundService (按需 FGS + 全部停止)"]
        Share["ApiShareProvider (只读 O_NOFOLLOW)"]
        Recv["ApiNotifyActionReceiver (FLAG_IMMUTABLE 动作)"]
        IPC <--> Hub
        Setup --> Hub
        Hub --> Action
        Hub --> FGS
        Hub --> Share
        Recv --> Hub
    end

    CLI -- "VAPI_MAGIC ('API1') /run/user/0/api.sock" --> Server
    Client -- "IApiBridgeService (读 Parcel 前单签名鉴权)" --> IPC
    Hub -- "IApiBridgeCallback (FLAG_ONEWAY)" --> Client
```

### 静态与产物门禁不变量

由 [`tools/check-arch.sh`](../../tools/check-arch.sh) 与 [`tools/verify-apk.py`](../../tools/verify-apk.py) 双重强制校验：

- **零 `INTERNET` 与严格 19 项封闭权限白名单**：`AndroidManifest.xml` 声明 **0** 项 `INTERNET` 权限与 **0** 个 `<permission*>` 定义；v1 明令禁止短信（`READ_SMS`、`SEND_SMS`、`RECEIVE_SMS`）、通话记录（`READ_CALL_LOG`、`WRITE_CALL_LOG`、`CALL_PHONE`）、通讯录（`READ_CONTACTS`、`WRITE_CONTACTS`）与无障碍（`BIND_ACCESSIBILITY_SERVICE`），仅允许以下精确 19 项权限：
  - 交互与设备：`POST_NOTIFICATIONS`、`VIBRATE`、`USE_BIOMETRIC`
  - 定位与 Wi-Fi/网络：`ACCESS_NETWORK_STATE`、`ACCESS_WIFI_STATE`、`CHANGE_WIFI_STATE`、`ACCESS_COARSE_LOCATION`、`ACCESS_FINE_LOCATION`
  - 相机：`CAMERA`
  - 近场硬件：`BLUETOOTH`（`maxSdkVersion="30"`）、`BLUETOOTH_ADMIN`（`maxSdkVersion="30"`）、`BLUETOOTH_SCAN`、`BLUETOOTH_CONNECT`、`NFC`、`TRANSMIT_IR`
  - 前台服务：`FOREGROUND_SERVICE`、`FOREGROUND_SERVICE_LOCATION`、`FOREGROUND_SERVICE_CAMERA`、`FOREGROUND_SERVICE_SPECIAL_USE`
- **全部硬件特性非必需**：全部 12 个 `<uses-feature>`（`camera`、`camera.any`、`camera.flash`、`location`、`location.gps`、`location.network`、`wifi`、`bluetooth`、`bluetooth_le`、`nfc`、`consumerir`、`fingerprint`）均设置 `android:required="false"`。
- **精确 6 个组件与严格导出规则**：
  - 导出组件（3）：`ApiBridgeSetupActivity`（`launchMode="singleTop"`）、`ApiBridgeIpcService` 与 `ApiBridgeActionActivity`（半透明、`excludeFromRecents="true"`、`noHistory="true"`、`taskAffinity=""`，由单次 128 位 `actionToken` 守卫）。
  - 非导出组件（3）：`ApiBridgeForegroundService`（`foregroundServiceType="location|camera|specialUse"`，`PROPERTY_SPECIAL_USE_FGS_SUBTYPE`）、`ApiShareProvider`（`authorities="today.honkai.oronix.api.share"`，`grantUriPermissions="true"`）与 `ApiNotifyActionReceiver`。
- **加固 `<application>` 与协议元数据**：`package="today.honkai.oronix.api"`、`minSdkVersion="29"`、`targetSdkVersion="35"`、`allowBackup="false"`、`fullBackupContent="false"`、`extractNativeLibs="false"`、`usesCleartextTraffic="false"`、`<queries>` 仅包含 `today.honkai.oronix`，并声明 `today.honkai.oronix.api.PROTOCOL_VERSION = 1`。
- **纯 Java 11 APK + 静态 ARM64 CLI 资产门禁**：APK 中 **0** 个 `lib/` 或 `*.so` 条目、**0** 个 `NATIVE` DEX 方法、**0** 个 `Landroidx/` / `AlertDialog` / `Spinner` 类型引用；内嵌 DEFLATE 压缩的静态 `aarch64-linux-musl` 多合一资产 `assets/bin/arm64-v8a/oronix-api-tools`（由门禁 6 严格校验 `ELF64 LE EM_AARCH64`、`0 PT_INTERP` 与 `0 DT_NEEDED`，伴生 APK 自身绝不执行该资产）。

---

## 2. 读取 Parcel 前双向单签名与独占 UID 鉴权

`ApiBridgeProtocol.ServiceStub.onTransact()` 与 `ApiBridgeProtocol.CallbackStub.onTransact()` 均在**读取任何 Parcel 字节之前**调用 `isCallerAuthorized(Binder.getCallingUid())`，未授权调用立即抛出 `SecurityException`。

底层通过共享 `CompanionPackageVerifier`（由 `ApiBridgeVerifier` 封装）执行：

1. 所有 `PackageManager` 查询均以 `Binder.clearCallingIdentity()` / `restoreCallingIdentity()` 隔离调用者身份。
2. 多用户 / 工作资料安全的 Application UID 检查：`uid >= FIRST_APPLICATION_UID && (uid % 100_000) >= FIRST_APPLICATION_UID && uid != Process.myUid()`。
3. 强制独占单包 UID（`getPackagesForUid(uid).length == 1` 且精确匹配对端包名 `today.honkai.oronix` 或 `today.honkai.oronix.api`）。
4. 同时校验 `checkSignatures() == SIGNATURE_MATCH`、显式拒绝多签名 APK（`hasMultipleSigners()` 或 `getApkContentsSigners().length != 1`），并以 `MessageDigest.isEqual()` 常量时间比对唯一签名证书 SHA-256。

此外，Binder 线缆格式**彻底杜绝通用 `Parcelable` / `Bundle` 反序列化攻击面**：所有事务仅包含基础 `int32`、有界 UTF-8 字符串（`<= MAX_JSON_BYTES = 65536`）以及直接通过 `ParcelFileDescriptor.CREATOR.createFromParcel()` 解析的可选 `ParcelFileDescriptor`，所有错误路径均保证调用 `closeQuietly()`。

---

## 3. 运行时安全、策略上限、BAL-Safe 跳板与资源隔离

### 伴侣独占 5 域策略上限与隐私模式

- `ApiBridgeHub` 在伴侣私有配置 `apibridge_prefs` 中持久化 `global_enabled`（默认 `true`）与 `domain_policy_packed`。5 个能力域各占 2 位（`0 = POLICY_OFF`、`1 = POLICY_ASK`、`2 = POLICY_ALLOW`；非法值 `3` 自动归一化收紧为 `POLICY_OFF`）。
- **默认上限**：`device = ALLOW (2)`、`ui = ASK (1)`、`location = OFF (0)`、`camera = OFF (0)`、`nearby = OFF (0)`。
- 仅本地 `ApiBridgeSetupActivity` 中的用户操作可以修改总开关或分域策略，Oronix 与 Linux 客体无法通过 IPC 提权。
- 关闭总开关会立即取消所有活动调用（`ERR_DISABLED`）；将某域设为 `POLICY_OFF` 会立即取消该域内所有活动调用（`ERR_POLICY_DENIED`）。`POLICY_ASK` 弹窗经用户批准后、执行处理器前，会重新加锁复检策略以关闭 TOCTOU 竞态窗口。
- **隐私模式门控**：当宿主置位 `INVOKE_FLAG_PRIVACY_LOCKED`（`1 << 2`）时，所有 4 个隐私敏感域（`ui`、`location`、`camera`、`nearby`）的调用均直接拒绝并返回 `ERR_PRIVACY_LOCKED`（`-EACCES`）。

### BAL-Safe `ApiBridgeActionActivity` 与 128 位 `actionToken`

为严格遵守 Android 14/15 后台 Activity 启动限制（BAL），`ApiBridgeActionActivity` 承载确认弹窗（`confirm`）、交互对话框（`dialog`）、生物识别（`biometric`）、系统分享（`share`）与运行时权限申请（`permission`）：

1. `ApiBridgeHub` 使用 `SecureRandom` 生成 128 位小写十六进制 `actionToken`（`ACTION_TOKEN_HEX_LEN = 32`，`ACTION_TOKEN_TTL_MS = 30_000` ms），并发送 `EVENT_ACTION_REQUIRED`（`event_type = 2`），附带 `action_token`、`action_kind`、`component_package`、`component_class`、`extra_key`（`today.honkai.oronix.api.EXTRA_ACTION_TOKEN`）与 `ttl_ms`。
2. 当宿主带有 `INVOKE_FLAG_HOST_FOREGROUND`（`1 << 1`）时，由处于前台的 Oronix 携带 `EXTRA_ACTION_TOKEN` 直接拉起 `ApiBridgeActionActivity`。
3. 当宿主位于后台时，`ApiBridgeHub` 检查 `POST_NOTIFICATIONS`：已授权则投递高优先级可操作通知（全部 `PendingIntent` 使用 `FLAG_IMMUTABLE`，拒绝/划掉广播交由非导出 `ApiNotifyActionReceiver` 处理）；未授权则直接返回 `ERR_BACKGROUND_RESTRICTED`（`-EPERM`）。
4. `ApiBridgeActionActivity.onCreate()` 以 `AtomicBoolean` 原子认领令牌；缺失、非法、重放、已取消或超时的令牌直接静默 `finish()`，不展示任何界面。

### 按需硬件前台服务（`ApiBridgeForegroundService`）

- 传感器流、定位与拍照等硬件调用（`device.sensor.stream`、`location.get`、`location.watch`、`camera.photo`）按需获取引用计数的 FGS 租约（`FGS_MASK_SPECIAL_USE`、`FGS_MASK_LOCATION`、`FGS_MASK_CAMERA`）。
- 启动前台服务前通过 `ApiPolicyStateLogic.computeEffectiveFgsMask()` 按当前已授运行时权限与 API 级别动态掩码 `foregroundServiceType`（API 34+ 必要时安全回退至 `FOREGROUND_SERVICE_TYPE_SPECIAL_USE`）。
- 完整覆写 `onTimeout(int)` 与 `onTimeout(int, int)`，超时即取消所有持有 FGS 租约的活动调用（`ERR_TIMEOUT`）并停止服务。
- 持续前台通知与 `ApiBridgeSetupActivity` 均提供一键 **全部停止（Stop All）** 急停开关，立即取消全部活动调用与待决交互并停止 `ApiBridgeForegroundService`。

### 加固 `ApiShareProvider` 与零泄漏 FD 移交

- **`ui.share` 文件暂存（`ApiShareProvider`）**：
  - 将调用方传入的 `inPfd` 拷贝至 `<cacheDir>/share/<32hex>`（`O_CREAT | O_EXCL | O_WRONLY | O_NOFOLLOW`，权限 `0600`，上限 `64 MiB`，`30 分钟` TTL，最多保留 16 个文件），并在 `finally` 中无条件关闭 `inPfd`。
  - `insert()`、`update()`、`delete()` 一律抛出 `UnsupportedOperationException`。
  - `openFile(uri, mode)` 强制要求 `mode == "r"`，校验 authority（`today.honkai.oronix.api.share`）与 32 位十六进制令牌、规范路径根约束，先以 `Os.lstat()` 拒绝符号链接、非常规文件与过期文件，再以 `O_RDONLY | O_NOFOLLOW` 打开，并复核 `Os.fstat()` `(st_dev, st_ino)` 与 `lstat` 一致后才返回 `ParcelFileDescriptor.dup(rawFd)`。
- **`camera.photo` JPEG FD 移交（`CameraApiHandlers`）**：
  - 将 Camera2 采集的 JPEG 写入 `<cacheDir>` 下 `0600` 临时文件，以 `MODE_READ_ONLY` 打开 `ParcelFileDescriptor` 后立即 `delete()`（POSIX 保持 inode 存活直至 FD 关闭），再经 `TX_CB_RESULT` 移交宿主；`CallbackProxy.sendResult()` 在 `finally` 中无条件关闭伴侣侧副本。

### 并发边界、严格叶互斥锁与确定性清理

- `ApiBridgeHub.lock` 为严格叶互斥锁，**绝不**跨越 Binder IPC（`linkToDeath`、`unlinkToDeath`、`FLAG_ONEWAY` 回调）、`SharedPreferences` 磁盘 I/O、Android 系统管理器、`BroadcastReceiver` 注册、回调或取消钩子持有。
- 运行时有界约束：`MAX_CONCURRENT_CALLS = 16`、`MAX_AUDIT_ENTRIES = 64`（内存环形审计缓冲）、`MAX_JSON_DEPTH = 16`、`MAX_JSON_BYTES = 65536`。
- 公平互斥资源闸门（`camera_torch`、`dialog_ui`、`biometric`、`tts`、`vibrate`、`bt_scan`）避免硬件冲突，并在调用取消时立即唤醒等待者。
- 单次调用取消钩子在正常结束、`TX_CANCEL`、策略降级或宿主 `DeathRecipient` 时确定性释放 `SensorManager`、`LocationManager`、`CameraDevice`、`ImageReader`、`BluetoothLeScanner`、`ParcelFileDescriptor`、挂起的 `ApiBridgeActionActivity` 界面与 FGS 租约。

---

## 4. 冻结 Binder IPC v1 线缆协议（`ApiBridgeProtocol`）

| 常量 | 值 |
| :--- | :--- |
| `PROTOCOL_VERSION` | `1`（`today.honkai.oronix.api.PROTOCOL_VERSION`） |
| `SERVICE_DESCRIPTOR` | `"today.honkai.oronix.api.IApiBridgeService"` |
| `CALLBACK_DESCRIPTOR` | `"today.honkai.oronix.api.IApiBridgeCallback"` |

### `IApiBridgeService`（宿主 → 伴侣）

| 事务 | 编号 | 模式 | 请求载荷 *（interface token 之后）* | 返回载荷 |
| :--- | :--- | :--- | :--- | :--- |
| `TX_GET_STATUS` | `FIRST_CALL_TRANSACTION + 0` (`1`) | 同步 | *（无）* | `noException`, `int32 protocolVersion`, `int32 statusFlags`, `int32 domainPolicyPacked` |
| `TX_REGISTER_SESSION` | `FIRST_CALL_TRANSACTION + 1` (`2`) | 同步 | `int32 clientProtocolVersion`, `IBinder callbackBinder` | `noException`, `int32 protocolVersion`, `int32 sessionToken`, `int32 statusFlags`, `int32 domainPolicyPacked` |
| `TX_UNREGISTER_SESSION` | `FIRST_CALL_TRANSACTION + 2` (`3`) | `FLAG_ONEWAY` | `int32 sessionToken` | *（无）* |
| `TX_LIST_CAPABILITIES` | `FIRST_CALL_TRANSACTION + 3` (`4`) | 同步 | `int32 sessionToken` | `noException`, `int32 statusFlags`, `int32 domainPolicyPacked`, `string capabilitiesJson (<= 65536)` |
| `TX_INVOKE` | `FIRST_CALL_TRANSACTION + 4` (`5`) | 同步受理 | `int32 sessionToken`, `int32 callId`, `int32 invokeFlags`, `string method (<= 64)`, `string jsonArgs (<= 65536)`, `int32 hasFd (0\|1)`, 可选 `ParcelFileDescriptor` | `noException`, `int32 acceptCode`（`0 = INVOKE_ACCEPTED`） |
| `TX_CANCEL` | `FIRST_CALL_TRANSACTION + 5` (`6`) | `FLAG_ONEWAY` | `int32 sessionToken`, `int32 callId` | *（无）* |

### `IApiBridgeCallback`（伴侣 → 宿主）

| 事务 | 编号 | 模式 | 请求载荷 *（interface token 之后）* |
| :--- | :--- | :--- | :--- |
| `TX_CB_STATE_CHANGED` | `FIRST_CALL_TRANSACTION + 0` (`1`) | `FLAG_ONEWAY` | `int32 sessionToken`, `int32 statusFlags`, `int32 domainPolicyPacked` |
| `TX_CB_EVENT` | `FIRST_CALL_TRANSACTION + 1` (`2`) | `FLAG_ONEWAY` | `int32 sessionToken`, `int32 callId`, `int32 eventType`, `string jsonPayload (<= 65536)` |
| `TX_CB_RESULT` | `FIRST_CALL_TRANSACTION + 2` (`3`) | `FLAG_ONEWAY` | `int32 sessionToken`, `int32 callId`, `int32 resultCode`, `string jsonPayload (<= 65536)`, `int32 hasFd (0\|1)`, 可选 `ParcelFileDescriptor` |

### 位域与结果码映射（`ApiBridgeLogic`）

**`statusFlags`**：

| 位范围 | 掩码 | 常量 | 含义 |
| ---: | :--- | :--- | :--- |
| `0` | `0x000001` | `STATUS_SERVICE_READY` | 伴侣核心 Hub 已初始化就绪 |
| `1` | `0x000002` | `STATUS_GLOBAL_ENABLED` | 伴侣总开关已开启 |
| `2` | `0x000004` | `STATUS_FGS_ACTIVE` | 当前存在活跃硬件前台服务租约 |
| `16..21` | `0x3F0000` | `STATUS_ACTIVE_CALLS_MASK`（`<< 16`） | 当前正在执行的调用数（`0..63`） |

**`domainPolicyPacked`**：每域占 2 位，位移 `domain * 2`（`0=device`、`1=ui`、`2=location`、`3=camera`、`4=nearby`），取值 `0 = POLICY_OFF`、`1 = POLICY_ASK`、`2 = POLICY_ALLOW`（`3` 归一化为 `POLICY_OFF`）。

**`invokeFlags`**：`INVOKE_FLAG_STREAM (1 << 0)`、`INVOKE_FLAG_HOST_FOREGROUND (1 << 1)`、`INVOKE_FLAG_PRIVACY_LOCKED (1 << 2)`。

**`eventType`**：`EVENT_DATA (1)`、`EVENT_ACTION_REQUIRED (2)`、`EVENT_PROGRESS (3)`。

**协议结果码与 Linux `errno` 映射表**：

| 错误码 | 常量 | 名称 | Linux `errno` |
| ---: | :--- | :--- | :--- |
| `0` | `RESULT_OK` / `INVOKE_ACCEPTED` | `ok` | `0` |
| `1` | `ERR_DISABLED` | `disabled` | `-13`（`-EACCES`） |
| `2` | `ERR_POLICY_DENIED` | `policy_denied` | `-13`（`-EACCES`） |
| `3` | `ERR_NO_PERMISSION` | `no_permission` | `-1`（`-EPERM`） |
| `4` | `ERR_PRIVACY_LOCKED` | `privacy_locked` | `-13`（`-EACCES`） |
| `5` | `ERR_INVALID_ARGS` | `invalid_args` | `-22`（`-EINVAL`） |
| `6` | `ERR_UNKNOWN_METHOD` | `unknown_method` | `-38`（`-ENOSYS`） |
| `7` | `ERR_UNSUPPORTED` | `unsupported` | `-19`（`-ENODEV`） |
| `8` | `ERR_BUSY` | `busy` | `-16`（`-EBUSY`） |
| `9` | `ERR_TIMEOUT` | `timeout` | `-110`（`-ETIMEDOUT`） |
| `10` | `ERR_CANCELLED` | `cancelled` | `-125`（`-ECANCELED`） |
| `11` | `ERR_SECURITY` | `security_error` | `-13`（`-EACCES`） |
| `12` | `ERR_TOO_MANY_CALLS` | `too_many_calls` | `-11`（`-EAGAIN`） |
| `13` | `ERR_BACKGROUND_RESTRICTED` | `background_restricted` | `-1`（`-EPERM`） |
| `14` | `ERR_INTERNAL` | `internal_error` | `-5`（`-EIO`） |
| `15` | `ERR_USER_DENIED` | `user_denied` | `-13`（`-EACCES`） |

---

## 5. 冻结原生 Unix Socket 协议（`cli/jx_vapi_proto.h`）

与 `wmdroid/janux/include/jx_vapi_proto.h` 逐字节同步（`make check-sync`），用于容器内 `oronix-api-tools` 与 Oronix 宿主 `ApiServer` 之间经 `AF_UNIX` `SOCK_SEQPACKET` + `SCM_RIGHTS` 通信（默认路径 `/run/user/0/api.sock`，只读工具目录 `/run/oronix/api-tools`）：

- **魔数与上限**：`VAPI_MAGIC = 0x41504931U`（`"API1"`）、`VAPI_PROTO_VER = 1U`、`VAPI_MAX_PAYLOAD_LEN = 65536U`（64 KiB）、`VAPI_DEFAULT_TIMEOUT_MS = 15000U`、`VAPI_ACTION_TIMEOUT_MS = 65000U`。
- **帧头结构（`struct vapi_msg_hdr`，精确 24 字节，`_Static_assert` 断言）**：
  ```c
  struct vapi_msg_hdr {
      uint32_t magic;       /* VAPI_MAGIC ("API1") */
      uint16_t version;     /* VAPI_PROTO_VER (1) */
      uint16_t msg_type;    /* VAPI_MSG_* */
      uint32_t flags;       /* VAPI_FLAG_* 位掩码 */
      uint32_t req_id;      /* 客户端分配的非零请求 ID */
      int32_t  err;         /* 成功为 0，失败为负 Linux errno */
      uint32_t payload_len; /* 紧随其后的 UTF-8 JSON 字节数 (<= VAPI_MAX_PAYLOAD_LEN) */
  };
  ```
- **消息类型**：
  - `VAPI_MSG_REQ (1)`：客体 → 宿主 JSON `{"method":...,"params":{...}}` + 可选 `SCM_RIGHTS` FD（如 `ui.share`）。
  - `VAPI_MSG_RESP (2)`：宿主 → 客体最终 JSON `{"ok":...,"code":...,"data":...}` + 可选 `SCM_RIGHTS` FD（如 `camera.photo`）。
  - `VAPI_MSG_EVENT (3)`：宿主 → 客体流式或中间 JSON 事件（`VAPI_EVENT_DATA = 1`、`VAPI_EVENT_ACTION_REQUIRED = 2`、`VAPI_EVENT_PROGRESS = 3`）。
  - `VAPI_MSG_CANCEL (4)`：客体 → 宿主取消活动 `req_id`（收到 `SIGINT`/`SIGTERM` 或达到流式 `--limit` 时发送）。
- **标志位**：`VAPI_FLAG_HAS_FD (1 << 0)`、`VAPI_FLAG_STREAM (1 << 1)`、`VAPI_FLAG_EOF (1 << 2)`、`VAPI_FLAG_ACTION_WAIT (1 << 3)`。
- **静态多合一二进制（`cli/oronix_api_tools_main.c`）**：将 `oronix-api` 与 24 个 `termux-*` 兼容命令（`cli/termux_compat.c`）编译为 `assets/bin/arm64-v8a/oronix-api-tools`，按 `basename(argv[0])` 符号链接或 `argv[1]` 分发执行。
