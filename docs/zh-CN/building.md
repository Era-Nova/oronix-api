[← README](../../README_zh.md) | [English](../building.md) | 简体中文

# 从源码构建与测试

Oronix API 通过单个 [`Makefile`](../../Makefile) 在**免 Gradle、免 Android NDK** 条件下构建纯 Java 11 零 `INTERNET` 伴生 APK（`today.honkai.oronix.api`，零原生 `.so`、零 AndroidX，内嵌静态 `aarch64-linux-musl` 多合一资产 `assets/bin/arm64-v8a/oronix-api-tools`）以及纯 C11 可移植 Linux 命令行套件（`cli/oronix-api`、`cli/oronix-api-tools` 及 24 个 `termux-*` 兼容命令）。

---

## 构建依赖

| 目标范围 | 所需工具 |
| :--- | :--- |
| **静态架构门禁与纯 JVM 测试**（`make check-arch`、`make test`） | **JDK 11+**（`javac`、`java`）、`bash`、`awk`、`python3`、`make`——**无需 Android SDK 或 NDK** |
| **发布清单生成器测试**（`tools/test_gen_release_manifest.py`） | `python3`（仅需标准库） |
| **可移植 Linux CLI 构建与测试**（`make cli`、`make test-cli`） | C11 编译器（`cc` / `gcc` / `clang`）与 POSIX 线程（`-pthread`） |
| **静态 ARM64 多合一资产**（`make api-tools-asset`） | `aarch64-linux-musl-gcc` / `aarch64-unknown-linux-musl-gcc` / ARM64 原生 `musl-gcc`（`musl-tools`）/ `zig cc -target aarch64-linux-musl`（可通过 `MUSL_CC=...` 覆盖），**或**通过 `PREBUILT_API_TOOLS_ASSET=...` 复用预构建产物 |
| **Android APK 构建与 7 项二进制门禁**（`make apk`、`make verify-apk`） | **JDK 21**（或 JDK 11+，使用 `--release 11 -Xlint:deprecation`）、**Android SDK**（`aapt2`、`d8`、`d8.jar`、`dexdump`、`zipalign`、`apksigner`、`android.jar`）、`python3` 与 `MUSL_CC`（或 `PREBUILT_API_TOOLS_ASSET`） |
| **共享契约逐字节校验**（`make check-sync`） | 本地 `Era-Nova/oronix`（`../../wmdroid`，可通过 `WMDROID_DIR` 覆盖） |

---

## 本地构建与测试命令

```bash
# 1. 运行 5 项静态架构与 Manifest 卫生门禁
./tools/check-arch.sh

# 2. 运行全部 3 套独立纯 JVM 单元测试（ApiBridgeLogicTest、ApiPolicyStateLogicTest、ApiHardwareLogicTest）
make test

# 3. 宿主机编译 C11 CLI 并针对模拟 SEQPACKET/SCM_RIGHTS 服务运行测试套件（含 24 个 termux-*，-Werror）
make test-cli

# 3b. 运行 release-manifest.json 生成器单元测试
python3 -m unittest tools/test_gen_release_manifest.py -v

# 3c. 单独编译静态 aarch64-linux-musl 多合一工具资产
make api-tools-asset
# 可选：指定编译器（ARM64 原生 musl-gcc 会自动启用 -static -no-pie）：
# make api-tools-asset MUSL_CC=musl-gcc

# 4. 构建、R8 裁剪、内嵌静态 ARM64 资产、签名并运行 7 项门禁 -> build/oronix-api.apk
make apk

# 4b. 使用预构建静态 ARM64 资产构建正式包（无需本地安装 MUSL_CC）
make apk PREBUILT_API_TOOLS_ASSET=/path/to/oronix-api-tools ORONIX_MAIN_APK=""

# 4c. 构建调试版 APK（d8 --debug，未裁剪）
make apk BUILD_TYPE=debug

# 5. 对现有 APK 重新运行 7 项二进制门禁
make verify-apk

# 6. 校验 4 个共享 Java 契约文件与 cli/jx_vapi_proto.h 和 wmdroid 逐字节一致
make check-sync WMDROID_DIR=../../wmdroid

# 7. 清理构建产物
make clean
```

---

## 签名密钥链配置

> [!IMPORTANT]
> **同证书强校验**：`today.honkai.oronix` 与 `today.honkai.oronix.api` 在每次 Binder 事务中均校验双方唯一签名证书 SHA-256 完全一致，两包必须使用**完全相同的单一密钥**签名；严禁提交 `keystore.properties` 或 `.jks`。

[`tools/sign-apk.sh`](../../tools/sign-apk.sh) 按优先级查找密钥：
1. 显式环境变量 / Make 变量（`KEYSTORE` / `KEYSTORE_PROPERTIES`）；
2. 仓库根目录 `./keystore.properties` *（已 gitignore）*；
3. 同级 `../../wmdroid/keystore.properties` 或 `../wmdroid/keystore.properties`；
4. 自动生成的 `~/.android/debug.keystore`。

---

## 静态与二进制验证门禁

