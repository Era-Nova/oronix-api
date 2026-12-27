package today.honkai.oronix.api;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Pure-JVM Oronix API Bridge protocol constants, capability domain policies, method registry,
 * bounded JSON codec, errno mapper, and static arm64 ELF64 validator shared byte-for-byte
 * between {@code today.honkai.oronix} and {@code today.honkai.oronix.api}.
 *
 * Strictly zero {@code android.*} and zero JUnit dependencies.
 */
public final class ApiBridgeLogic {
    public static final String COMPANION_PACKAGE = "today.honkai.oronix.api";
    public static final String HOST_PACKAGE = "today.honkai.oronix";
    public static final String IPC_SERVICE_CLASS = "today.honkai.oronix.apibridge.ApiBridgeIpcService";
    public static final String SETUP_ACTIVITY_CLASS = "today.honkai.oronix.apibridge.ApiBridgeSetupActivity";
    public static final String ACTION_ACTIVITY_CLASS = "today.honkai.oronix.apibridge.ApiBridgeActionActivity";
    public static final String SHARE_PROVIDER_AUTHORITY = "today.honkai.oronix.api.share";
    public static final String META_PROTOCOL_VERSION = "today.honkai.oronix.api.PROTOCOL_VERSION";
    public static final String EXTRA_ACTION_TOKEN = "today.honkai.oronix.api.EXTRA_ACTION_TOKEN";

    public static final String ASSET_REL_PATH = "assets/bin/arm64-v8a/oronix-api-tools";
    public static final String GUEST_TOOLS_DIR = "/run/oronix/api-tools";
    public static final String TOOL_BIN_NAME = "oronix-api-tools";
    public static final String DEFAULT_GUEST_SOCK = "/run/user/0/api.sock";
    public static final int MAX_ASSET_BYTES = 4 * 1024 * 1024;

    public static final int PROTOCOL_VERSION = 1;
    public static final int MAX_JSON_BYTES = 65536;
    public static final int MAX_METHOD_LEN = 64;
    public static final int MAX_JSON_DEPTH = 16;
    public static final int MAX_CONCURRENT_CALLS = 16;
    public static final int MAX_AUDIT_ENTRIES = 64;
    public static final int ACTION_TOKEN_HEX_LEN = 32;
    public static final long ACTION_TOKEN_TTL_MS = 30_000L;

    /* Capability domains (5 domains, 2 bits each in domainPolicyPacked). */
    public static final int DOMAIN_DEVICE = 0;
    public static final int DOMAIN_UI = 1;
    public static final int DOMAIN_LOCATION = 2;
    public static final int DOMAIN_CAMERA = 3;
    public static final int DOMAIN_NEARBY = 4;
    public static final int DOMAIN_COUNT = 5;

    /* Companion-owned per-domain policy ceiling. */
    public static final int POLICY_OFF = 0;
    public static final int POLICY_ASK = 1;
    public static final int POLICY_ALLOW = 2;

    /* Companion status flags bitmask. */
    public static final int STATUS_SERVICE_READY = 1 << 0;
    public static final int STATUS_GLOBAL_ENABLED = 1 << 1;
    public static final int STATUS_FGS_ACTIVE = 1 << 2;
    public static final int STATUS_ACTIVE_CALLS_SHIFT = 16;
    public static final int STATUS_ACTIVE_CALLS_MASK = 0x3F << 16;

    /* Invoke flags passed from host on TX_INVOKE. */
    public static final int INVOKE_FLAG_STREAM = 1 << 0;
    public static final int INVOKE_FLAG_HOST_FOREGROUND = 1 << 1;
    public static final int INVOKE_FLAG_PRIVACY_LOCKED = 1 << 2;

    /* Result / accept codes (0 = success / accepted). */
    public static final int RESULT_OK = 0;
    public static final int INVOKE_ACCEPTED = 0;
    public static final int ERR_DISABLED = 1;
    public static final int ERR_POLICY_DENIED = 2;
    public static final int ERR_NO_PERMISSION = 3;
    public static final int ERR_PRIVACY_LOCKED = 4;
    public static final int ERR_INVALID_ARGS = 5;
    public static final int ERR_UNKNOWN_METHOD = 6;
    public static final int ERR_UNSUPPORTED = 7;
    public static final int ERR_BUSY = 8;
    public static final int ERR_TIMEOUT = 9;
    public static final int ERR_CANCELLED = 10;
    public static final int ERR_SECURITY = 11;
    public static final int ERR_TOO_MANY_CALLS = 12;
    public static final int ERR_BACKGROUND_RESTRICTED = 13;
    public static final int ERR_INTERNAL = 14;
    public static final int ERR_USER_DENIED = 15;

