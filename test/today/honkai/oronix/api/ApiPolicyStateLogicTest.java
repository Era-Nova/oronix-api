package today.honkai.oronix.api;

import java.util.List;
import java.util.Map;

/**
 * Standalone pure-JVM unit tests for {@link ApiPolicyStateLogic} (zero Android, zero JUnit).
 */
public final class ApiPolicyStateLogicTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("FAIL: " + msg);
        }
        passed++;
    }

    private static void checkThrows(Runnable r, String msg) {
        try {
            r.run();
        } catch (IllegalArgumentException expected) {
            passed++;
            return;
        }
        throw new AssertionError("FAIL (expected IllegalArgumentException): " + msg);
    }

    public static void main(String[] args) {
        /* 1. Policy normalization & PolicyDecision -> error code mapping */
        int dirty = ApiBridgeLogic.defaultDomainPoliciesPacked()
            | (3 << (ApiBridgeLogic.DOMAIN_CAMERA * 2))
            | (0xFFFF << 16);
        int norm = ApiPolicyStateLogic.normalizeDomainPolicyPacked(dirty);
        check((norm >>> (ApiBridgeLogic.DOMAIN_COUNT * 2)) == 0, "upper bits cleared");
        check(ApiBridgeLogic.unpackDomainPolicy(norm, ApiBridgeLogic.DOMAIN_CAMERA) == ApiBridgeLogic.POLICY_OFF,
            "corrupt camera value 3 normalized to OFF");
        check(ApiBridgeLogic.unpackDomainPolicy(norm, ApiBridgeLogic.DOMAIN_DEVICE) == ApiBridgeLogic.POLICY_ALLOW,
            "device ALLOW preserved");
        check(ApiBridgeLogic.unpackDomainPolicy(norm, ApiBridgeLogic.DOMAIN_UI) == ApiBridgeLogic.POLICY_ASK,
            "ui ASK preserved");

        check(ApiPolicyStateLogic.policyDecisionToErrorCode(ApiBridgeLogic.PolicyDecision.ALLOW)
            == ApiBridgeLogic.RESULT_OK, "ALLOW -> OK");
        check(ApiPolicyStateLogic.policyDecisionToErrorCode(ApiBridgeLogic.PolicyDecision.ASK_USER)
            == ApiBridgeLogic.RESULT_OK, "ASK_USER -> OK");
        check(ApiPolicyStateLogic.policyDecisionToErrorCode(ApiBridgeLogic.PolicyDecision.DENY_DISABLED)
            == ApiBridgeLogic.ERR_DISABLED, "DENY_DISABLED -> ERR_DISABLED");
        check(ApiPolicyStateLogic.policyDecisionToErrorCode(ApiBridgeLogic.PolicyDecision.DENY_POLICY)
            == ApiBridgeLogic.ERR_POLICY_DENIED, "DENY_POLICY -> ERR_POLICY_DENIED");
        check(ApiPolicyStateLogic.policyDecisionToErrorCode(ApiBridgeLogic.PolicyDecision.DENY_PRIVACY_LOCKED)
            == ApiBridgeLogic.ERR_PRIVACY_LOCKED, "DENY_PRIVACY_LOCKED -> ERR_PRIVACY_LOCKED");
        check(ApiPolicyStateLogic.policyDecisionToErrorCode(ApiBridgeLogic.PolicyDecision.DENY_UNKNOWN_METHOD)
            == ApiBridgeLogic.ERR_UNKNOWN_METHOD, "DENY_UNKNOWN_METHOD -> ERR_UNKNOWN_METHOD");

        /* 2. Action & share token formatting + TTL */
        byte[] raw16 = new byte[16];
        for (int i = 0; i < 16; i++) {
            raw16[i] = (byte) ((i << 4) | (15 - i));
        }
        String tok = ApiPolicyStateLogic.formatHexToken(raw16);
        check(tok.length() == 32, "128-bit token has 32 hex chars");
        check(ApiBridgeLogic.isValidActionToken(tok), "formatted token passes isValidActionToken");
        check(ApiPolicyStateLogic.isValidShareToken(tok), "formatted token passes isValidShareToken");
        check("0f1e2d3c4b5a69788796a5b4c3d2e1f0".equals(tok), "exact lowercase hex encoding");
        checkThrows(() -> ApiPolicyStateLogic.formatHexToken(new byte[15]), "reject 15-byte token");
        checkThrows(() -> ApiPolicyStateLogic.formatHexToken(null), "reject null token");

        check(!ApiPolicyStateLogic.isTokenExpired(1000L, 1000L, 30_000L), "fresh token not expired");
        check(!ApiPolicyStateLogic.isTokenExpired(1000L, 31_000L, 30_000L), "exact TTL boundary still valid");
        check(ApiPolicyStateLogic.isTokenExpired(1000L, 31_001L, 30_000L), "past TTL expired");
        check(ApiPolicyStateLogic.isTokenExpired(5000L, 4000L, 30_000L), "negative clock skew fails closed");

        /* 3. Share filename & MIME sanitization */
        check("report.pdf".equals(ApiPolicyStateLogic.sanitizeShareFilename("/etc/passwd/../../report.pdf", "x.bin")),
            "strips directory path");
        check("x.bin".equals(ApiPolicyStateLogic.sanitizeShareFilename("../..", "x.bin")),
            "traversal dots fall back");
        check("hello_world.txt".equals(ApiPolicyStateLogic.sanitizeShareFilename("hello:world.txt", "x.bin")),
            "replaces unsafe chars");
        check("text/plain".equals(ApiPolicyStateLogic.normalizeMimeType("TEXT/PLAIN; charset=utf-8", "application/octet-stream")),
            "strips MIME params and lowercases");
        check("application/octet-stream".equals(ApiPolicyStateLogic.normalizeMimeType("invalid mime", "application/octet-stream")),
            "invalid MIME falls back");

        /* 4. FGS effective mask across API 29-35 */
        check(ApiPolicyStateLogic.computeEffectiveFgsMask(0, true, true, 35) == 0, "zero request -> 0");
        check(ApiPolicyStateLogic.computeEffectiveFgsMask(ApiPolicyStateLogic.FGS_MASK_LOCATION, false, false, 35)
            == ApiPolicyStateLogic.FGS_MASK_SPECIAL_USE, "API 35 location without perm falls back to SPECIAL_USE");
        check(ApiPolicyStateLogic.computeEffectiveFgsMask(ApiPolicyStateLogic.FGS_MASK_LOCATION, true, false, 35)
            == ApiPolicyStateLogic.FGS_MASK_LOCATION, "API 35 location with perm keeps LOCATION");
        check(ApiPolicyStateLogic.computeEffectiveFgsMask(
                ApiPolicyStateLogic.FGS_MASK_CAMERA | ApiPolicyStateLogic.FGS_MASK_LOCATION, true, true, 29)
            == ApiPolicyStateLogic.FGS_MASK_LOCATION, "API 29 drops CAMERA (added in API 30)");
        check(ApiPolicyStateLogic.computeEffectiveFgsMask(ApiPolicyStateLogic.FGS_MASK_CAMERA, true, true, 30)
            == ApiPolicyStateLogic.FGS_MASK_CAMERA, "API 30 allows CAMERA");

        /* 5. Parameter clamping & normalizers */
        check(ApiPolicyStateLogic.clampVibrateDurationMs(-5) == 1L, "vibrate min clamped");
        check(ApiPolicyStateLogic.clampVibrateDurationMs(99999) == 10_000L, "vibrate max clamped");
        check(ApiPolicyStateLogic.clampBrightness(-10) == 0, "brightness min clamped");
        check(ApiPolicyStateLogic.clampBrightness(300) == 255, "brightness max clamped");
        check(Math.abs(ApiPolicyStateLogic.clampTtsRate(Float.NaN) - 1.0f) < 1e-6f, "NaN rate -> 1.0");
        check(Math.abs(ApiPolicyStateLogic.clampTtsPitch(9.0f) - 4.0f) < 1e-6f, "max pitch -> 4.0");
        check("music".equals(ApiPolicyStateLogic.normalizeVolumeStreamName("MEDIA")), "media -> music");
        check("call".equals(ApiPolicyStateLogic.normalizeVolumeStreamName("voice_call")), "voice_call -> call");
        check(ApiPolicyStateLogic.normalizeVolumeStreamName("bogus") == null, "bogus stream -> null");
        check("high".equals(ApiPolicyStateLogic.normalizeNotifyPriority("MAX")), "max -> high");

        int nid1 = ApiPolicyStateLogic.deriveUserNotificationId("alert-1");
        int nid2 = ApiPolicyStateLogic.deriveUserNotificationId("alert-1");
        check(nid1 == nid2 && nid1 >= 10_000 && nid1 < 1_000_000, "deterministic user notification ID in safe range");

        /* 6. Bounded AuditRingBuffer */
        ApiPolicyStateLogic.AuditRingBuffer ring = new ApiPolicyStateLogic.AuditRingBuffer(ApiBridgeLogic.MAX_AUDIT_ENTRIES);
        check(ring.capacity() == 64 && ring.size() == 0, "empty 64-slot ring");
        for (int i = 1; i <= 70; i++) {
            ring.record(1000L + i, "device.battery", ApiBridgeLogic.DOMAIN_DEVICE, ApiBridgeLogic.RESULT_OK, i, "ok\nline");
        }
        check(ring.size() == 64, "ring capped at 64");
        List<ApiPolicyStateLogic.AuditEntry> snap = ring.snapshotNewestFirst();
        check(snap.size() == 64, "snapshot has 64 items");
        check(snap.get(0).sequence == 70L, "newest first is seq 70");
        check(snap.get(63).sequence == 7L, "oldest retained is seq 7");
        check("ok line".equals(snap.get(0).detail), "detail sanitized single-line");
        Map<String, Object> m = snap.get(0).toMap();
        check("device".equals(m.get("domain")) && "ok".equals(m.get("result")), "AuditEntry.toMap works");
        ring.clear();
        check(ring.size() == 0 && ring.snapshotNewestFirst().isEmpty(), "clear empties ring");

        System.out.println("ApiPolicyStateLogicTest PASSED (" + passed + " assertions)");
    }
}
