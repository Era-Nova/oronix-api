package today.honkai.oronix.api;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Pure-JVM state, policy normalization, bounded audit ring buffer, token/share validation,
 * FGS bitmask computation, and parameter clamping helpers for {@code today.honkai.oronix.api}.
 *
 * Strictly zero Android SDK and zero JUnit dependencies.
 */
public final class ApiPolicyStateLogic {
    public static final int FGS_MASK_SPECIAL_USE = 1 << 0;
    public static final int FGS_MASK_LOCATION = 1 << 1;
    public static final int FGS_MASK_CAMERA = 1 << 2;

    public static final long MAX_SHARE_FILE_BYTES = 64L * 1024L * 1024L;
    public static final long SHARE_FILE_TTL_MS = 30L * 60L * 1000L;
    public static final int MAX_AUDIT_DETAIL_LEN = 128;
    public static final int MAX_SHARE_NAME_LEN = 96;

    public static final long MIN_VIBRATE_MS = 1L;
    public static final long MAX_VIBRATE_MS = 10_000L;
    public static final int MIN_BRIGHTNESS = 0;
    public static final int MAX_BRIGHTNESS = 255;
    public static final float MIN_TTS_RATE = 0.1f;
    public static final float MAX_TTS_RATE = 4.0f;
    public static final float MIN_TTS_PITCH = 0.1f;
    public static final float MAX_TTS_PITCH = 4.0f;

    private static final char[] HEX_LOWER = "0123456789abcdef".toCharArray();

    private ApiPolicyStateLogic() {}

    /* ======================== POLICY HELPERS ======================== */

    /**
     * Normalizes a persisted 5-domain policy bitfield, clamping invalid 2-bit values
     * (such as {@code 3}) closed to {@link ApiBridgeLogic#POLICY_OFF} and clearing
     * unused upper bits.
     */
    public static int normalizeDomainPolicyPacked(int rawPacked) {
        int out = 0;
        for (int d = 0; d < ApiBridgeLogic.DOMAIN_COUNT; d++) {
            int p = ApiBridgeLogic.unpackDomainPolicy(rawPacked, d);
            out = ApiBridgeLogic.withDomainPolicy(out, d, p);
        }
        return out;
    }

    /**
     * Maps a {@link ApiBridgeLogic.PolicyDecision} to the canonical protocol error code
     * ({@link ApiBridgeLogic#RESULT_OK} for {@code ALLOW} or {@code ASK_USER}).
     */
    public static int policyDecisionToErrorCode(ApiBridgeLogic.PolicyDecision decision) {
        if (decision == null) {
            return ApiBridgeLogic.ERR_INTERNAL;
        }
        switch (decision) {
            case ALLOW:
            case ASK_USER:
                return ApiBridgeLogic.RESULT_OK;
            case DENY_DISABLED:
                return ApiBridgeLogic.ERR_DISABLED;
            case DENY_POLICY:
                return ApiBridgeLogic.ERR_POLICY_DENIED;
            case DENY_PRIVACY_LOCKED:
                return ApiBridgeLogic.ERR_PRIVACY_LOCKED;
            case DENY_UNKNOWN_METHOD:
                return ApiBridgeLogic.ERR_UNKNOWN_METHOD;
            default:
                return ApiBridgeLogic.ERR_INTERNAL;
        }
    }

    /* ======================== TOKEN & SHARE VALIDATION ======================== */

    /** Formats 16 random bytes as a 32-character lowercase hex token. */
    public static String formatHexToken(byte[] bytes16) {
        if (bytes16 == null || bytes16.length != 16) {
            throw new IllegalArgumentException("Expected 16 bytes for 128-bit token");
        }
        char[] out = new char[32];
        for (int i = 0; i < 16; i++) {
            int v = bytes16[i] & 0xFF;
            out[i * 2] = HEX_LOWER[v >>> 4];
            out[i * 2 + 1] = HEX_LOWER[v & 0x0F];
        }
        return new String(out);
    }

    public static boolean isTokenExpired(long createdAtMs, long nowMs, long ttlMs) {
        if (ttlMs <= 0L) return true;
        long elapsed = nowMs - createdAtMs;
        return elapsed < 0L || elapsed > ttlMs;
    }

    public static boolean isValidShareToken(String token) {
        return ApiBridgeLogic.isValidActionToken(token);
    }

