#!/usr/bin/env python3
"""Zero-external-dependency 7-point binary gate for oronix-api.apk.

Gates enforced:
  1. Permission & feature hygiene: ZERO INTERNET, ZERO SMS/CallLog/Contacts/Accessibility,
     every declared permission inside closed v1 allowlist, and all <uses-feature>
     required=false
  2. Component hardening: exact 6 components with strict export flags, ActionActivity
     excludeFromRecents/noHistory, ApiShareProvider non-exported + grantUriPermissions=true
  3. Zero lib/ or *.so ZIP entries, at least one classes*.dex, and zero NATIVE DEX methods
  4. Manifest & DEX contract verification: exact package, versionCode >= 1,
     minSdk=29/targetSdk=35, hardened <application>, PROTOCOL_VERSION == 1,
     <queries> only today.honkai.oronix, all 6 Manifest components exist in DEX with
     default <init>()V, and frozen IPC v1 Binder descriptors are preserved in DEX
  5. DEX purity (type_ids): zero Landroidx/, zero AlertDialog/Spinner, zero unexpected
     Ltoday/honkai/oronix/ refs outside apibridge/, api/, core/CompanionPackageVerifier
  6. Static companion CLI asset (`assets/bin/arm64-v8a/oronix-api-tools`):
     present in APK (DEFLATE), valid ELF64 LE EM_AARCH64 (183), 0 PT_INTERP, 0 DT_NEEDED
  7. Single-signer certificate SHA-256 verification via `apksigner verify`
     (reject multi-signer; optionally match --match-signer-apk / --expected-signer-sha256)
"""

import argparse
import hmac
import os
import re
import struct
import subprocess
import sys
import tempfile
import zipfile

EXPECTED_PKG = "today.honkai.oronix.api"
EXPECTED_HOST_PKG = "today.honkai.oronix"
PROTOCOL_VERSION_META = "today.honkai.oronix.api.PROTOCOL_VERSION"
API_TOOLS_ASSET_PATH = "assets/bin/arm64-v8a/oronix-api-tools"
MIN_VERSION_CODE = 1
EXPECTED_MIN_SDK = 29
EXPECTED_TARGET_SDK = 35
EXPECTED_BINDER_DESCRIPTORS = (
    "today.honkai.oronix.api.IApiBridgeService",
    "today.honkai.oronix.api.IApiBridgeCallback",
)
ORONIX_DESC_PREFIX = "Ltoday/honkai/oronix/"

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

