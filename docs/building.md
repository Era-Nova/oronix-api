[← README](../README.md) | English | [简体中文](zh-CN/building.md)

# Building from Source & Testing

Oronix API builds its pure Java 11 zero-`INTERNET` companion APK (`today.honkai.oronix.api`, zero native `.so`, zero AndroidX, embedding the static `aarch64-linux-musl` multi-call asset `assets/bin/arm64-v8a/oronix-api-tools`) and portable pure-C11 Linux CLI suite (`cli/oronix-api`, `cli/oronix-api-tools`, 24 `termux-*` compat applets) **without Gradle and without Android NDK** using a single [`Makefile`](../Makefile).

---

## Prerequisites

| Target Scope | Required Tools |
| :--- | :--- |
| **Static architecture gate & pure-JVM tests** (`make check-arch`, `make test`) | **JDK 11+** (`javac`, `java`), `bash`, `awk`, `python3`, `make` — **no Android SDK or NDK required** |
| **Release manifest generator tests** (`tools/test_gen_release_manifest.py`) | `python3` (standard library only) |
| **Portable Linux CLI build & tests** (`make cli`, `make test-cli`) | C11 compiler (`cc` / `gcc` / `clang`) and POSIX threads (`-pthread`) |
| **Static ARM64 multi-call asset** (`make api-tools-asset`) | `aarch64-linux-musl-gcc` / `aarch64-unknown-linux-musl-gcc` / native ARM64 `musl-gcc` (`musl-tools`) / `zig cc -target aarch64-linux-musl` (override via `MUSL_CC=...`), **or** pass a prebuilt binary via `PREBUILT_API_TOOLS_ASSET=...` |
| **Android APK build & 7-point binary gate** (`make apk`, `make verify-apk`) | **JDK 21** (or JDK 11+, compiled with `--release 11 -Xlint:deprecation`), **Android SDK** (`build-tools`: `aapt2`, `d8`, `d8.jar` for R8, `dexdump`, `zipalign`, `apksigner`; `platforms/android-*/android.jar`), `python3`, and `MUSL_CC` (or `PREBUILT_API_TOOLS_ASSET`) |
| **Frozen contract sync check** (`make check-sync`) | Checkout of `Era-Nova/oronix` (`../../wmdroid`, or override `WMDROID_DIR`) |

---

## Local Build & Testing Commands

```bash
# 1. Run 5-point static architecture & manifest hygiene gate
./tools/check-arch.sh

# 2. Run all 3 standalone pure-JVM test suites (ApiBridgeLogicTest, ApiPolicyStateLogicTest, ApiHardwareLogicTest)
make test

# 3. Build & test the host C11 CLI + all 24 termux-* compat applets against a live mock SEQPACKET/SCM_RIGHTS server (-Werror)
make test-cli

# 3b. Run release-manifest.json generator unit tests
python3 -m unittest tools/test_gen_release_manifest.py -v

# 3c. Build the static aarch64-linux-musl multi-call asset directly
make api-tools-asset
# Or override compiler (native ARM64 musl-gcc automatically selects -static -no-pie):
# make api-tools-asset MUSL_CC=musl-gcc

# 4. Build, R8-shrink, embed static ARM64 asset, sign & run 7-point gate -> build/oronix-api.apk
make apk

# 4b. Build release APK using a prebuilt static ARM64 asset (no local MUSL_CC needed)
make apk PREBUILT_API_TOOLS_ASSET=/path/to/oronix-api-tools ORONIX_MAIN_APK=""

# 4c. Build debug APK (d8 --debug, unshrunk)
make apk BUILD_TYPE=debug

# 5. Re-run 7-point binary gate on existing APK
make verify-apk

# 6. Verify 4 vendored Java contracts + cli/jx_vapi_proto.h match wmdroid byte-for-byte
make check-sync WMDROID_DIR=../../wmdroid

# 7. Clean build outputs
make clean
```

---

## Signing Chain & Keystore Setup

> [!IMPORTANT]
> **Same-certificate requirement**: `today.honkai.oronix` and `today.honkai.oronix.api` enforce mutual single-signer SHA-256 certificate equality on every Binder transaction. Both APKs **must be signed with the exact same sole key**. Never commit `keystore.properties` or `.jks` files.

[`tools/sign-apk.sh`](../tools/sign-apk.sh) resolves credentials in order:
1. Explicit environment / Make variables (`KEYSTORE` / `KEYSTORE_PROPERTIES`).
2. Local `./keystore.properties` *(gitignored)*.
3. Sibling `../../wmdroid/keystore.properties` or `../wmdroid/keystore.properties`.
4. Auto-generated `~/.android/debug.keystore`.

---