    /* Event types emitted via TX_CB_EVENT / VAPI_MSG_EVENT. */
    public static final int EVENT_DATA = 1;
    public static final int EVENT_ACTION_REQUIRED = 2;
    public static final int EVENT_PROGRESS = 3;

    /* Canonical v1 API method names. */
    public static final String METHOD_SYSTEM_STATUS = "system.status";
    public static final String METHOD_SYSTEM_CAPS = "system.caps";

    public static final String METHOD_DEVICE_INFO = "device.info";
    public static final String METHOD_DEVICE_BATTERY = "device.battery";
    public static final String METHOD_DEVICE_BRIGHTNESS = "device.brightness";
    public static final String METHOD_DEVICE_VOLUME = "device.volume";
    public static final String METHOD_DEVICE_VIBRATE = "device.vibrate";
    public static final String METHOD_DEVICE_TORCH = "device.torch";
    public static final String METHOD_DEVICE_TTS = "device.tts";
    public static final String METHOD_DEVICE_SENSOR_LIST = "device.sensor.list";
    public static final String METHOD_DEVICE_SENSOR_STREAM = "device.sensor.stream";

    public static final String METHOD_UI_TOAST = "ui.toast";
    public static final String METHOD_UI_NOTIFY_POST = "ui.notify.post";
    public static final String METHOD_UI_NOTIFY_REMOVE = "ui.notify.remove";
    public static final String METHOD_UI_NOTIFY_LIST = "ui.notify.list";
    public static final String METHOD_UI_DIALOG = "ui.dialog";
    public static final String METHOD_UI_SHARE = "ui.share";
    public static final String METHOD_UI_CLIPBOARD_GET = "ui.clipboard.get";
    public static final String METHOD_UI_CLIPBOARD_SET = "ui.clipboard.set";
    public static final String METHOD_UI_BIOMETRIC = "ui.biometric";

    public static final String METHOD_LOCATION_GET = "location.get";
    public static final String METHOD_LOCATION_WATCH = "location.watch";
    public static final String METHOD_NETWORK_INFO = "network.info";
    public static final String METHOD_WIFI_INFO = "wifi.info";
    public static final String METHOD_WIFI_SCAN = "wifi.scan";

    public static final String METHOD_CAMERA_INFO = "camera.info";
    public static final String METHOD_CAMERA_PHOTO = "camera.photo";

    public static final String METHOD_BT_STATUS = "bt.status";
    public static final String METHOD_BT_SCAN = "bt.scan";
    public static final String METHOD_NFC_STATUS = "nfc.status";
    public static final String METHOD_IR_FREQUENCIES = "ir.frequencies";
    public static final String METHOD_IR_TRANSMIT = "ir.transmit";

    public static final List<String> CORE_APPLET_LINKS = Collections.unmodifiableList(
        Arrays.asList("oronix-api"));

    public static final List<String> TERMUX_COMPAT_APPLETS = Collections.unmodifiableList(Arrays.asList(
        "termux-battery-status",
        "termux-brightness",
        "termux-volume",
        "termux-vibrate",
        "termux-torch",
        "termux-tts-speak",
        "termux-sensor",
        "termux-toast",
        "termux-notification",
        "termux-notification-remove",
        "termux-notification-list",
        "termux-dialog",
        "termux-share",
        "termux-clipboard-get",
        "termux-clipboard-set",
        "termux-fingerprint",
        "termux-location",
        "termux-wifi-connectioninfo",
        "termux-wifi-scaninfo",
        "termux-camera-info",
        "termux-camera-photo",
        "termux-infrared-frequencies",
        "termux-infrared-transmit",
        "termux-open-url"
    ));

