#!/usr/bin/env bash
set -euo pipefail

# Zero-dependency static architecture & hygiene gate for Oronix API.
# Enforces (5 gates):
#   1. Package-directory consistency & zero wildcard internal imports (java/ and test/)
#   2. Pure-JVM zero-Android & zero-JUnit boundary on java/today/honkai/oronix/api/*Logic.java and test/**
#   3. Zero AndroidX, zero AlertDialog/Spinner references
#   4. Manifest hygiene:
#      - exact package today.honkai.oronix.api, versionCode >= 1, minSdk=29/targetSdk=35
#      - ZERO INTERNET permission; ZERO SMS/CallLog/Contacts/Accessibility permissions
#      - strict closed <uses-permission> allowlist; all <uses-feature> required=false
#      - hardened <application>, <queries> only today.honkai.oronix, PROTOCOL_VERSION=1
#      - exact 6 components with strict export & provider/service rules
#   5. CLI wire protocol header hygiene (cli/jx_vapi_proto.h)

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

FAILURES=0

pass() {
    printf '  [PASS] %s\n' "$1"
}

fail() {
    printf '  [FAIL] %s\n' "$1" >&2
    FAILURES=$((FAILURES + 1))
}

scan_java_files() {
    local pat="$1"
    shift
    [ "$#" -eq 0 ] && return 0
    PAT="$pat" awk '
    BEGIN { pat = ENVIRON["PAT"] }
    FNR == 1 { in_bc = 0 }
    {
        line = $0
        n = length(line)
        out = ""
        in_str = 0
        in_chr = 0
        i = 1
        while (i <= n) {
            c = substr(line, i, 1)
            c2 = (i < n) ? substr(line, i, 2) : ""
            if (in_bc) {
                if (c2 == "*/") { in_bc = 0; i += 2 } else { i++ }
            } else if (in_str) {
                if (c == "\\") { i += 2 } else { if (c == "\"") in_str = 0; i++ }
            } else if (in_chr) {
                if (c == "\\") { i += 2 } else { if (c == "\047") in_chr = 0; i++ }
            } else if (c2 == "//") {
                break
            } else if (c2 == "/*") {
                in_bc = 1; i += 2
            } else if (c == "\"") {
                in_str = 1; out = out " "; i++
            } else if (c == "\047") {
                in_chr = 1; out = out " "; i++
            } else {
                out = out c; i++
            }
        }
        if (out ~ pat) {
            printf "%s:%d:%s\n", FILENAME, FNR, out
        }
    }' "$@"
}

echo "=== Oronix API Architecture & Hygiene Gate ==="

ALL_SRC_FILES=()
if [ -d "java" ]; then
    mapfile -t ALL_SRC_FILES < <(find java -name '*.java' | sort)
fi
ALL_TEST_FILES=()
if [ -d "test" ]; then
    mapfile -t ALL_TEST_FILES < <(find test -name '*.java' | sort)
fi
ALL_JAVA_FILES=("${ALL_SRC_FILES[@]}" "${ALL_TEST_FILES[@]}")

# 1. Package-directory consistency & zero wildcard internal imports
c1_err=0
if [ "${#ALL_SRC_FILES[@]}" -eq 0 ]; then
    fail "No Java source files found under java/"
    c1_err=1