    /**
     * Sanitizes a user-provided filename for {@code ApiShareProvider} display metadata,
     * stripping path separators, traversal sequences, and control characters.
     */
    public static String sanitizeShareFilename(String rawName, String fallback) {
        String fb = (fallback != null && !fallback.isEmpty()) ? fallback : "shared.bin";
        if (rawName == null || rawName.trim().isEmpty()) {
            return fb;
        }
        String trimmed = rawName.trim();
        int slash = Math.max(trimmed.lastIndexOf('/'), trimmed.lastIndexOf('\\'));
        if (slash >= 0) {
            trimmed = trimmed.substring(slash + 1);
        }
        StringBuilder sb = new StringBuilder(Math.min(trimmed.length(), MAX_SHARE_NAME_LEN));
        for (int i = 0; i < trimmed.length() && sb.length() < MAX_SHARE_NAME_LEN; i++) {
            char c = trimmed.charAt(i);
            if (c < 0x20 || c == 0x7F || c == '/' || c == '\\' || c == ':' || c == '*'
                    || c == '?' || c == '"' || c == '<' || c == '>' || c == '|') {
                sb.append('_');
            } else {
                sb.append(c);
            }
        }
        String cleaned = sb.toString().trim();
        while (cleaned.startsWith(".")) {
            cleaned = cleaned.substring(1).trim();
        }
        if (cleaned.isEmpty() || ".".equals(cleaned) || "..".equals(cleaned)) {
            return fb;
        }
        return cleaned;
    }

    public static String normalizeMimeType(String mime, String fallback) {
        String fb = (fallback != null && !fallback.isEmpty()) ? fallback : "application/octet-stream";
        if (mime == null) return fb;
        String s = mime.trim().toLowerCase(Locale.ROOT);
        int semi = s.indexOf(';');
        if (semi >= 0) {
            s = s.substring(0, semi).trim();
        }
        if (s.length() < 3 || s.length() > 127) return fb;
        int slash = s.indexOf('/');
        if (slash <= 0 || slash >= s.length() - 1 || s.indexOf('/', slash + 1) >= 0) {
            return fb;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z')
                || (c >= '0' && c <= '9')
                || c == '/' || c == '-' || c == '.' || c == '+' || c == '_' || c == '*';
            if (!ok) return fb;
        }
        return s;
    }

    /* ======================== FGS LEASE MASK LOGIC ======================== */

    /**
     * Computes effective FGS capability bitmask guarded by runtime permissions and API level.
     * On API 34+, guarantees at least {@link #FGS_MASK_SPECIAL_USE} whenever {@code requestedMask != 0}.
     */
    public static int computeEffectiveFgsMask(
            int requestedMask,
            boolean hasLocationPerm,
            boolean hasCameraPerm,
            int sdkInt) {
        if (requestedMask == 0) {
            return 0;
        }
        int out = 0;
        if ((requestedMask & FGS_MASK_LOCATION) != 0 && hasLocationPerm) {
            out |= FGS_MASK_LOCATION;
        }
        if ((requestedMask & FGS_MASK_CAMERA) != 0 && hasCameraPerm && sdkInt >= 30) {
            out |= FGS_MASK_CAMERA;
        }
        if ((requestedMask & FGS_MASK_SPECIAL_USE) != 0 && sdkInt >= 34) {
            out |= FGS_MASK_SPECIAL_USE;
        }
        if (out == 0 && sdkInt >= 34) {
            out = FGS_MASK_SPECIAL_USE;
        }
        return out;
    }

    /* ======================== PARAMETER CLAMPING ======================== */

    public static long clampVibrateDurationMs(long durationMs) {
        if (durationMs < MIN_VIBRATE_MS) return MIN_VIBRATE_MS;
        if (durationMs > MAX_VIBRATE_MS) return MAX_VIBRATE_MS;
        return durationMs;
    }

    public static int clampBrightness(int brightness) {
        if (brightness < MIN_BRIGHTNESS) return MIN_BRIGHTNESS;
        if (brightness > MAX_BRIGHTNESS) return MAX_BRIGHTNESS;
        return brightness;
    }

    public static float clampTtsRate(float rate) {
        if (Float.isNaN(rate) || Float.isInfinite(rate)) return 1.0f;
        if (rate < MIN_TTS_RATE) return MIN_TTS_RATE;
        if (rate > MAX_TTS_RATE) return MAX_TTS_RATE;
        return rate;
    }

    public static float clampTtsPitch(float pitch) {
        if (Float.isNaN(pitch) || Float.isInfinite(pitch)) return 1.0f;
        if (pitch < MIN_TTS_PITCH) return MIN_TTS_PITCH;
        if (pitch > MAX_TTS_PITCH) return MAX_TTS_PITCH;
        return pitch;
    }

