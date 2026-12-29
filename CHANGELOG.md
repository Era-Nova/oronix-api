# Changelog

All notable changes to **Oronix API** (`today.honkai.oronix.api`) are documented in this file.
Each release entry is automatically extracted by `.github/workflows/release.yml` when pushing a `v*` tag (publishing only top-level `- ...` summary bullets to GitHub Releases and Telegram while keeping indented `  - ...` details here).

## Unreleased

### 中文

#### 破坏性变更
- 移除隐私模式锁定门控
  - 调用只受总开关、分域策略上限与 Android 权限约束
  - 移除 `ERR_PRIVACY_LOCKED` 与 `system.status` / `system.caps` 分域信息中的 `privacy_sensitive` 字段

### English

#### Breaking Changes
- Remove the Privacy Mode lock gate
  - Calls are limited by the master switch, per-domain policy ceilings, and Android permissions
  - Removes `ERR_PRIVACY_LOCKED` and the `privacy_sensitive` field in the per-domain info of `system.status` / `system.caps`

## v1.0.0 (2026-12-27)

### 中文

#### 新增功能
- 发布独立零网络权限 Android API 伴生应用（`v1.0.0` / `versionCode 1`）
  - 建立独立仓 [`Era-Nova/oronix-api`](https://github.com/Era-Nova/oronix-api)，以纯 Java 11、零 `INTERNET`、零原生 `.so` 与零 AndroidX 构建伴生 APK（`today.honkai.oronix.api`，`minSdk=29`，`targetSdk=35`，`PROTOCOL_VERSION = 1`），19 项封闭权限白名单（v1 排除 SMS / 通话记录 / 联系人）
  - 实现冻结的 **Binder IPC v1** 契约（`IApiBridgeService` / `IApiBridgeCallback`），读取任意 Parcel 字节前执行双向单签名 SHA-256 与独占 UID 鉴权，并支持无泄漏 `ParcelFileDescriptor` 实时双向传递
- 覆盖 5 大能力域共 32 项原生能力，配备伴侣侧分域策略上限与 Android 14/15 后台合规机制
  - **设备（`device`）**：设备信息、电池、亮度、音量、震动、手电筒、TTS 语音、传感器（列举/单次/流式）
  - **交互（`ui`）**：Toast、增强通知（更新/移除/按钮回调）、原生对话框、文件/文本分享（`O_NOFOLLOW` + inode 校验 `ApiShareProvider`）、剪贴板与生物识别确认
  - **定位与网络（`location`）**：单次/流式定位、网络状态、Wi-Fi 信息与扫描；**相机（`camera`）**：Camera2 列表与 FD 零拷贝拍照；**近场硬件（`nearby`）**：蓝牙状态/BLE 扫描、NFC 状态与红外发射
  - 提供零 AndroidX 日夜模式本地控制面板（分域 `关闭 / 询问 / 允许` 策略上限、运行时权限管理、64 条审计日志与一键停止全部硬件），并支持 128 位 `actionToken` BAL-safe 跳板与按需短时前景服务
- 内嵌纯 C11 静态 ARM64 多合一 CLI 工具 `oronix-api-tools`（含 24 个可选 `termux-*` 兼容命令）
  - 基于冻结的 `API1` 24B 信封协议（`AF_UNIX` `SOCK_SEQPACKET` + 双向 `SCM_RIGHTS`）提供 `oronix-api` 全部子命令与流式事件/`SIGINT` 取消，并内置 24 个高频 `termux-*` 兼容软链入口（默认开启，可在宿主设置中全局切换）
  - 随伴生 APK 内嵌于 `assets/bin/arm64-v8a/oronix-api-tools`（0 `PT_INTERP`、0 `DT_NEEDED`），无需 Nix 离线可用且与伴侣协议强一致
- 配备免 Gradle/NDK 构建、5 项静态 + 7 项二进制门禁与自动 `release-meta` 发版流水线
  - 提供纯 JVM 单测（216 断言）、live `SOCK_SEQPACKET`/`SCM_RIGHTS` C11 单测（564 断言，`_FORTIFY_SOURCE=3 -Werror`）、跨仓 5 文件逐字节同步校验以及双语安全协议与构建文档

### English

#### Added
- Release the standalone zero-network Android API companion APK (`v1.0.0` / `versionCode 1`)
  - Establishes [`Era-Nova/oronix-api`](https://github.com/Era-Nova/oronix-api) as a pure Java 11, zero-`INTERNET`, zero-native-`.so`, zero-AndroidX companion APK (`today.honkai.oronix.api`, `minSdk=29`, `targetSdk=35`, `PROTOCOL_VERSION = 1`) with a closed 19-permission allowlist (excluding SMS, Call Log, and Contacts in v1)
  - Implements the frozen **Binder IPC v1** contract (`IApiBridgeService` / `IApiBridgeCallback`) with pre-Parcel mutual single-signer SHA-256 and exclusive-UID verification plus zero-leak bidirectional `ParcelFileDescriptor` passing
- Provide 32 canonical capabilities across 5 domains with companion-owned policy ceilings and Android 14/15 BAL/FGS compliance
  - **Device (`device`)**: device info, battery, brightness, volume, vibrate, torch, TTS, and sensors (list / once / stream)
  - **UI (`ui`)**: toast, notifications (list / remove / action callbacks), native dialogs, file/text share (`O_NOFOLLOW` + inode-verified `ApiShareProvider`), clipboard, and biometric prompt
  - **Location & Network (`location`)**: single/streaming location, network info, Wi-Fi info/scan; **Camera (`camera`)**: Camera2 info and zero-copy FD photo capture; **Nearby (`nearby`)**: Bluetooth status/BLE scan, NFC status, and IR transmit
  - Ships a zero-AndroidX DayNight setup UI (per-domain `Off / Ask / Allow` policy ceilings, runtime permission controls, 64-entry audit log, and one-tap Stop All), 128-bit `actionToken` BAL-safe trampoline, and on-demand short-lived FGS
- Embed the static ARM64 pure-C11 multi-call CLI `oronix-api-tools` with 24 optional `termux-*` compat applets
  - Speaks the frozen 24-byte `API1` `AF_UNIX` `SOCK_SEQPACKET` + bidirectional `SCM_RIGHTS` wire protocol for all `oronix-api` subcommands, streaming events, and signal-safe `SIGINT`/`SIGTERM` cancel, plus 24 `termux-*` compat entrypoints
  - Packaged at `assets/bin/arm64-v8a/oronix-api-tools` (0 `PT_INTERP`, 0 `DT_NEEDED`) for offline, Nix-free availability always version-locked to the companion
- Include Gradle/NDK-free builds, 5 static + 7 binary gates, and automated `release-meta` publishing
  - Ships pure-JVM unit tests (216 assertions), live `SOCK_SEQPACKET`/`SCM_RIGHTS` C11 tests (564 assertions, `_FORTIFY_SOURCE=3 -Werror`), 5-file byte-exact cross-repo contract sync checks, and bilingual security/building guides