else
    matches="$(awk '
        FNR == 1 {
            if (NR > 1 && !found) printf "%s: missing package declaration\n", prev_file
            prev_file = FILENAME; found = 0
        }
        found { next }
        /^[[:space:]]*package[[:space:]]+[a-zA-Z0-9_.]+[[:space:]]*;/ {
            sub(/^[[:space:]]*package[[:space:]]+/, "")
            sub(/[[:space:]]*;.*$/, "")
            pkg = $0; found = 1
            dir = FILENAME
            sub(/\/[^\/]+$/, "", dir)
            sub(/^(java|test)\//, "", dir)
            gsub(/\//, ".", dir)
            if (pkg != dir) {
                printf "%s: package '\''%s'\'' does not match directory '\''%s'\''\n", FILENAME, pkg, dir
            }
        }
        END {
            if (NR > 0 && !found) printf "%s: missing package declaration\n", prev_file
        }' "${ALL_JAVA_FILES[@]}")"
    if [ -n "$matches" ]; then
        while IFS= read -r m; do fail "$m"; done <<< "$matches"
        c1_err=1
    fi

    matches="$(scan_java_files '(^|[[:space:];])import[[:space:]]+(static[[:space:]]+)?today\.honkai\.oronix(\.[A-Za-z0-9_]+)*\.\*[[:space:]]*;' "${ALL_JAVA_FILES[@]}")"
    if [ -n "$matches" ]; then
        while IFS= read -r m; do fail "$m (wildcard internal import forbidden)"; done <<< "$matches"
        c1_err=1
    fi
fi
if [ "$c1_err" -eq 0 ]; then
    pass "1. Package-directory consistency & zero wildcard internal imports (${#ALL_SRC_FILES[@]} src, ${#ALL_TEST_FILES[@]} tests)"
fi

# 2. Pure-JVM zero-Android & zero-JUnit boundary
c2_err=0
PURE_JVM_FILES=()
mapfile -t LOGIC_FILES < <(find java/today/honkai/oronix/api -name '*Logic.java' 2>/dev/null | sort)
if [ "${#LOGIC_FILES[@]}" -eq 0 ]; then
    fail "Missing pure-JVM logic files under java/today/honkai/oronix/api/"
    c2_err=1
else
    PURE_JVM_FILES+=("${LOGIC_FILES[@]}")
fi
if [ "${#ALL_TEST_FILES[@]}" -eq 0 ]; then
    fail "No Java test files found under test/"
    c2_err=1
else
    PURE_JVM_FILES+=("${ALL_TEST_FILES[@]}")
fi
if [ "${#PURE_JVM_FILES[@]}" -gt 0 ]; then
    matches="$(scan_java_files '(^|[^A-Za-z0-9_$.])(android\.|org\.junit\.|junit\.)' "${PURE_JVM_FILES[@]}")"
    if [ -n "$matches" ]; then
        while IFS= read -r m; do fail "Pure-JVM zero-Android/zero-JUnit violation in $m"; done <<< "$matches"
        c2_err=1
    fi
fi
if [ "$c2_err" -eq 0 ]; then
    pass "2. Pure-JVM zero-Android & zero-JUnit boundary (${#PURE_JVM_FILES[@]} files)"
fi

# 3. Zero AndroidX, zero AlertDialog/Spinner references
c3_err=0
if [ "${#ALL_JAVA_FILES[@]}" -gt 0 ]; then
    matches="$(scan_java_files '(^|[^A-Za-z0-9_$.])(androidx\.|(android\.app\.)?AlertDialog([^A-Za-z0-9_]|$)|(android\.widget\.)?Spinner([^A-Za-z0-9_]|$))' "${ALL_JAVA_FILES[@]}")"
    if [ -n "$matches" ]; then
        while IFS= read -r m; do fail "Forbidden AndroidX/legacy widget reference in $m"; done <<< "$matches"
        c3_err=1
    fi
fi
if [ "$c3_err" -eq 0 ]; then
    pass "3. Zero AndroidX, zero AlertDialog/Spinner references"
fi

# 4. Manifest hygiene
c4_err=0
c4_out="$(python3 - <<'PY'
import sys
import xml.etree.ElementTree as ET

ANDROID_NS = "{http://schemas.android.com/apk/res/android}"
EXPECTED_PKG = "today.honkai.oronix.api"
EXPECTED_HOST_PKG = "today.honkai.oronix"

ALLOWED_PERMISSIONS = {
    "android.permission.POST_NOTIFICATIONS",
    "android.permission.VIBRATE",
    "android.permission.USE_BIOMETRIC",
    "android.permission.ACCESS_NETWORK_STATE",
    "android.permission.ACCESS_WIFI_STATE",
    "android.permission.CHANGE_WIFI_STATE",
    "android.permission.ACCESS_COARSE_LOCATION",
    "android.permission.ACCESS_FINE_LOCATION",
    "android.permission.CAMERA",
    "android.permission.BLUETOOTH",
    "android.permission.BLUETOOTH_ADMIN",
    "android.permission.BLUETOOTH_SCAN",
    "android.permission.BLUETOOTH_CONNECT",
    "android.permission.NFC",
    "android.permission.TRANSMIT_IR",
    "android.permission.FOREGROUND_SERVICE",
    "android.permission.FOREGROUND_SERVICE_LOCATION",
    "android.permission.FOREGROUND_SERVICE_CAMERA",
    "android.permission.FOREGROUND_SERVICE_SPECIAL_USE",
}

FORBIDDEN_EXPLICIT = {
    "android.permission.INTERNET",
    "android.permission.READ_SMS",
    "android.permission.SEND_SMS",
    "android.permission.RECEIVE_SMS",
    "android.permission.READ_CALL_LOG",
    "android.permission.WRITE_CALL_LOG",
    "android.permission.CALL_PHONE",
    "android.permission.READ_CONTACTS",
    "android.permission.WRITE_CONTACTS",
    "android.permission.BIND_ACCESSIBILITY_SERVICE",
}

COMPONENT_TAGS = {"activity", "activity-alias", "service", "receiver", "provider"}
EXPECTED_COMPONENTS = {
    ("activity", "today.honkai.oronix.apibridge.ApiBridgeSetupActivity"): True,
    ("service", "today.honkai.oronix.apibridge.ApiBridgeIpcService"): True,
    ("activity", "today.honkai.oronix.apibridge.ApiBridgeActionActivity"): True,
    ("service", "today.honkai.oronix.apibridge.ApiBridgeForegroundService"): False,
    ("provider", "today.honkai.oronix.apibridge.ApiShareProvider"): False,
    ("receiver", "today.honkai.oronix.apibridge.ApiNotifyActionReceiver"): False,
}

errs = []

def resolve_name(pkg, name):
    if not name:
        return ""
    if name.startswith("."):
        return pkg + name
    if "." not in name:
        return pkg + "." + name
    return name

try:
    root = ET.parse("AndroidManifest.xml").getroot()
    if root.tag.split("}", 1)[-1] != "manifest":
        errs.append("AndroidManifest.xml root element must be <manifest>")
    pkg = root.attrib.get("package", "")
    if pkg != EXPECTED_PKG:
        errs.append(f'package must be "{EXPECTED_PKG}" (got {pkg!r})')

    vc_raw = root.attrib.get(ANDROID_NS + "versionCode", "")
    try:
        vc = int(vc_raw, 10)
    except ValueError:
        vc = -1
    if vc < 1:
        errs.append(f"android:versionCode must be integer >= 1 (got {vc_raw!r})")

    uses_sdk = root.find("uses-sdk")
    if uses_sdk is None:
        errs.append("missing <uses-sdk>")
    else:
        if uses_sdk.attrib.get(ANDROID_NS + "minSdkVersion") != "29":
            errs.append("minSdkVersion must be 29")
        if uses_sdk.attrib.get(ANDROID_NS + "targetSdkVersion") != "35":
            errs.append("targetSdkVersion must be 35")

    seen_perms = set()
    for elem in root.iter():
        local = elem.tag.split("}", 1)[-1]
        if local in ("permission", "permission-tree", "permission-group"):
            errs.append(f"AndroidManifest.xml must not declare <{local}>")
        if local in ("uses-permission", "uses-permission-sdk-23"):
            pname = elem.attrib.get(ANDROID_NS + "name", "")
            if pname in FORBIDDEN_EXPLICIT:
                errs.append(f"FORBIDDEN permission declared: {pname}")
            elif pname not in ALLOWED_PERMISSIONS:
                errs.append(f"Unexpected permission outside allowlist: {pname!r}")
            if pname in seen_perms:
                errs.append(f"Duplicate permission declared: {pname}")
            seen_perms.add(pname)

    for feat in root.findall("uses-feature"):
        fname = feat.attrib.get(ANDROID_NS + "name", "")
        freq = feat.attrib.get(ANDROID_NS + "required")
        if freq != "false":
            errs.append(f'uses-feature {fname!r} must set android:required="false" (got {freq!r})')

    queries_nodes = root.findall("queries")
    if len(queries_nodes) != 1:
        errs.append(f"must have exactly 1 <queries> element (found {len(queries_nodes)})")
    else:
        q_pkgs = []
        for ch in list(queries_nodes[0]):
            ch_tag = ch.tag.split("}", 1)[-1]
            if ch_tag != "package":
                errs.append(f"<queries> must only contain <package>, found <{ch_tag}>")
            else:
                q_pkgs.append(ch.attrib.get(ANDROID_NS + "name"))
        if q_pkgs != [EXPECTED_HOST_PKG]:
            errs.append(f'<queries> must only query "{EXPECTED_HOST_PKG}" (got {q_pkgs!r})')

    app = root.find("application")
    if app is None:
        errs.append("missing <application>")
    else:
        for attr, expected in {
            "allowBackup": "false",
            "fullBackupContent": "false",
            "extractNativeLibs": "false",
            "usesCleartextTraffic": "false",
        }.items():
            actual = app.attrib.get(ANDROID_NS + attr)
            if actual != expected:
                errs.append(f'<application> must set android:{attr}="{expected}" (got {actual!r})')

        meta = {
            md.attrib.get(ANDROID_NS + "name"): md.attrib.get(ANDROID_NS + "value")
            for md in app.findall("meta-data")
            if md.attrib.get(ANDROID_NS + "name")
        }
        proto_key = EXPECTED_PKG + ".PROTOCOL_VERSION"
        if meta.get(proto_key) != "1":
            errs.append(f'<meta-data> {proto_key} must be "1" (got {meta.get(proto_key)!r})')

        found = {}
        for ch in list(app):
            tag = ch.tag.split("}", 1)[-1]
            if tag not in COMPONENT_TAGS:
                continue
            fqcn = resolve_name(pkg, ch.attrib.get(ANDROID_NS + "name", ""))
            key = (tag, fqcn)
            if key in found:
                errs.append(f"duplicate component: {key}")
            exp = ch.attrib.get(ANDROID_NS + "exported")
            found[key] = exp
            if key == ("activity", "today.honkai.oronix.apibridge.ApiBridgeActionActivity"):
                if ch.attrib.get(ANDROID_NS + "excludeFromRecents") != "true":
                    errs.append("ApiBridgeActionActivity must set excludeFromRecents=true")
                if ch.attrib.get(ANDROID_NS + "noHistory") != "true":
                    errs.append("ApiBridgeActionActivity must set noHistory=true")
            if key == ("provider", "today.honkai.oronix.apibridge.ApiShareProvider"):
                if ch.attrib.get(ANDROID_NS + "authorities") != "today.honkai.oronix.api.share":
                    errs.append("ApiShareProvider must use authority today.honkai.oronix.api.share")
                if ch.attrib.get(ANDROID_NS + "grantUriPermissions") != "true":
                    errs.append("ApiShareProvider must set grantUriPermissions=true")

        for key, want_exp in EXPECTED_COMPONENTS.items():
            if key not in found:
                errs.append(f"missing expected component: {key}")
            else:
                want_str = "true" if want_exp else "false"
                if found[key] != want_str:
                    errs.append(f"{key[1]} must set android:exported={want_str!r} (got {found[key]!r})")
        for key in sorted(set(found.keys()) - set(EXPECTED_COMPONENTS.keys())):
            errs.append(f"unexpected component declared: {key}")
except Exception as e:
    errs.append(f"Failed to parse AndroidManifest.xml: {e}")

for err in errs:
    print(err)
sys.exit(1 if errs else 0)
PY
)" || c4_err=1
if [ -n "$c4_out" ]; then
    while IFS= read -r m; do fail "$m"; done <<< "$c4_out"
fi
if [ "$c4_err" -eq 0 ]; then
    pass "4. Manifest hygiene (0 INTERNET, closed permission allowlist, required=false features, hardened <application>, PROTOCOL_VERSION=1, 6 exact components)"
fi

# 5. CLI wire protocol header hygiene
c5_err=0
c5_out="$(python3 - <<'PY'
import sys
errs = []
try:
    with open("cli/jx_vapi_proto.h", "r", encoding="utf-8") as fh:
        hdr = fh.read()
    for token in (
        "0x41504931U",
        "VAPI_PROTO_VER",
        "VAPI_MAX_PAYLOAD_LEN",
        "VAPI_DEFAULT_GUEST_SOCK",
        "VAPI_GUEST_TOOLS_DIR",
        "VAPI_MSG_REQ",
        "VAPI_MSG_RESP",
        "VAPI_MSG_EVENT",
        "VAPI_MSG_CANCEL",
        "VAPI_FLAG_HAS_FD",
        "VAPI_FLAG_STREAM",
        "struct vapi_msg_hdr",
    ):
        if token not in hdr:
            errs.append(f"cli/jx_vapi_proto.h missing expected symbol: {token}")
except Exception as e:
    errs.append(f"Failed to read cli/jx_vapi_proto.h: {e}")
for err in errs:
    print(err)
sys.exit(1 if errs else 0)
PY
)" || c5_err=1
if [ -n "$c5_out" ]; then
    while IFS= read -r m; do fail "$m"; done <<< "$c5_out"
fi
if [ "$c5_err" -eq 0 ]; then
    pass "5. CLI wire protocol header hygiene (cli/jx_vapi_proto.h)"
fi

if [ "$FAILURES" -gt 0 ]; then
    printf '=== Architecture gate FAILED (%d violation(s)) ===\n' "$FAILURES" >&2
    exit 1
fi
echo "=== Architecture gate PASSED ==="