FORBIDDEN_PERMISSIONS = {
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


def run_cmd(argv):
    res = subprocess.run(argv, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
    if res.returncode != 0:
        detail = (res.stderr or res.stdout).strip()
        raise RuntimeError(f"Command failed ({res.returncode}): {' '.join(argv)}\n{detail}")
    return res.stdout


class XmlNode:
    def __init__(self, tag, indent):
        self.tag = tag
        self.indent = indent
        self.attrs = {}
        self.children = []

    def iter_all(self):
        yield self
        for ch in self.children:
            yield from ch.iter_all()


def parse_aapt2_attr_value(raw_val):
    s = raw_val.strip()
    m = re.match(r'^"((?:[^"\\]|\\.)*)"(?:\s+\(Raw:\s*"(?:[^"\\]|\\.)*"\))?$', s)
    if m:
        return ("str", m.group(1))
    m = re.match(r"^\(type\s+0x([0-9a-fA-F]+)\)0x([0-9a-fA-F]+)$", s)
    if m:
        t = int(m.group(1), 16)
        v = int(m.group(2), 16)
        if t == 0x12:
            return ("bool", v != 0)
        return ("int", v)
    if s == "true":
        return ("bool", True)
    if s == "false":
        return ("bool", False)
    if re.fullmatch(r"0x[0-9a-fA-F]+", s):
        return ("int", int(s, 16))
    if re.fullmatch(r"-?[0-9]+", s):
        return ("int", int(s, 10))
    return ("raw", s)


def parse_aapt2_xmltree(text):
    root = XmlNode("__root__", -1)
    stack = [root]
    elem_re = re.compile(r"^(\s*)E:\s*([^\s(]+)")
    attr_re = re.compile(r"^(\s*)A:\s*(?:(?:https?://[^\s=]+|android):)?([A-Za-z0-9_.-]+)(?:\(0x[0-9a-fA-F]+\))?=(.*)$")

    for line in text.splitlines():
        em = elem_re.match(line)
        if em:
            indent = len(em.group(1))
            tag = em.group(2)
            while len(stack) > 1 and stack[-1].indent >= indent:
                stack.pop()
            node = XmlNode(tag, indent)
            stack[-1].children.append(node)
            stack.append(node)
            continue
        am = attr_re.match(line)
        if am and len(stack) > 1:
            indent = len(am.group(1))
            while len(stack) > 1 and stack[-1].indent >= indent:
                stack.pop()
            stack[-1].attrs[am.group(2)] = parse_aapt2_attr_value(am.group(3))
    return root


def attr_as_bool(attr):
    if attr is None:
        return None
    kind, val = attr
    if kind == "bool":
        return val
    if kind == "int":
        return val != 0
    if kind == "str":
        if val == "true":
            return True
        if val == "false":
            return False
    return None


def attr_as_int(attr):
    if attr is None:
        return None
    kind, val = attr
    if kind == "int":
        return val
    if kind == "str" and re.fullmatch(r"-?[0-9]+", val):
        return int(val, 10)
    return None


def attr_as_str(attr):
    if attr is None:
        return None
    kind, val = attr
    if kind == "str":
        return val
    if kind in ("int", "bool"):
        return str(val)
    return None


def resolve_name(pkg, name):
    if not name:
        return ""
    if name.startswith("."):
        return pkg + name
    if "." not in name:
        return pkg + "." + name
    return name


def parse_dex_types(data, entry_name):
    if len(data) < 0x70:
        raise ValueError(f"{entry_name}: truncated DEX header")
    magic = data[:8]
    if not (magic[:4] == b"dex\n" and magic[4:7].isdigit() and magic[7:8] == b"\x00"):
        raise ValueError(f"{entry_name}: invalid DEX magic {magic!r}")
    endian_tag = struct.unpack_from("<I", data, 0x28)[0]
    endian = "<" if endian_tag == 0x12345678 else (">" if endian_tag == 0x78563412 else None)
    if endian is None:
        raise ValueError(f"{entry_name}: invalid endian_tag 0x{endian_tag:08x}")
    string_ids_size, string_ids_off = struct.unpack_from(endian + "II", data, 0x38)
    type_ids_size, type_ids_off = struct.unpack_from(endian + "II", data, 0x40)
    class_defs_size, class_defs_off = struct.unpack_from(endian + "II", data, 0x60)

    def read_string(idx):
        s_off = struct.unpack_from(endian + "I", data, string_ids_off + idx * 4)[0]
        pos = s_off
        for _ in range(5):
            b = data[pos]
            pos += 1
            if (b & 0x80) == 0:
                break
        end = data.find(b"\x00", pos)
        return data[pos:end].decode("utf-8", errors="replace")

    all_strings = [read_string(i) for i in range(string_ids_size)]
    type_descs = [all_strings[struct.unpack_from(endian + "I", data, type_ids_off + i * 4)[0]] for i in range(type_ids_size)]
    class_defs = [type_descs[struct.unpack_from(endian + "I", data, class_defs_off + i * 32)[0]] for i in range(class_defs_size)]
    return all_strings, type_descs, class_defs


def parse_dexdump(dexdump_bin, dex_path):
    out = run_cmd([dexdump_bin, dex_path])
    methods_by_cls = {}
    native_methods = []
    cur_cls = None
    last_name = None
    last_type = None
    in_methods = False
    for line in out.splitlines():
        mc = re.match(r"^\s*Class descriptor\s*:\s*'L([^;]+);'", line)
        if mc:
            cur_cls = mc.group(1).replace("/", ".")
            methods_by_cls.setdefault(cur_cls, set())
            last_name = last_type = None
            in_methods = False
            continue
        if not cur_cls:
            continue
        if re.match(r"^\s*(Direct|Virtual) methods\s*-", line):
            in_methods = True
            last_name = last_type = None
            continue
        if re.match(r"^\s*(Static|Instance) fields\s*-", line):
            in_methods = False
            last_name = last_type = None
            continue
        if not in_methods:
            continue
        mn = re.match(r"^\s*name\s*:\s*'([^']+)'", line)
        if mn:
            last_name = mn.group(1)
            last_type = None
            continue
        mt = re.match(r"^\s*type\s*:\s*'(\([^']*\)[^']*)'", line)
        if mt and last_name is not None:
            last_type = mt.group(1)
            methods_by_cls[cur_cls].add(last_name + last_type)
            continue
        ma = re.match(r"^\s*access\s*:\s*0x([0-9a-fA-F]+)\s+\(([^)]+)\)", line)
        if ma and last_name is not None and last_type is not None:
            if (int(ma.group(1), 16) & 0x0100) != 0 or "NATIVE" in ma.group(2).split():
                native_methods.append((cur_cls, last_name, last_type))
            last_name = last_type = None
    return methods_by_cls, native_methods


def verify_static_arm64_elf(data):
    errs = []
    if len(data) < 64:
        return [f"ELF truncated ({len(data)} bytes)"]
    if data[:4] != b"\x7fELF":
        return ["Invalid ELF magic"]
    if data[4] != 2 or data[5] != 1:
        errs.append(f"Expected ELF64 LE, got class={data[4]} data={data[5]}")
    e_type, e_machine = struct.unpack_from("<HH", data, 16)
    if e_type not in (2, 3):
        errs.append(f"Expected ET_EXEC/ET_DYN, got e_type={e_type}")
    if e_machine != 183:
        errs.append(f"Expected EM_AARCH64 (183), got e_machine={e_machine}")
    e_phoff = struct.unpack_from("<Q", data, 32)[0]
    e_phentsize, e_phnum = struct.unpack_from("<HH", data, 54)
    if e_phnum <= 0 or e_phentsize < 56 or e_phoff + e_phnum * e_phentsize > len(data):
        return errs + ["Invalid program header table"]
    pt_load = 0
    for i in range(e_phnum):
        off = e_phoff + i * e_phentsize
        p_type = struct.unpack_from("<I", data, off)[0]
        p_offset = struct.unpack_from("<Q", data, off + 8)[0]
        p_filesz = struct.unpack_from("<Q", data, off + 32)[0]
        if p_type == 3:
            errs.append("Forbidden PT_INTERP segment in static arm64 binary")
        elif p_type == 1:
            pt_load += 1
        elif p_type == 2:
            for d in range(p_filesz // 16):
                d_tag = struct.unpack_from("<q", data, p_offset + d * 16)[0]
                if d_tag == 0:
                    break
                if d_tag == 1:
                    errs.append("Forbidden DT_NEEDED in static arm64 binary")
    if pt_load == 0:
        errs.append("ELF contains no PT_LOAD segments")
    return errs


def extract_single_signer_sha256(apksigner, apk_path):
    out = run_cmd([apksigner, "verify", "--verbose", "--print-certs", apk_path])
    num_match = re.search(r"^\s*Number of signers:\s*(\d+)\s*$", out, re.MULTILINE)
    if num_match is not None and int(num_match.group(1)) != 1:
        raise ValueError(f"{apk_path}: expected 1 signer, got {num_match.group(1)}")
    if re.search(r"^\s*(?:V\d+(?:\.\d+)?\s+)?Signer #([2-9]|[1-9]\d+)\b", out, re.MULTILINE):
        raise ValueError(f"{apk_path}: multiple signers detected")
    digest_re = re.compile(
        r"^\s*(?:Signer #\d+|V\d+(?:\.\d+)? Signer:)\s+certificate SHA-256 digest:\s*([0-9a-fA-F]{64})\s*$",
        re.MULTILINE,
    )
    digests = sorted({m.group(1).lower() for m in digest_re.finditer(out)})
    if len(digests) != 1:
        raise ValueError(f"{apk_path}: expected 1 unique signer SHA-256, found {len(digests)}")
    return digests[0]


def normalize_sha256(raw):
    s = re.sub(r"[:\s]", "", raw).lower()
    if not re.fullmatch(r"[0-9a-f]{64}", s):
        raise ValueError(f"Invalid SHA-256 hex digest: {raw!r}")
    return s


def main():
    ap = argparse.ArgumentParser(description="7-point binary gate for oronix-api.apk")
    ap.add_argument("--apk", required=True)
    ap.add_argument("--aapt2", required=True)
    ap.add_argument("--apksigner", required=True)
    ap.add_argument("--dexdump", required=True)
    ap.add_argument("--match-signer-apk", default="")
    ap.add_argument("--expected-signer-sha256", default="")
    args = ap.parse_args()

    print(f"=== Oronix API 7-Point Binary Gate ({args.apk}) ===")
    failures = 0

    def report(ok, msg):
        nonlocal failures
        if ok:
            print(f"  [PASS] {msg}")
        else:
            print(f"  [FAIL] {msg}", file=sys.stderr)
            failures += 1

    xml_out = run_cmd([args.aapt2, "dump", "xmltree", args.apk, "--file", "AndroidManifest.xml"])
    perms_out = run_cmd([args.aapt2, "dump", "permissions", args.apk])
    root = parse_aapt2_xmltree(xml_out)
    manifest = next((c for c in root.children if c.tag == "manifest"), None)
    if manifest is None:
        report(False, "Could not parse <manifest> from compiled AndroidManifest.xml")
        sys.exit(1)

    # Gate 1: Permission & feature hygiene
    g1_errs = []
    dumped_perms = set()
    for line in perms_out.splitlines():
        m = re.match(r"^\s*uses-permission:\s*name='([^']+)'", line)
        if m:
            dumped_perms.add(m.group(1))
    xml_perms = set()
    for node in manifest.iter_all():
        if node.tag in ("permission", "permission-tree", "permission-group"):
            g1_errs.append(f"Forbidden <{node.tag}> declared")
        elif node.tag in ("uses-permission", "uses-permission-sdk-23"):
            p = attr_as_str(node.attrs.get("name")) or ""
            xml_perms.add(p)
        elif node.tag == "uses-feature":
            req = attr_as_bool(node.attrs.get("required"))
            if req is not False:
                g1_errs.append(f"uses-feature {attr_as_str(node.attrs.get('name'))!r} must set required=false")
    for p in sorted(dumped_perms | xml_perms):
        if p in FORBIDDEN_PERMISSIONS:
            g1_errs.append(f"FORBIDDEN permission present: {p}")
        elif p not in ALLOWED_PERMISSIONS:
            g1_errs.append(f"Permission outside closed allowlist: {p}")
    report(not g1_errs, f"1. Permission & feature hygiene ({len(xml_perms)} allowlisted, 0 INTERNET)" + (f": {g1_errs}" if g1_errs else ""))

    # Gate 2: Component hardening
    g2_errs = []
    pkg = attr_as_str(manifest.attrs.get("package")) or ""
    app = next((c for c in manifest.children if c.tag == "application"), None)
    found_comps = {}
    if app is None:
        g2_errs.append("Missing <application>")
    else:
        for ch in app.children:
            if ch.tag not in COMPONENT_TAGS:
                continue
            fqcn = resolve_name(pkg, attr_as_str(ch.attrs.get("name")) or "")
            key = (ch.tag, fqcn)
            found_comps[key] = attr_as_bool(ch.attrs.get("exported"))
            if key == ("activity", "today.honkai.oronix.apibridge.ApiBridgeActionActivity"):
                if attr_as_bool(ch.attrs.get("excludeFromRecents")) is not True:
                    g2_errs.append("ApiBridgeActionActivity missing excludeFromRecents=true")
                if attr_as_bool(ch.attrs.get("noHistory")) is not True:
                    g2_errs.append("ApiBridgeActionActivity missing noHistory=true")
            if key == ("provider", "today.honkai.oronix.apibridge.ApiShareProvider"):
                if attr_as_str(ch.attrs.get("authorities")) != "today.honkai.oronix.api.share":
                    g2_errs.append("ApiShareProvider unexpected authorities")
                if attr_as_bool(ch.attrs.get("grantUriPermissions")) is not True:
                    g2_errs.append("ApiShareProvider missing grantUriPermissions=true")
        for key, want_exp in EXPECTED_COMPONENTS.items():
            if key not in found_comps:
                g2_errs.append(f"Missing component {key}")
            elif found_comps[key] is not want_exp:
                g2_errs.append(f"Component {key[1]} exported={found_comps[key]} (expected {want_exp})")
        for extra in sorted(set(found_comps.keys()) - set(EXPECTED_COMPONENTS.keys())):
            g2_errs.append(f"Unexpected component {extra}")
    report(not g2_errs, "2. Component hardening (6 exact components)" + (f": {g2_errs}" if g2_errs else ""))

    # Inspect APK ZIP + DEX
    all_strings = set()
    all_type_descs = set()
    methods_by_cls = {}
    native_methods = []
    g3_errs = []
    g6_errs = []
    with zipfile.ZipFile(args.apk, "r") as zf:
        names = zf.namelist()
        bad_libs = [n for n in names if n.startswith("lib/") or n.endswith(".so")]
        if bad_libs:
            g3_errs.append(f"Forbidden native libs in APK: {bad_libs}")
        dex_entries = sorted(n for n in names if re.fullmatch(r"classes[0-9]*\.dex", n))
        if not dex_entries:
            g3_errs.append("No classes*.dex found in APK")
        with tempfile.TemporaryDirectory(prefix="verify-api-dex-") as tmpdir:
            for de in dex_entries:
                dex_bytes = zf.read(de)
                strs, tdescs, _ = parse_dex_types(dex_bytes, de)
                all_strings.update(strs)
                all_type_descs.update(tdescs)
                dex_file = os.path.join(tmpdir, de)
                with open(dex_file, "wb") as out_fh:
                    out_fh.write(dex_bytes)
                mbc, nm = parse_dexdump(args.dexdump, dex_file)
                for k, v in mbc.items():
                    methods_by_cls.setdefault(k, set()).update(v)
                native_methods.extend(nm)
        if native_methods:
            g3_errs.append(f"Forbidden NATIVE DEX methods: {native_methods[:5]}")

        if API_TOOLS_ASSET_PATH not in names:
            g6_errs.append(f"Missing {API_TOOLS_ASSET_PATH}")
        else:
            info = zf.getinfo(API_TOOLS_ASSET_PATH)
            if info.compress_type != zipfile.ZIP_DEFLATED:
                g6_errs.append(f"{API_TOOLS_ASSET_PATH} must be DEFLATE compressed")
            elf_bytes = zf.read(API_TOOLS_ASSET_PATH)
            g6_errs.extend(verify_static_arm64_elf(elf_bytes))

    report(not g3_errs, "3. Zero native .so libs & zero NATIVE DEX methods" + (f": {g3_errs}" if g3_errs else ""))

    # Gate 4: Manifest & DEX contracts
    g4_errs = []
    if pkg != EXPECTED_PKG:
        g4_errs.append(f"Unexpected package {pkg!r}")
    vc = attr_as_int(manifest.attrs.get("versionCode"))
    if vc is None or vc < MIN_VERSION_CODE:
        g4_errs.append(f"versionCode={vc} < {MIN_VERSION_CODE}")
    uses_sdk = next((c for c in manifest.children if c.tag == "uses-sdk"), None)
    if uses_sdk is None:
        g4_errs.append("Missing <uses-sdk>")
    else:
        if attr_as_int(uses_sdk.attrs.get("minSdkVersion")) != EXPECTED_MIN_SDK:
            g4_errs.append("minSdkVersion != 29")
        if attr_as_int(uses_sdk.attrs.get("targetSdkVersion")) != EXPECTED_TARGET_SDK:
            g4_errs.append("targetSdkVersion != 35")
    queries = [c for c in manifest.children if c.tag == "queries"]
    if len(queries) != 1:
        g4_errs.append(f"Expected 1 <queries>, found {len(queries)}")
    else:
        qpkgs = [attr_as_str(ch.attrs.get("name")) for ch in queries[0].children if ch.tag == "package"]
        if qpkgs != [EXPECTED_HOST_PKG]:
            g4_errs.append(f"Unexpected <queries> packages: {qpkgs}")
    if app is not None:
        for attr in ("allowBackup", "extractNativeLibs", "usesCleartextTraffic"):
            if attr_as_bool(app.attrs.get(attr)) is not False:
                g4_errs.append(f"<application> android:{attr} must be false")
        proto_val = None
        for md in app.children:
            if md.tag == "meta-data" and attr_as_str(md.attrs.get("name")) == PROTOCOL_VERSION_META:
                proto_val = attr_as_int(md.attrs.get("value"))
        if proto_val != 1:
            g4_errs.append(f"{PROTOCOL_VERSION_META} must be 1 (got {proto_val!r})")
    for _, cls_name in EXPECTED_COMPONENTS:
        if cls_name not in methods_by_cls or "<init>()V" not in methods_by_cls[cls_name]:
            g4_errs.append(f"Manifest component {cls_name} missing default <init>()V in DEX")
    for desc in EXPECTED_BINDER_DESCRIPTORS:
        if desc not in all_strings:
            g4_errs.append(f"Frozen Binder descriptor missing from DEX: {desc}")
    report(not g4_errs, "4. Manifest & DEX contracts (PROTOCOL_VERSION=1, 6 components, Binder descriptors)" + (f": {g4_errs}" if g4_errs else ""))

    # Gate 5: DEX purity
    g5_errs = []
    for td in sorted(all_type_descs):
        if td.startswith("Landroidx/"):
            g5_errs.append(f"Forbidden AndroidX type in DEX: {td}")
        elif td in ("Landroid/app/AlertDialog;", "Landroid/widget/Spinner;"):
            g5_errs.append(f"Forbidden legacy widget in DEX: {td}")
        elif td.startswith(ORONIX_DESC_PREFIX):
            ok_prefix = (
                td.startswith("Ltoday/honkai/oronix/apibridge/")
                or td.startswith("Ltoday/honkai/oronix/api/")
                or td.startswith("Ltoday/honkai/oronix/core/CompanionPackageVerifier")
            )
            if not ok_prefix:
                g5_errs.append(f"Unexpected Oronix type in DEX: {td}")
    report(not g5_errs, "5. DEX purity (0 AndroidX, 0 AlertDialog/Spinner, strict package scope)" + (f": {g5_errs[:5]}" if g5_errs else ""))

    # Gate 6: Static arm64 CLI asset
    report(not g6_errs, f"6. Static arm64 CLI asset ({API_TOOLS_ASSET_PATH})" + (f": {g6_errs}" if g6_errs else ""))

    # Gate 7: Single-signer SHA-256 verification
    g7_errs = []
    try:
        sha = extract_single_signer_sha256(args.apksigner, args.apk)
        if args.expected_signer_sha256:
            want = normalize_sha256(args.expected_signer_sha256)
            if not hmac.compare_digest(sha, want):
                g7_errs.append(f"Signer SHA-256 mismatch vs expected ({sha} != {want})")
        if args.match_signer_apk:
            host_sha = extract_single_signer_sha256(args.apksigner, args.match_signer_apk)
            if not hmac.compare_digest(sha, host_sha):
                g7_errs.append(f"Signer SHA-256 mismatch vs {args.match_signer_apk}")
    except Exception as e:
        g7_errs.append(str(e))
    report(not g7_errs, "7. Single-signer SHA-256 verification" + (f": {g7_errs}" if g7_errs else ""))

    if failures > 0:
        print(f"=== Binary gate FAILED ({failures} gate(s)) ===", file=sys.stderr)
        sys.exit(1)
    print("=== Binary gate PASSED (7/7 gates) ===")


if __name__ == "__main__":
    main()
