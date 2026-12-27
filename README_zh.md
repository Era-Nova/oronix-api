<p align="center"><img src="assets/icon.svg" width="88" height="88" alt="Oronix API"></p>

<div align="center">

# Oronix API

面向 [Oronix](https://github.com/Era-Nova/oronix)（`today.honkai.oronix`）的独立**零 `INTERNET` 权限** Android 硬件与自动化伴生 APK 及纯 C11 可移植 Linux 命令行套件，用于将传感器、通知、对话框、剪贴板、系统分享、生物识别、定位、Wi-Fi、Camera2、蓝牙 BLE、NFC 与红外发射等本地能力安全桥接给 Linux 容器，并内置 24 个可选 `termux-*` 兼容命令。

[English](README.md) | 简体中文 | [Releases](https://github.com/Era-Nova/oronix-api/releases) | [文档](#文档导航) | [Oronix 主程序](https://github.com/Era-Nova/oronix)

`Android 10+ (API 29–35)` · `纯 Java 11 + 静态 ARM64 CLI 资产` · `零 INTERNET / 零原生 .so` · `Binder IPC v1 / API1` · `GPL-3.0 / 商业授权`

</div>

---

## 为什么要拆分为独立零联网伴生 APK？

Oronix 容器中的 Linux 进程无法直接访问 Android 硬件与交互框架（`SensorManager`、`CameraManager`、`LocationManager`、`BluetoothLeScanner`、`BiometricPrompt`、`NotificationManager`、`ConsumerIrManager`）。但如果把相机、定位、蓝牙、生物识别等敏感权限直接加到具备联网能力的 Oronix 主程序（`today.honkai.oronix`）中，会显著扩大其 UID 下所有 Linux 负载的攻击面。

Oronix 将 Android 硬件与自动化桥接拆分为独立、**零 `INTERNET`** 的伴生 APK（`today.honkai.oronix.api`），原因如下：

1. **物理断网隔离（零 `INTERNET` 权限）**：`today.honkai.oronix.api` 完全不声明 `INTERNET` 权限，Linux 内核会直接拒绝伴侣 UID 发起任何外连网络套接字，从根源上防止相机图像、定位坐标、传感器或生物识别状态由伴侣侧外泄。
2. **严格 Linux 内核 UID 边界与本地策略上限**：Oronix 主进程与 `--no-sandbox` Linux 浏览器、Electron 应用及自动化脚本共享同一 UID；将硬件权限、5 域策略上限（`关闭` / `询问` / `允许`）与交互确认界面隔离在独立内核 UID 内，可实现真正的纵深防御。
3. **普通用户零权限膨胀**：仅在 Oronix 中运行常规 Linux 命令行或桌面软件的用户无需安装伴生包，也无需向主程序授予相机、位置或蓝牙权限；关闭 API 桥接时主程序零唤醒、零绑定、零额外开销。

---

## 安全与隔离保障

| 保障项 | 实现机制 |
| :--- | :--- |
| **零 `INTERNET` 与 19 项封闭权限白名单** | **0 `INTERNET`** 权限，仅声明封闭白名单内的 **19** 项硬件/前台服务/交互权限（全部 12 项 `<uses-feature>` 均设 `android:required="false"`）；v1 明令禁止短信（`READ_SMS`/`SEND_SMS`/`RECEIVE_SMS`）、通话记录（`READ_CALL_LOG`/`WRITE_CALL_LOG`/`CALL_PHONE`）、通讯录（`READ_CONTACTS`/`WRITE_CONTACTS`）与无障碍（`BIND_ACCESSIBILITY_SERVICE`），由静态门禁与二进制门禁双重强制校验。 |
| **读取 Parcel 前双向单签名与独占 UID 鉴权** | `IApiBridgeService`（`ServiceStub`）与 `IApiBridgeCallback`（`CallbackStub`）在**读取任何 Parcel 字节之前**校验 `Binder.getCallingUid()`、多用户安全的应用 UID、独占单包 UID（`today.honkai.oronix` ↔ `today.honkai.oronix.api`）、拒绝多签名 APK，并以常量时间（`MessageDigest.isEqual()`）校验唯一签名证书 SHA-256 一致；零通用 `Parcelable`/`Bundle` 反序列化攻击面。 |
| **伴侣独占的 5 域策略上限** | 在伴侣私有配置 `apibridge_prefs` 中持久化全局总开关与 5 域策略上限（`关闭 (0)` / `询问 (1)` / `允许 (2)`），仅能在本地 `ApiBridgeSetupActivity` 修改；宿主与 Linux 客体无法通过 IPC 提权，且 `询问` 审批通过后执行前再次复检策略以消除 TOCTOU 竞态。 |
| **BAL-Safe 128 位 `actionToken` 跳板** | `ApiBridgeActionActivity`（半透明、`excludeFromRecents="true"`、`noHistory="true"`）受 `ApiBridgeHub` 签发的单次 128 位小写十六进制 `actionToken`（`30s` TTL）保护；缺失、非法、重放或过期令牌直接静默退出且不展示任何界面。宿主位于前台时通过 `EVENT_ACTION_REQUIRED` 遵守 Android 14/15 BAL 规则安全拉起；宿主位于后台时降级为可操作通知（`ApiNotifyActionReceiver`），无通知权限时干净返回 `ERR_BACKGROUND_RESTRICTED`。 |
| **按需硬件前台服务与一键全部停止** | 非导出 `ApiBridgeForegroundService`（`location\|camera\|specialUse`）仅在传感器、定位、相机等硬件租约活跃时按需启动，按运行时已授权限动态掩码 `foregroundServiceType`，完整处理 Android 14/15 `onTimeout()`，并在持续通知与 `ApiBridgeSetupActivity` 同时提供一键 **全部停止（Stop All）** 急停开关。 |
| **加固 `ApiShareProvider`（`O_NOFOLLOW` + inode 校验）** | 非导出只读 `ContentProvider`（`today.honkai.oronix.api.share`，`grantUriPermissions="true"`），将待分享文件以 `0600` 暂存于 `<cacheDir>/share/<32hex>`（上限 `64 MiB`、`30 分钟` TTL、最多 16 个文件）；每次 `openFile()` 强制要求 `"r"` 只读模式、校验 32 位十六进制令牌与规范路径根约束、执行 `Os.lstat()` 非符号链接 + `S_ISREG` 检查、`O_RDONLY \| O_NOFOLLOW` 打开，并复核 `Os.fstat()` `(st_dev, st_ino)` 一致以防 TOCTOU。 |
| **隐私模式门控** | 当 Oronix 宿主置位 `INVOKE_FLAG_PRIVACY_LOCKED`（`1 << 2`）时，伴侣立即拒绝所有 4 个隐私敏感域（`ui`、`location`、`camera`、`nearby`）的调用并返回 `ERR_PRIVACY_LOCKED`（`-EACCES`）。 |
| **可审计纯 Java R8 包 + 静态 ARM64 CLI 资产门禁** | 纯 Java 11、免 Gradle、免 NDK、R8 裁剪正式包，含 **0** 个 `lib/` 或 `*.so` 条目、**0** 个 `NATIVE` DEX 方法、**0** 个 AndroidX/`AlertDialog`/`Spinner` 引用、精确 6 个组件与加固 Manifest（`allowBackup="false"`、`fullBackupContent="false"`、`extractNativeLibs="false"`、`usesCleartextTraffic="false"`）；内嵌 DEFLATE 压缩的静态 `aarch64-linux-musl` 多合一资产 `assets/bin/arm64-v8a/oronix-api-tools`（由门禁 6 校验 `ELF64 LE EM_AARCH64`、`0 PT_INTERP`、`0 DT_NEEDED`，伴生 APK 自身绝不执行该资产）。 |

[查看完整安全架构与冻结协议规范 →](docs/zh-CN/security-and-protocol.md)

---

## 5 个能力域、默认策略与 32 个规范 v1 方法

Oronix API 将全部 **32** 个规范 v1 方法划分为 **2** 个系统元方法与 **5** 个受本地策略上限管控的能力域（`ApiBridgeLogic.java`）：

| 能力域 | 编号 | 默认策略 | 隐私敏感 | 规范 v1 方法列表 |
| :--- | :---: | :---: | :---: | :--- |
| **系统（meta）** | — | 总开关开启即允许 | 否 | `system.status`、`system.caps` |
| **设备与传感器（`device`）** | `0` | **`允许（ALLOW = 2）`** | 否 | `device.info`、`device.battery`、`device.brightness`、`device.volume`、`device.vibrate`、`device.torch`、`device.tts`、`device.sensor.list`、`device.sensor.stream` |
| **界面与交互（`ui`）** | `1` | **`询问（ASK = 1）`** | 是 | `ui.toast`、`ui.notify.post`、`ui.notify.remove`、`ui.notify.list`、`ui.dialog`、`ui.share`、`ui.clipboard.get`、`ui.clipboard.set`、`ui.biometric` |
| **定位与网络（`location`）** | `2` | **`关闭（OFF = 0）`** | 是 | `location.get`、`location.watch`、`network.info`、`wifi.info`、`wifi.scan` |
| **相机（`camera`）** | `3` | **`关闭（OFF = 0）`** | 是 | `camera.info`、`camera.photo` |
| **近场硬件（`nearby`）** | `4` | **`关闭（OFF = 0）`** | 是 | `bt.status`、`bt.scan`、`nfc.status`、`ir.frequencies`、`ir.transmit` |

**策略档位说明**：
- **关闭（`OFF = 0`）**：默认拒绝所有调用（`ERR_POLICY_DENIED` / `-EACCES`）；将某个域切回关闭时也会立即取消该域正在运行的活动调用。
- **询问（`ASK = 1`）**：每次调用前通过 BAL-safe `ApiBridgeActionActivity` 弹窗请求用户审批（`本次允许` / `拒绝`）。
- **允许（`ALLOW = 2`）**：直接执行（仍受 Android 运行时权限、隐私模式、互斥硬件租约与伴侣总开关约束）。

---

## Linux 命令行（`oronix-api`）与 24 个可选 `termux-*` 兼容命令

本仓库在 [`cli/`](cli/) 下提供零外部依赖的纯 C11 Linux 命令行套件，并编译为静态 `aarch64-linux-musl` 多合一工具 `oronix-api-tools`（打包于 `assets/bin/arm64-v8a/oronix-api-tools`，在 Oronix 容器内以只读方式挂载至 `/run/oronix/api-tools`），通过冻结的 `VAPI_MAGIC`（`"API1"`）`SOCK_SEQPACKET` + `SCM_RIGHTS` 协议连接 `/run/user/0/api.sock`（可通过 `--sock` 或 `$ORONIX_API_SOCK` 覆盖）：

### 原生 `oronix-api` 常用示例

```bash
# 状态、能力与设备信息
oronix-api status                                      # 查询伴侣状态、活动调用与各域策略
oronix-api caps                                        # 查询已注册方法、权限状态与硬件特性
oronix-api device-info                                 # 查询设备型号与 Android 系统信息
oronix-api battery                                     # 查询电量、健康状态、温度与充电状态

# 设备控制与传感器
oronix-api brightness 180                              # 设置屏幕亮度（0-255）或 auto
oronix-api volume music 10                             # 查询各音频流音量或设置指定流音量
oronix-api vibrate -d 300                              # 震动 300 毫秒（-f 静音模式下强制震动）
oronix-api torch on                                    # 开启/关闭手电筒（on|off）
oronix-api tts -l zh "构建已完成"                       # 调用 Android 语音合成（TTS）播报
oronix-api sensor -l                                   # 列出可用硬件传感器
oronix-api sensor -s accelerometer -n 5 -d 200         # 以 200ms 间隔流式采集 5 次加速度计数据

# 界面、通知、对话框、分享、剪贴板与生物识别
oronix-api toast -s "任务已完成"                        # 显示短时 Toast
oronix-api notify post -t "Oronix" -c "构建完成" -i build-1
oronix-api notify list && oronix-api notify remove build-1
oronix-api dialog confirm -t "确认发布？" -i "继续执行？" # 支持 confirm|text|radio|checkbox|spinner|date|time|sheet|counter
oronix-api share --file report.pdf -a send -t "报告"   # 经 SCM_RIGHTS 传递 FD 并由 ApiShareProvider 安全共享
oronix-api clipboard-get --plain                       # 纯文本读取剪贴板（--raw 输出完整 JSON 信封）
oronix-api clipboard-set "来自 Linux 容器的文本"        # 写入剪贴板（亦支持从 stdin 管道读取）
oronix-api biometric -t "确认签名"                      # 调起原生 BiometricPrompt（支持锁屏凭据回退）

# 定位、网络、相机与近场硬件
oronix-api location -p auto -r once                    # 单次定位（-r once|last|updates，-w 持续监听）
oronix-api network-info && oronix-api wifi-info        # 当前活动网络链路与 Wi-Fi 连接信息
oronix-api wifi-scan                                   # Wi-Fi 扫描结果
oronix-api camera-info                                 # Camera2 相机参数与支持的 JPEG 分辨率
oronix-api camera-photo -c 0 -o photo.jpg --quality 90 # 经已 unlink 临时文件 FD + SCM_RIGHTS 输出照片（-o - 输出至 stdout）
oronix-api bt-status && oronix-api bt-scan -d 5000 --stream
oronix-api nfc-status
oronix-api ir-frequencies && oronix-api ir-transmit -f 38000 9000,4500,560,560

# 查看多合一二进制支持的所有 applet
oronix-api list-applets                                # 输出 oronix-api 及全部 24 个 termux-* 兼容命令
```

`oronix-api` 支持全局参数：`--sock <path>`、`--timeout <ms>`（`0` 表示不限时）、`--raw`（输出完整 JSON 信封）、`--plain`（适用时输出纯文本）、`-h`/`--help`、`-V`/`--version`。

### 24 个可选 `termux-*` 兼容命令

通过符号链接（或执行 `oronix-api-tools <applet> ...`），`oronix-api-tools` 为以下 24 个 `termux-api` 常用命令提供参数与 JSON 输出兼容（`cli/termux_compat.c`）：

| 所属域 | 兼容命令列表 |
| :--- | :--- |
| **设备与传感器（7）** | `termux-battery-status`、`termux-brightness`、`termux-volume`、`termux-vibrate`、`termux-torch`、`termux-tts-speak`、`termux-sensor` |
| **界面与交互（10）** | `termux-toast`、`termux-notification`、`termux-notification-remove`、`termux-notification-list`、`termux-dialog`、`termux-share`、`termux-clipboard-get`、`termux-clipboard-set`、`termux-fingerprint`、`termux-open-url` |
| **定位与 Wi-Fi（3）** | `termux-location`、`termux-wifi-connectioninfo`、`termux-wifi-scaninfo` |
| **相机（2）** | `termux-camera-info`、`termux-camera-photo` |
| **近场 / 红外（2）** | `termux-infrared-frequencies`、`termux-infrared-transmit` |

---

## 快速上手

系统要求：**Android 10+**（`API 29+`），并安装使用**同一签名证书**构建的 **[Oronix](https://github.com/Era-Nova/oronix)**（`today.honkai.oronix`，`v0.6.0-rc2` / `versionCode >= 37`）。

1. 从 [GitHub Releases](https://github.com/Era-Nova/oronix-api/releases) 下载安装同签名 `oronix-api-v*.apk`（或使用同一密钥自行构建）。
2. 打开 **Oronix API** 确认显示 `已验签：today.honkai.oronix（同签名宿主）`，按需配置各能力域的策略上限（`关闭` / `询问` / `允许`），并只授予你计划使用的 Android 运行时权限。
3. 在 Oronix 中启用 **API 桥接**（并按需开启 `termux-*` 兼容软链接），随后即可在任意 Linux 容器终端中执行 `oronix-api status`。

---

## 文档导航

| 文档 | 内容摘要 |
| :--- | :--- |
| [安全架构与冻结协议规范](docs/zh-CN/security-and-protocol.md) | 零 `INTERNET` UID 隔离、19 项权限白名单、读取 Parcel 前单签名鉴权、5 域策略上限、BAL-Safe `actionToken`、按需 FGS、`ApiShareProvider`、隐私模式、Binder IPC v1 与 `VAPI_MAGIC`（`"API1"`）线缆协议 |
| [从源码构建与测试](docs/zh-CN/building.md) | 免 Gradle / 免 NDK 构建、C11 CLI 编译测试、签名链、5 项静态与 7 项产物门禁、契约同步、CI/发版流程 |
| [贡献者与 AI Agent 指南](AGENTS.md) | 不可突破架构红线、共享契约同步流程与常用命令 |
| [贡献指南](CONTRIBUTING.md) | `GPL-3.0-only` 与商业双授权贡献条款及 PR 自检 |
| [更新日志](CHANGELOG.md) | 独立仓库版本历史与变更记录 |

**配套生态仓库**：[`Era-Nova/oronix`](https://github.com/Era-Nova/oronix)（Oronix 主程序） · [`Era-Nova/oronix-keyboard`](https://github.com/Era-Nova/oronix-keyboard)（KeyBridge 键盘伴侣） · [`Era-Nova/oronix-usbbridge`](https://github.com/Era-Nova/oronix-usbbridge)（UsbBridge USB 伴侣） · [`Era-Nova/oronix-packages`](https://github.com/Era-Nova/oronix-packages)（Nix 底座、驱动与 `updates-v1.json`）

---

## 从源码构建

构建 APK 需 **JDK 11+**（推荐 JDK 21）、**Android SDK**（`build-tools` + `android.jar`）及 `aarch64-linux-musl` C 编译器（`MUSL_CC`，或传入 `PREBUILT_API_TOOLS_ASSET`），宿主机编译测试 Linux CLI 仅需标准 C11 编译器（`cc`）与 `-pthread`——**免 Gradle、免 Android NDK**。

```bash
./tools/check-arch.sh                                      # 执行 5 项静态架构与 Manifest 卫生门禁
make test                                                  # 运行全部纯 JVM 单元测试（零 android.jar）
make test-cli                                              # 宿主机编译 C11 CLI 并运行模拟 SEQPACKET/SCM_RIGHTS 测试套件（-Werror）
python3 -m unittest tools/test_gen_release_manifest.py -v  # 运行 release-manifest 生成器单元测试
make api-tools-asset                                       # 构建静态 aarch64-linux-musl 多合一资产
make apk                                                   # 编译、R8 裁剪、内嵌资产、签名并执行 7 项产物门禁 -> build/oronix-api.apk
make apk BUILD_TYPE=debug                                  # 构建未裁剪调试版 APK（d8 --debug）
make check-sync WMDROID_DIR=../../wmdroid                  # 比对 4 个共享 Java 契约与 cli/jx_vapi_proto.h 和 wmdroid 是否逐字节一致
```

[完整构建、签名与门禁指南 →](docs/zh-CN/building.md)

---

## 许可证

Oronix API 采用 **GNU GPLv3（`GPL-3.0-only`）与商业双授权（Dual Licensing）**：

- **开源协议（`GPL-3.0-only`）**：你可以遵循 [GNU General Public License v3.0](LICENSE)（`GPL-3.0-only`）自由使用、修改和分发本项目；任何包含或基于 Oronix API 的衍生作品在分发时均须同样以 `GPL-3.0-only` 协议公开完整对应源码。
- **商业授权**：如果你希望在闭源/专有软件、商业应用、或 OEM 设备固件/预装方案中集成或分发 Oronix API，且不希望承担 `GPL-3.0-only` 的开源义务，必须先获取商业授权。商务合作与商业授权请联系作者：[GitHub (@qrzbing)](https://github.com/qrzbing) 或通过 [Era-Nova/oronix](https://github.com/Era-Nova/oronix) 联系。
- **商标保留**：**Oronix** 及 **Oronix API** 名称、图标与品牌标识不包含在 GPL-3.0 代码授权范围内；未经授权的修改版或第三方重打包发行版不得使用 Oronix 名称或图标冒充官方版本。

欢迎社区贡献，提交 Pull Request 前请先阅读 [CONTRIBUTING.md](CONTRIBUTING.md)。