    private static final Map<String, Integer> METHOD_DOMAINS;
    static {
        Map<String, Integer> m = new LinkedHashMap<>();
        m.put(METHOD_DEVICE_INFO, DOMAIN_DEVICE);
        m.put(METHOD_DEVICE_BATTERY, DOMAIN_DEVICE);
        m.put(METHOD_DEVICE_BRIGHTNESS, DOMAIN_DEVICE);
        m.put(METHOD_DEVICE_VOLUME, DOMAIN_DEVICE);
        m.put(METHOD_DEVICE_VIBRATE, DOMAIN_DEVICE);
        m.put(METHOD_DEVICE_TORCH, DOMAIN_DEVICE);
        m.put(METHOD_DEVICE_TTS, DOMAIN_DEVICE);
        m.put(METHOD_DEVICE_SENSOR_LIST, DOMAIN_DEVICE);
        m.put(METHOD_DEVICE_SENSOR_STREAM, DOMAIN_DEVICE);

        m.put(METHOD_UI_TOAST, DOMAIN_UI);
        m.put(METHOD_UI_NOTIFY_POST, DOMAIN_UI);
        m.put(METHOD_UI_NOTIFY_REMOVE, DOMAIN_UI);
        m.put(METHOD_UI_NOTIFY_LIST, DOMAIN_UI);
        m.put(METHOD_UI_DIALOG, DOMAIN_UI);
        m.put(METHOD_UI_SHARE, DOMAIN_UI);
        m.put(METHOD_UI_CLIPBOARD_GET, DOMAIN_UI);
        m.put(METHOD_UI_CLIPBOARD_SET, DOMAIN_UI);
        m.put(METHOD_UI_BIOMETRIC, DOMAIN_UI);

        m.put(METHOD_LOCATION_GET, DOMAIN_LOCATION);
        m.put(METHOD_LOCATION_WATCH, DOMAIN_LOCATION);
        m.put(METHOD_NETWORK_INFO, DOMAIN_LOCATION);
        m.put(METHOD_WIFI_INFO, DOMAIN_LOCATION);
        m.put(METHOD_WIFI_SCAN, DOMAIN_LOCATION);

        m.put(METHOD_CAMERA_INFO, DOMAIN_CAMERA);
        m.put(METHOD_CAMERA_PHOTO, DOMAIN_CAMERA);

        m.put(METHOD_BT_STATUS, DOMAIN_NEARBY);
        m.put(METHOD_BT_SCAN, DOMAIN_NEARBY);
        m.put(METHOD_NFC_STATUS, DOMAIN_NEARBY);
        m.put(METHOD_IR_FREQUENCIES, DOMAIN_NEARBY);
        m.put(METHOD_IR_TRANSMIT, DOMAIN_NEARBY);
        METHOD_DOMAINS = Collections.unmodifiableMap(m);
    }

    public static final List<String> ALL_V1_METHODS = Collections.unmodifiableList(
        new ArrayList<>(METHOD_DOMAINS.keySet()));

    private static final int ELFCLASS64 = 2;
    private static final int ELFDATA2LSB = 1;
    private static final int ET_EXEC = 2;
    private static final int ET_DYN = 3;
    private static final int EM_AARCH64 = 183;
    private static final int PT_LOAD = 1;
    private static final int PT_DYNAMIC = 2;
    private static final int PT_INTERP = 3;
    private static final long DT_NULL = 0L;
    private static final long DT_NEEDED = 1L;
    private static final int ELF64_EHDR_SIZE = 64;
    private static final int ELF64_PHDR_SIZE = 56;
    private static final int ELF64_DYN_SIZE = 16;

    private ApiBridgeLogic() {}

    /* ======================== DOMAIN & POLICY HELPERS ======================== */

    public static boolean isValidDomain(int domain) {
        return domain >= 0 && domain < DOMAIN_COUNT;
    }

    public static boolean isValidPolicy(int policy) {
        return policy == POLICY_OFF || policy == POLICY_ASK || policy == POLICY_ALLOW;
    }

    public static int defaultPolicyForDomain(int domain) {
        switch (domain) {
            case DOMAIN_DEVICE:
                return POLICY_ALLOW;
            case DOMAIN_UI:
                return POLICY_ASK;
            case DOMAIN_LOCATION:
            case DOMAIN_CAMERA:
            case DOMAIN_NEARBY:
                return POLICY_OFF;
            default:
                return POLICY_OFF;
        }
    }

    public static int defaultDomainPoliciesPacked() {
        int packed = 0;
        for (int d = 0; d < DOMAIN_COUNT; d++) {
            packed = withDomainPolicy(packed, d, defaultPolicyForDomain(d));
        }
        return packed;
    }

    public static int withDomainPolicy(int packed, int domain, int policy) {
        if (!isValidDomain(domain)) return packed;
        int clamped = isValidPolicy(policy) ? policy : POLICY_OFF;
        int shift = domain * 2;
        return (packed & ~(0x3 << shift)) | ((clamped & 0x3) << shift);
    }

    public static int unpackDomainPolicy(int packed, int domain) {
        if (!isValidDomain(domain)) return POLICY_OFF;
        int raw = (packed >>> (domain * 2)) & 0x3;
        return isValidPolicy(raw) ? raw : POLICY_OFF;
    }