    public static String normalizeVolumeStreamName(String raw) {
        if (raw == null) return null;
        String s = raw.trim().toLowerCase(Locale.ROOT);
        switch (s) {
            case "music":
            case "media":
                return "music";
            case "ring":
            case "ringtone":
                return "ring";
            case "notification":
            case "notify":
                return "notification";
            case "alarm":
                return "alarm";
            case "call":
            case "voice":
            case "voice_call":
                return "call";
            case "system":
                return "system";
            default:
                return null;
        }
    }

    public static String normalizeNotifyPriority(String raw) {
        if (raw == null) return "default";
        switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "min":
                return "min";
            case "low":
                return "low";
            case "high":
            case "max":
                return "high";
            case "default":
            default:
                return "default";
        }
    }

    /** Deterministic non-negative notification ID in {@code [10000, 999999]} for user notifications. */
    public static int deriveUserNotificationId(String idKey) {
        if (idKey == null || idKey.isEmpty()) {
            return 10_000;
        }
        int h = 0x811c9dc5;
        for (int i = 0; i < idKey.length(); i++) {
            h ^= idKey.charAt(i);
            h *= 0x01000193;
        }
        int positive = h & 0x7FFFFFFF;
        return 10_000 + (positive % 990_000);
    }

    /* ======================== BOUNDED AUDIT RING BUFFER ======================== */

    public static final class AuditEntry {
        public final long sequence;
        public final long timestampMs;
        public final String method;
        public final int domain;
        public final int resultCode;
        public final long durationMs;
        public final String detail;

        public AuditEntry(
                long sequence,
                long timestampMs,
                String method,
                int domain,
                int resultCode,
                long durationMs,
                String detail) {
            this.sequence = sequence;
            this.timestampMs = timestampMs;
            this.method = method != null ? ApiBridgeLogic.sanitizeSingleLine(method, ApiBridgeLogic.MAX_METHOD_LEN) : "";
            this.domain = domain;
            this.resultCode = resultCode;
            this.durationMs = Math.max(0L, durationMs);
            this.detail = detail != null ? ApiBridgeLogic.sanitizeSingleLine(detail, MAX_AUDIT_DETAIL_LEN) : "";
        }

        public String domainLabel() {
            return ApiBridgeLogic.isValidDomain(domain) ? ApiBridgeLogic.domainName(domain) : "system";
        }

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("seq", Long.valueOf(sequence));
            m.put("timestamp_ms", Long.valueOf(timestampMs));
            m.put("method", method);
            m.put("domain", domainLabel());
            m.put("result_code", Integer.valueOf(resultCode));
            m.put("result", ApiBridgeLogic.resultCodeName(resultCode));
            m.put("duration_ms", Long.valueOf(durationMs));
            if (!detail.isEmpty()) {
                m.put("detail", detail);
            }
            return m;
        }
    }

    /**
     * Fixed-capacity circular buffer of recent API calls. Not internally synchronized;
     * callers guard with their leaf lock.
     */
    public static final class AuditRingBuffer {
        private final AuditEntry[] slots;
        private int head = 0;
        private int count = 0;
        private long nextSeq = 1L;

        public AuditRingBuffer(int capacity) {
            int cap = Math.max(1, Math.min(ApiBridgeLogic.MAX_AUDIT_ENTRIES, capacity));
            this.slots = new AuditEntry[cap];
        }

        public int capacity() {
            return slots.length;
        }

        public int size() {
            return count;
        }

        public AuditEntry record(
                long timestampMs,
                String method,
                int domain,
                int resultCode,
                long durationMs,
                String detail) {
            AuditEntry entry = new AuditEntry(
                nextSeq++, timestampMs, method, domain, resultCode, durationMs, detail);
            slots[head] = entry;
            head = (head + 1) % slots.length;
            if (count < slots.length) {
                count++;
            }
            return entry;
        }

        public List<AuditEntry> snapshotNewestFirst() {
            if (count == 0) {
                return Collections.emptyList();
            }
            List<AuditEntry> out = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                int idx = (head - 1 - i + slots.length) % slots.length;
                if (slots[idx] != null) {
                    out.add(slots[idx]);
                }
            }
            return Collections.unmodifiableList(out);
        }

        public void clear() {
            for (int i = 0; i < slots.length; i++) {
                slots[i] = null;
            }
            head = 0;
            count = 0;
        }
    }
}