### 5 项静态门禁（`tools/check-arch.sh`）
1. `java/` 与 `test/` 全部文件的包名-目录一致性与零内部通配符导入。
2. `java/today/honkai/oronix/api/*Logic.java` 与 `test/**` 零 `android.*`、零 JUnit 纯 JVM 边界。
3. 零 `androidx.*`、零 `AlertDialog`、零 `Spinner` 引用。
4. Manifest 安全卫生：`package="today.honkai.oronix.api"`、`versionCode >= 1`、`minSdk=29`/`targetSdk=35`、**0 `INTERNET`** 与 **0** 短信/通话记录/通讯录/无障碍权限、严格 19 项封闭权限白名单、全部 `<uses-feature>` 均为 `required="false"`、`<queries>` 仅含 `today.honkai.oronix`、加固 `<application>`（`allowBackup="false"`、`fullBackupContent="false"`、`extractNativeLibs="false"`、`usesCleartextTraffic="false"`）、`PROTOCOL_VERSION="1"`，以及精确 6 个组件的导出标记、`ApiBridgeActionActivity`（`excludeFromRecents="true"`、`noHistory="true"`）与 `ApiShareProvider`（`today.honkai.oronix.api.share`、`grantUriPermissions="true"`）约束。
5. CLI 线缆协议头文件卫生（`cli/jx_vapi_proto.h` 关键符号检查）。

### 7 项二进制门禁（`tools/verify-apk.py`）
1. 权限与特性卫生：`0` `INTERNET`、`0` 短信/通话记录/通讯录/无障碍权限、所有声明权限均位于 19 项封闭白名单内，且全部 `<uses-feature>` 均为 `required=false`。
2. 组件加固：精确 6 个组件及导出标志、`ApiBridgeActionActivity` `excludeFromRecents`/`noHistory`，以及非导出 `ApiShareProvider` + `grantUriPermissions=true`。
3. 零 `lib/` 或 `*.so` 条目、`>= 1` 个 `classes*.dex`、`0` 个 `NATIVE` DEX 方法。
4. Manifest 与 DEX 契约校验：精确包名、`versionCode >= 1`、`minSdk=29`/`targetSdk=35`、加固 `<application>`、`PROTOCOL_VERSION == 1`、`<queries>` 仅含 `today.honkai.oronix`、全部 6 个 Manifest 组件在 DEX 中存在默认 `<init>()V`，且冻结 Binder 描述符 `IApiBridgeService` 与 `IApiBridgeCallback` 完整保留。
5. DEX 纯净度校验（`type_ids`）：零 `Landroidx/`、零 `AlertDialog`/`Spinner`，且 `Ltoday/honkai/oronix/` 严格限定在 `apibridge/`、`api/`、`core/CompanionPackageVerifier`。
6. 静态伴生 CLI 资产（`assets/bin/arm64-v8a/oronix-api-tools`）：DEFLATE 压缩、合法 ELF64 小端 `EM_AARCH64`（`183`）、**0 `PT_INTERP`**、**0 `DT_NEEDED`**。
7. 通过 `apksigner verify` 执行单签名证书 SHA-256 校验（拒绝多签名 APK；支持 `--match-signer-apk` 与 `--expected-signer-sha256`）。

---

## CI 与发版工作流

- [`.github/workflows/ci.yml`](../../.github/workflows/ci.yml)：先在 `ubuntu-24.04-arm` 运行 `build-api-tools`（安装 `musl-tools`、执行 ARM64 原生 `make test-cli`、`make api-tools-asset`、`readelf` 0 `PT_INTERP`/0 `DT_NEEDED` 校验与 `--version` 冒烟测试），随后在 `ubuntu-latest` 运行 `./tools/check-arch.sh`、`make test`、`make test-cli`、`tools/test_gen_release_manifest.py`，并通过 `PREBUILT_API_TOOLS_ASSET` 构建与校验调试版和正式版 APK。
- [`.github/workflows/release.yml`](../../.github/workflows/release.yml)：响应 `v*` 标签（含 `-` 的 `vX.Y.Z-rcN` 自动发布为 Pre-release），先由 `build-api-tools`（`ubuntu-24.04-arm`）构建并校验静态 ARM64 资产（含 `--version`、`oronix-api --version` 与 `oronix-api list-applets` 冒烟测试），校验标签与 `AndroidManifest.xml` 一致，运行全部 4 套检查与测试，经 `PREBUILT_API_TOOLS_ASSET` 构建签名正式版/调试版 APK 及 `.sha256`，生成并附带 `release-manifest.json`（`tools/gen-release-manifest.py`，`minHostVersionCode = 37`，适配 Oronix `>= 0.6.0-rc2`），自动提取 `CHANGELOG.md` 顶层摘要并发布 GitHub Release，正式标签带 `--check-downgrade-against` 防降级保护（退出码 `10` 平滑跳过降级）推送单提交孤立分支 `release-meta`，并在 Actions Step Summary 中输出发布元数据及旧版 `"api"` `updates-v1.json` 兜底片段。