    public static String domainName(int domain) {
        switch (domain) {
            case DOMAIN_DEVICE: return "device";
            case DOMAIN_UI: return "ui";
            case DOMAIN_LOCATION: return "location";
            case DOMAIN_CAMERA: return "camera";
            case DOMAIN_NEARBY: return "nearby";
            default: return "unknown";
        }
    }

    public static int parseDomainName(String name) {
        if (name == null) return -1;
        switch (name.trim().toLowerCase(Locale.ROOT)) {
            case "device": return DOMAIN_DEVICE;
            case "ui": return DOMAIN_UI;
            case "location": return DOMAIN_LOCATION;
            case "camera": return DOMAIN_CAMERA;
            case "nearby": return DOMAIN_NEARBY;
            default: return -1;
        }
    }

    public static String policyName(int policy) {
        switch (policy) {
            case POLICY_OFF: return "off";
            case POLICY_ASK: return "ask";
            case POLICY_ALLOW: return "allow";
            default: return "off";
        }
    }

    public static boolean isPrivacySensitiveDomain(int domain) {
        return domain == DOMAIN_UI
            || domain == DOMAIN_LOCATION
            || domain == DOMAIN_CAMERA
            || domain == DOMAIN_NEARBY;
    }

    public static int packStatusFlags(boolean serviceReady, boolean globalEnabled, boolean fgsActive, int activeCalls) {
        int f = 0;
        if (serviceReady) f |= STATUS_SERVICE_READY;
        if (globalEnabled) f |= STATUS_GLOBAL_ENABLED;
        if (fgsActive) f |= STATUS_FGS_ACTIVE;
        int clampedCalls = Math.max(0, Math.min(63, activeCalls));
        f |= (clampedCalls << STATUS_ACTIVE_CALLS_SHIFT) & STATUS_ACTIVE_CALLS_MASK;
        return f;
    }

    public static int unpackActiveCalls(int statusFlags) {
        return (statusFlags & STATUS_ACTIVE_CALLS_MASK) >>> STATUS_ACTIVE_CALLS_SHIFT;
    }

    /* ======================== METHOD & ERROR HELPERS ======================== */

    public static boolean isValidMethodName(String method) {
        if (method == null || method.isEmpty() || method.length() > MAX_METHOD_LEN) return false;
        char prev = 0;
        for (int i = 0; i < method.length(); i++) {
            char c = method.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z')
                || (c >= '0' && c <= '9')
                || c == '.'
                || c == '_'
                || c == '-';
            if (!ok) return false;
            if (c == '.' && (i == 0 || i == method.length() - 1 || prev == '.')) return false;
            prev = c;
        }
        return true;
    }

    /**
     * Returns the domain ID for a known v1 method, or {@code -1} if unknown or system meta method.
     */
    public static int domainForMethod(String method) {
        if (method == null) return -1;
        Integer d = METHOD_DOMAINS.get(method);
        return d != null ? d.intValue() : -1;
    }

    public static boolean isSystemMethod(String method) {
        return METHOD_SYSTEM_STATUS.equals(method) || METHOD_SYSTEM_CAPS.equals(method);
    }

    public static boolean isValidActionToken(String token) {
        if (token == null || token.length() != ACTION_TOKEN_HEX_LEN) return false;
        for (int i = 0; i < token.length(); i++) {
            char c = token.charAt(i);
            boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f');
            if (!hex) return false;
        }
        return true;
    }

    /**
     * Evaluates companion-side policy gate for an incoming call.
     * Returns {@link #RESULT_OK} if allowed to proceed directly,
     * {@link #POLICY_ASK} (wait — returns a dedicated {@code PolicyDecision} enum).
     */
    public enum PolicyDecision {
        ALLOW,
        ASK_USER,
        DENY_DISABLED,
        DENY_POLICY,
        DENY_PRIVACY_LOCKED,
        DENY_UNKNOWN_METHOD
    }

    public static PolicyDecision evaluateCallPolicy(
            boolean globalEnabled,
            int domainPolicyPacked,
            String method,
            int invokeFlags) {
        if (!globalEnabled) {
            return PolicyDecision.DENY_DISABLED;
        }
        if (isSystemMethod(method)) {
            return PolicyDecision.ALLOW;
        }
        int domain = domainForMethod(method);
        if (domain < 0) {
            return PolicyDecision.DENY_UNKNOWN_METHOD;
        }
        if ((invokeFlags & INVOKE_FLAG_PRIVACY_LOCKED) != 0 && isPrivacySensitiveDomain(domain)) {
            return PolicyDecision.DENY_PRIVACY_LOCKED;
        }
        int pol = unpackDomainPolicy(domainPolicyPacked, domain);
        if (pol == POLICY_OFF) {
            return PolicyDecision.DENY_POLICY;
        }
        if (pol == POLICY_ASK) {
            return PolicyDecision.ASK_USER;
        }
        return PolicyDecision.ALLOW;
    }