## Verification Gates

### 5-Point Static Gate (`tools/check-arch.sh`)
1. Package-directory consistency & zero wildcard internal imports across `java/` and `test/`.
2. Pure-JVM zero-Android & zero-JUnit boundary on `java/today/honkai/oronix/api/*Logic.java` and `test/**`.
3. Zero `androidx.*`, zero `AlertDialog`, zero `Spinner` references.
4. Manifest hygiene: `package="today.honkai.oronix.api"`, `versionCode >= 1`, `minSdk=29`/`targetSdk=35`, **0 `INTERNET`** and **0** SMS/Call Log/Contacts/Accessibility permissions, strict 19-permission closed allowlist, all `<uses-feature>` `required="false"`, `<queries>` only `today.honkai.oronix`, hardened `<application>` (`allowBackup="false"`, `fullBackupContent="false"`, `extractNativeLibs="false"`, `usesCleartextTraffic="false"`), `PROTOCOL_VERSION="1"`, and exact 6 components with strict export, `ApiBridgeActionActivity` (`excludeFromRecents="true"`, `noHistory="true"`), and `ApiShareProvider` (`today.honkai.oronix.api.share`, `grantUriPermissions="true"`) rules.
5. CLI wire protocol header hygiene (`cli/jx_vapi_proto.h` symbol verification).

### 7-Point Binary Gate (`tools/verify-apk.py`)
1. Permission & feature hygiene: `0` `INTERNET`, `0` SMS/Call Log/Contacts/Accessibility, all declared permissions within the closed 19-permission allowlist, and all `<uses-feature>` `required=false`.
2. Component hardening: exact 6 components with strict export flags, `ApiBridgeActionActivity` `excludeFromRecents`/`noHistory`, and non-exported `ApiShareProvider` with `grantUriPermissions=true`.
3. Zero `lib/` or `*.so` ZIP entries, `>= 1` `classes*.dex`, and `0` `NATIVE` DEX methods.
4. Manifest & DEX contract verification: exact package, `versionCode >= 1`, `minSdk=29`/`targetSdk=35`, hardened `<application>`, `PROTOCOL_VERSION == 1`, `<queries>` only `today.honkai.oronix`, all 6 Manifest components present in DEX with default `<init>()V`, and frozen Binder descriptors `IApiBridgeService` & `IApiBridgeCallback` preserved in DEX.
5. DEX purity (`type_ids`): `0` `Landroidx/`, `0` `AlertDialog`/`Spinner`, and strict `Ltoday/honkai/oronix/` scope (`apibridge/`, `api/`, `core/CompanionPackageVerifier`).
6. Static companion CLI asset (`assets/bin/arm64-v8a/oronix-api-tools`): DEFLATE-compressed, valid ELF64 little-endian `EM_AARCH64` (`183`), **0 `PT_INTERP`**, **0 `DT_NEEDED`**.
7. Single-signer certificate SHA-256 verification via `apksigner verify` (rejects multi-signer APKs; supports `--match-signer-apk` and `--expected-signer-sha256`).

---

## CI & Release Workflows

- [`.github/workflows/ci.yml`](../.github/workflows/ci.yml): runs native `ubuntu-24.04-arm` job `build-api-tools` (`musl-tools`, `make test-cli`, `make api-tools-asset`, `readelf` 0 `PT_INTERP`/0 `DT_NEEDED` verification + `--version` smoke test), then runs `build` on `ubuntu-latest` (`./tools/check-arch.sh`, `make test`, `make test-cli`, `tools/test_gen_release_manifest.py`, and debug + release APK builds consuming `PREBUILT_API_TOOLS_ASSET`).
- [`.github/workflows/release.yml`](../.github/workflows/release.yml): triggers on `v*` tags (`vX.Y.Z-rcN` as GitHub Pre-release, `vX.Y.Z` as Release), builds & verifies the static ARM64 asset in `build-api-tools` (`ubuntu-24.04-arm`, including `--version`, `oronix-api --version`, and `oronix-api list-applets`), validates the tag against `AndroidManifest.xml`, runs all 4 verification suites, builds & signs release + debug APKs and `.sha256` digests using `PREBUILT_API_TOOLS_ASSET`, generates `release-manifest.json` (`tools/gen-release-manifest.py`, `minHostVersionCode = 37` for Oronix `>= 0.6.0-rc2`), extracts top-level `CHANGELOG.md` notes, publishes the GitHub Release, pushes the single-commit orphan `release-meta` branch on stable tags guarded by `--check-downgrade-against` (exit `10` skips downgrade cleanly), and writes the release metadata and legacy `"api"` `updates-v1.json` fallback snippet to the Actions Step Summary.