    /** Maps a protocol result code to a Linux negative errno value (0 on success). */
    public static int resultCodeToErrno(int code) {
        switch (code) {
            case RESULT_OK: return 0;
            case ERR_DISABLED:
            case ERR_POLICY_DENIED:
            case ERR_PRIVACY_LOCKED:
            case ERR_SECURITY:
            case ERR_USER_DENIED:
                return -13; /* -EACCES */
            case ERR_NO_PERMISSION:
            case ERR_BACKGROUND_RESTRICTED:
                return -1;  /* -EPERM */
            case ERR_INVALID_ARGS:
                return -22; /* -EINVAL */
            case ERR_UNKNOWN_METHOD:
                return -38; /* -ENOSYS */
            case ERR_UNSUPPORTED:
                return -19; /* -ENODEV */
            case ERR_BUSY:
                return -16; /* -EBUSY */
            case ERR_TIMEOUT:
                return -110; /* -ETIMEDOUT */
            case ERR_CANCELLED:
                return -125; /* -ECANCELED */
            case ERR_TOO_MANY_CALLS:
                return -11; /* -EAGAIN */
            case ERR_INTERNAL:
            default:
                return -5;  /* -EIO */
        }
    }

    public static String resultCodeName(int code) {
        switch (code) {
            case RESULT_OK: return "ok";
            case ERR_DISABLED: return "disabled";
            case ERR_POLICY_DENIED: return "policy_denied";
            case ERR_NO_PERMISSION: return "no_permission";
            case ERR_PRIVACY_LOCKED: return "privacy_locked";
            case ERR_INVALID_ARGS: return "invalid_args";
            case ERR_UNKNOWN_METHOD: return "unknown_method";
            case ERR_UNSUPPORTED: return "unsupported";
            case ERR_BUSY: return "busy";
            case ERR_TIMEOUT: return "timeout";
            case ERR_CANCELLED: return "cancelled";
            case ERR_SECURITY: return "security_error";
            case ERR_TOO_MANY_CALLS: return "too_many_calls";
            case ERR_BACKGROUND_RESTRICTED: return "background_restricted";
            case ERR_INTERNAL: return "internal_error";
            case ERR_USER_DENIED: return "user_denied";
            default: return "error_" + code;
        }
    }

    public static String sanitizeSingleLine(String s, int maxLen) {
        if (s == null || s.isEmpty() || maxLen <= 0) return "";
        StringBuilder sb = new StringBuilder(Math.min(s.length(), maxLen));
        for (int i = 0; i < s.length() && sb.length() < maxLen; i++) {
            char c = s.charAt(i);
            if (c < 0x20 || c == 0x7F) {
                sb.append(' ');
            } else {
                sb.append(c);
            }
        }
        return sb.toString().trim();
    }

    /* ======================== STATIC ARM64 ELF64 VALIDATOR ======================== */

    public static boolean validateStaticArm64Elf(byte[] data) {
        return validateStaticArm64ElfReason(data) == null;
    }

    public static String validateStaticArm64ElfReason(byte[] data) {
        if (data == null) return "ELF buffer is null";
        int len = data.length;
        if (len < ELF64_EHDR_SIZE) return "ELF truncated (" + len + " < " + ELF64_EHDR_SIZE + " bytes)";
        if (len > MAX_ASSET_BYTES) return "ELF exceeds max size (" + len + " > " + MAX_ASSET_BYTES + " bytes)";
        if (data[0] != 0x7f || data[1] != 'E' || data[2] != 'L' || data[3] != 'F') return "Invalid ELF magic";
        int eiClass = data[4] & 0xFF;
        if (eiClass != ELFCLASS64) return "Expected ELFCLASS64 (" + ELFCLASS64 + "), got " + eiClass;
        int eiData = data[5] & 0xFF;
        if (eiData != ELFDATA2LSB) return "Expected ELFDATA2LSB (" + ELFDATA2LSB + "), got " + eiData;

        ByteBuffer buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        int eType = buf.getShort(16) & 0xFFFF;
        if (eType != ET_DYN && eType != ET_EXEC) return "Expected ET_DYN/ET_EXEC, got e_type=" + eType;
        int eMachine = buf.getShort(18) & 0xFFFF;
        if (eMachine != EM_AARCH64) return "Expected EM_AARCH64 (" + EM_AARCH64 + "), got e_machine=" + eMachine;

        long ePhoff = buf.getLong(32);
        int ePhentsize = buf.getShort(54) & 0xFFFF;
        int ePhnum = buf.getShort(56) & 0xFFFF;
        if (ePhnum <= 0 || ePhnum == 0xFFFF) return "Invalid program header count: " + ePhnum;
        if (ePhentsize < ELF64_PHDR_SIZE) return "Invalid program header entry size: " + ePhentsize;
        if (ePhoff < ELF64_EHDR_SIZE || ePhoff > len) return "Program header table offset out of bounds: " + ePhoff;
        long phTableBytes = (long) ePhnum * (long) ePhentsize;
        if (phTableBytes <= 0L || phTableBytes > (long) len - ePhoff) return "Program header table extends past EOF";

        int ptLoadCount = 0;
        for (int i = 0; i < ePhnum; i++) {
            int phOff = (int) (ePhoff + (long) i * (long) ePhentsize);
            int pType = buf.getInt(phOff);
            long pOffset = buf.getLong(phOff + 8);
            long pFilesz = buf.getLong(phOff + 32);
            long pMemsz = buf.getLong(phOff + 40);
            if (pType == PT_INTERP) return "Forbidden PT_INTERP segment in static binary";
            if (pType == PT_LOAD) {
                if (pOffset < 0L || pFilesz < 0L || pOffset > len || pFilesz > (long) len - pOffset) {
                    return "PT_LOAD[" + i + "] extends past EOF";
                }
                if (Long.compareUnsigned(pMemsz, pFilesz) < 0) {
                    return "PT_LOAD[" + i + "] has p_memsz < p_filesz";
                }
                ptLoadCount++;
            } else if (pType == PT_DYNAMIC) {
                if (pOffset < 0L || pFilesz < 0L || pOffset > len || pFilesz > (long) len - pOffset) {
                    return "PT_DYNAMIC extends past EOF";
                }
                long dynCount = pFilesz / ELF64_DYN_SIZE;
                for (long d = 0L; d < dynCount; d++) {
                    int dOff = (int) (pOffset + d * ELF64_DYN_SIZE);
                    long dTag = buf.getLong(dOff);
                    if (dTag == DT_NULL) break;
                    if (dTag == DT_NEEDED) return "Forbidden DT_NEEDED entry in static binary";
                }
            }
        }
        if (ptLoadCount == 0) return "ELF contains no PT_LOAD segments";
        return null;
    }

    /* ======================== PURE-JVM BOUNDED JSON CODEC ======================== */

    public static String escapeJsonString(String s) {
        if (s == null) return "null";
        StringBuilder sb = new StringBuilder(s.length() + 2);
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\b': sb.append("\\b"); break;
                case '\f': sb.append("\\f"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format(Locale.US, "\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
            }
        }
        sb.append('"');
        return sb.toString();
    }

    public static String toJson(Object value) {
        StringBuilder sb = new StringBuilder(128);
        writeJsonValue(sb, value, 0);
        return sb.toString();
    }

    public static String buildErrorJson(int resultCode, String message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", Boolean.FALSE);
        m.put("code", Integer.valueOf(resultCode));
        m.put("error", resultCodeName(resultCode));
        if (message != null && !message.isEmpty()) {
            m.put("message", sanitizeSingleLine(message, 256));
        }
        return toJson(m);
    }

    @SuppressWarnings("unchecked")
    private static void writeJsonValue(StringBuilder sb, Object val, int depth) {
        if (depth > MAX_JSON_DEPTH) {
            throw new IllegalArgumentException("JSON nesting exceeds max depth " + MAX_JSON_DEPTH);
        }
        if (val == null) {
            sb.append("null");
        } else if (val instanceof String) {
            sb.append(escapeJsonString((String) val));
        } else if (val instanceof Boolean) {
            sb.append(((Boolean) val).booleanValue() ? "true" : "false");
        } else if (val instanceof Number) {
            double d = ((Number) val).doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d)) {
                sb.append("null");
            } else if (val instanceof Integer || val instanceof Long || val instanceof Short || val instanceof Byte) {
                sb.append(((Number) val).longValue());
            } else {
                sb.append(val.toString());
            }
        } else if (val instanceof Map<?, ?>) {
            sb.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> e : ((Map<?, ?>) val).entrySet()) {
                if (e.getKey() == null) continue;
                if (!first) sb.append(',');
                first = false;
                sb.append(escapeJsonString(String.valueOf(e.getKey())));
                sb.append(':');
                writeJsonValue(sb, e.getValue(), depth + 1);
            }
            sb.append('}');
        } else if (val instanceof List<?>) {
            sb.append('[');
            boolean first = true;
            for (Object item : (List<?>) val) {
                if (!first) sb.append(',');
                first = false;
                writeJsonValue(sb, item, depth + 1);
            }
            sb.append(']');
        } else {
            sb.append(escapeJsonString(String.valueOf(val)));
        }
    }

    /**
     * Parses a strict UTF-8 JSON object string into a {@link Map} (bounded depth &amp; size).
     * Returns an empty map for null/empty input; throws {@link IllegalArgumentException} on malformed JSON.
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> parseJsonObject(String json) {
        if (json == null || json.trim().isEmpty()) {
            return new LinkedHashMap<>();
        }
        if (json.length() > MAX_JSON_BYTES) {
            throw new IllegalArgumentException("JSON exceeds max length");
        }
        JsonParser p = new JsonParser(json);
        Object root = p.parseValue(0);
        p.skipWs();
        if (!p.eof()) {
            throw new IllegalArgumentException("Trailing characters after JSON root");
        }
        if (!(root instanceof Map<?, ?>)) {
            throw new IllegalArgumentException("Expected JSON object at root");
        }
        return (Map<String, Object>) root;
    }

    public static String getJsonString(Map<String, Object> obj, String key, String fallback) {
        if (obj == null || key == null) return fallback;
        Object v = obj.get(key);
        return (v instanceof String) ? (String) v : fallback;
    }

    public static int getJsonInt(Map<String, Object> obj, String key, int fallback) {
        if (obj == null || key == null) return fallback;
        Object v = obj.get(key);
        if (v instanceof Number) return ((Number) v).intValue();
        return fallback;
    }

    public static long getJsonLong(Map<String, Object> obj, String key, long fallback) {
        if (obj == null || key == null) return fallback;
        Object v = obj.get(key);
        if (v instanceof Number) return ((Number) v).longValue();
        return fallback;
    }

    public static double getJsonDouble(Map<String, Object> obj, String key, double fallback) {
        if (obj == null || key == null) return fallback;
        Object v = obj.get(key);
        if (v instanceof Number) return ((Number) v).doubleValue();
        return fallback;
    }

    public static boolean getJsonBoolean(Map<String, Object> obj, String key, boolean fallback) {
        if (obj == null || key == null) return fallback;
        Object v = obj.get(key);
        if (v instanceof Boolean) return ((Boolean) v).booleanValue();
        return fallback;
    }

    public static List<String> getJsonStringList(Map<String, Object> obj, String key) {
        if (obj == null || key == null) return Collections.emptyList();
        Object v = obj.get(key);
        if (!(v instanceof List<?>)) return Collections.emptyList();
        List<?> raw = (List<?>) v;
        List<String> out = new ArrayList<>(raw.size());
        for (Object item : raw) {
            if (item instanceof String) out.add((String) item);
        }
        return out;
    }

    private static final class JsonParser {
        private final String s;
        private final int n;
        private int pos = 0;

        JsonParser(String s) {
            this.s = s;
            this.n = s.length();
        }

        boolean eof() {
            return pos >= n;
        }

        void skipWs() {
            while (pos < n) {
                char c = s.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\r' || c == '\n') pos++;
                else break;
            }
        }

        Object parseValue(int depth) {
            if (depth > MAX_JSON_DEPTH) {
                throw new IllegalArgumentException("JSON exceeds max depth");
            }
            skipWs();
            if (eof()) throw new IllegalArgumentException("Unexpected EOF in JSON");
            char c = s.charAt(pos);
            if (c == '{') return parseObject(depth + 1);
            if (c == '[') return parseArray(depth + 1);
            if (c == '"') return parseString();
            if (c == 't') return parseLiteral("true", Boolean.TRUE);
            if (c == 'f') return parseLiteral("false", Boolean.FALSE);
            if (c == 'n') return parseLiteral("null", null);
            if (c == '-' || (c >= '0' && c <= '9')) return parseNumber();
            throw new IllegalArgumentException("Unexpected char '" + c + "' at " + pos);
        }

        private Map<String, Object> parseObject(int depth) {
            pos++; /* '{' */
            Map<String, Object> map = new LinkedHashMap<>();
            skipWs();
            if (!eof() && s.charAt(pos) == '}') {
                pos++;
                return map;
            }
            while (true) {
                skipWs();
                if (eof() || s.charAt(pos) != '"') {
                    throw new IllegalArgumentException("Expected object key at " + pos);
                }
                String key = parseString();
                skipWs();
                if (eof() || s.charAt(pos) != ':') {
                    throw new IllegalArgumentException("Expected ':' at " + pos);
                }
                pos++;
                Object val = parseValue(depth);
                map.put(key, val);
                skipWs();
                if (eof()) throw new IllegalArgumentException("Unterminated JSON object");
                char next = s.charAt(pos++);
                if (next == '}') return map;
                if (next != ',') throw new IllegalArgumentException("Expected ',' or '}' at " + (pos - 1));
            }
        }

        private List<Object> parseArray(int depth) {
            pos++; /* '[' */
            List<Object> list = new ArrayList<>();
            skipWs();
            if (!eof() && s.charAt(pos) == ']') {
                pos++;
                return list;
            }
            while (true) {
                list.add(parseValue(depth));
                skipWs();
                if (eof()) throw new IllegalArgumentException("Unterminated JSON array");
                char next = s.charAt(pos++);
                if (next == ']') return list;
                if (next != ',') throw new IllegalArgumentException("Expected ',' or ']' at " + (pos - 1));
            }
        }

        private String parseString() {
            pos++; /* '"' */
            StringBuilder sb = new StringBuilder();
            while (pos < n) {
                char c = s.charAt(pos++);
                if (c == '"') return sb.toString();
                if (c < 0x20) throw new IllegalArgumentException("Unescaped control char in JSON string");
                if (c == '\\') {
                    if (pos >= n) throw new IllegalArgumentException("Unterminated escape");
                    char esc = s.charAt(pos++);
                    switch (esc) {
                        case '"': sb.append('"'); break;
                        case '\\': sb.append('\\'); break;
                        case '/': sb.append('/'); break;
                        case 'b': sb.append('\b'); break;
                        case 'f': sb.append('\f'); break;
                        case 'n': sb.append('\n'); break;
                        case 'r': sb.append('\r'); break;
                        case 't': sb.append('\t'); break;
                        case 'u':
                            if (pos + 4 > n) throw new IllegalArgumentException("Truncated \\u escape");
                            int code = 0;
                            for (int i = 0; i < 4; i++) {
                                int d = Character.digit(s.charAt(pos++), 16);
                                if (d < 0) throw new IllegalArgumentException("Invalid hex in \\u escape");
                                code = (code << 4) | d;
                            }
                            sb.append((char) code);
                            break;
                        default:
                            throw new IllegalArgumentException("Invalid escape \\" + esc);
                    }
                } else {
                    sb.append(c);
                }
            }
            throw new IllegalArgumentException("Unterminated JSON string");
        }

        private Object parseLiteral(String lit, Object val) {
            if (pos + lit.length() > n || !s.startsWith(lit, pos)) {
                throw new IllegalArgumentException("Invalid literal at " + pos);
            }
            pos += lit.length();
            return val;
        }

        private Number parseNumber() {
            int start = pos;
            if (s.charAt(pos) == '-') pos++;
            if (pos >= n) throw new IllegalArgumentException("Invalid number");
            if (s.charAt(pos) == '0') {
                pos++;
            } else if (s.charAt(pos) >= '1' && s.charAt(pos) <= '9') {
                while (pos < n && s.charAt(pos) >= '0' && s.charAt(pos) <= '9') pos++;
            } else {
                throw new IllegalArgumentException("Invalid number digit at " + pos);
            }
            boolean isFloat = false;
            if (pos < n && s.charAt(pos) == '.') {
                isFloat = true;
                pos++;
                int fracStart = pos;
                while (pos < n && s.charAt(pos) >= '0' && s.charAt(pos) <= '9') pos++;
                if (pos == fracStart) throw new IllegalArgumentException("Empty fraction in number");
            }
            if (pos < n && (s.charAt(pos) == 'e' || s.charAt(pos) == 'E')) {
                isFloat = true;
                pos++;
                if (pos < n && (s.charAt(pos) == '+' || s.charAt(pos) == '-')) pos++;
                int expStart = pos;
                while (pos < n && s.charAt(pos) >= '0' && s.charAt(pos) <= '9') pos++;
                if (pos == expStart) throw new IllegalArgumentException("Empty exponent in number");
            }
            String numStr = s.substring(start, pos);
            if (!isFloat) {
                try {
                    return Long.valueOf(Long.parseLong(numStr));
                } catch (NumberFormatException ignored) {
                    /* fall through to double */
                }
            }
            double d = Double.parseDouble(numStr);
            if (Double.isNaN(d) || Double.isInfinite(d)) {
                throw new IllegalArgumentException("Non-finite number");
            }
            return Double.valueOf(d);
        }
    }
}
