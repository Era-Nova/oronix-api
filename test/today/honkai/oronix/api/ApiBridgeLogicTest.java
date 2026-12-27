package today.honkai.oronix.api;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Standalone pure-JVM unit tests for {@link ApiBridgeLogic} (zero android.*, zero JUnit).
 */
public final class ApiBridgeLogicTest {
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

    private static byte[] buildMinimalArm64Elf(boolean includeInterp, boolean includeNeeded) {
        int phnum = 1 + (includeInterp ? 1 : 0) + (includeNeeded ? 1 : 0);
        int phoff = 64;
        int dynOff = phoff + phnum * 56;
        int dynSize = includeNeeded ? 32 : 0;
        int total = Math.max(dynOff + dynSize, 256);
        byte[] elf = new byte[total];
        elf[0] = 0x7f;
        elf[1] = 'E';
        elf[2] = 'L';
        elf[3] = 'F';
        elf[4] = 2; /* ELFCLASS64 */
        elf[5] = 1; /* ELFDATA2LSB */
        elf[6] = 1;
        ByteBuffer b = ByteBuffer.wrap(elf).order(ByteOrder.LITTLE_ENDIAN);
        b.putShort(16, (short) 3);   /* ET_DYN */
        b.putShort(18, (short) 183); /* EM_AARCH64 */
        b.putLong(32, phoff);
        b.putShort(54, (short) 56);
        b.putShort(56, (short) phnum);

        int idx = 0;
        int off = phoff + idx * 56;
        b.putInt(off, 1); /* PT_LOAD */
        b.putLong(off + 8, 0);
        b.putLong(off + 32, total);
        b.putLong(off + 40, total);
        idx++;

        if (includeInterp) {
            off = phoff + idx * 56;
            b.putInt(off, 3); /* PT_INTERP */
            idx++;
        }
        if (includeNeeded) {
            off = phoff + idx * 56;
            b.putInt(off, 2); /* PT_DYNAMIC */
            b.putLong(off + 8, dynOff);
            b.putLong(off + 32, dynSize);
            b.putLong(off + 40, dynSize);
            b.putLong(dynOff, 1L); /* DT_NEEDED */
            b.putLong(dynOff + 8, 1L);
            b.putLong(dynOff + 16, 0L); /* DT_NULL */
        }
        return elf;
    }

    public static void main(String[] args) {
        /* 1. Default domain policy matrix & packing */
        int defPol = ApiBridgeLogic.defaultDomainPoliciesPacked();
        check(ApiBridgeLogic.unpackDomainPolicy(defPol, ApiBridgeLogic.DOMAIN_DEVICE) == ApiBridgeLogic.POLICY_ALLOW,
            "device defaults to ALLOW");
        check(ApiBridgeLogic.unpackDomainPolicy(defPol, ApiBridgeLogic.DOMAIN_UI) == ApiBridgeLogic.POLICY_ASK,
            "ui defaults to ASK");
        check(ApiBridgeLogic.unpackDomainPolicy(defPol, ApiBridgeLogic.DOMAIN_LOCATION) == ApiBridgeLogic.POLICY_OFF,
            "location defaults to OFF");
        check(ApiBridgeLogic.unpackDomainPolicy(defPol, ApiBridgeLogic.DOMAIN_CAMERA) == ApiBridgeLogic.POLICY_OFF,
            "camera defaults to OFF");
        check(ApiBridgeLogic.unpackDomainPolicy(defPol, ApiBridgeLogic.DOMAIN_NEARBY) == ApiBridgeLogic.POLICY_OFF,
            "nearby defaults to OFF");

        int customPol = ApiBridgeLogic.withDomainPolicy(defPol, ApiBridgeLogic.DOMAIN_CAMERA, ApiBridgeLogic.POLICY_ASK);
        customPol = ApiBridgeLogic.withDomainPolicy(customPol, ApiBridgeLogic.DOMAIN_LOCATION, ApiBridgeLogic.POLICY_ALLOW);
        check(ApiBridgeLogic.unpackDomainPolicy(customPol, ApiBridgeLogic.DOMAIN_CAMERA) == ApiBridgeLogic.POLICY_ASK,
            "updated camera policy");
        check(ApiBridgeLogic.unpackDomainPolicy(customPol, ApiBridgeLogic.DOMAIN_LOCATION) == ApiBridgeLogic.POLICY_ALLOW,
            "updated location policy");
        check(ApiBridgeLogic.unpackDomainPolicy(customPol, ApiBridgeLogic.DOMAIN_DEVICE) == ApiBridgeLogic.POLICY_ALLOW,
            "device policy preserved");

        /* Invalid 2-bit value 3 clamps safely to OFF */
        int corruptPol = defPol | (3 << (ApiBridgeLogic.DOMAIN_NEARBY * 2));
        check(ApiBridgeLogic.unpackDomainPolicy(corruptPol, ApiBridgeLogic.DOMAIN_NEARBY) == ApiBridgeLogic.POLICY_OFF,
            "corrupt 2-bit policy fails closed to OFF");

        /* 2. Policy decision engine & Privacy Mode */
        check(ApiBridgeLogic.evaluateCallPolicy(false, customPol, ApiBridgeLogic.METHOD_DEVICE_BATTERY, 0)
            == ApiBridgeLogic.PolicyDecision.DENY_DISABLED, "global disabled rejects calls");
        check(ApiBridgeLogic.evaluateCallPolicy(true, customPol, ApiBridgeLogic.METHOD_SYSTEM_STATUS,
            ApiBridgeLogic.INVOKE_FLAG_PRIVACY_LOCKED) == ApiBridgeLogic.PolicyDecision.ALLOW,
            "system.status allowed when global enabled");
        check(ApiBridgeLogic.evaluateCallPolicy(true, customPol, ApiBridgeLogic.METHOD_DEVICE_BATTERY,
            ApiBridgeLogic.INVOKE_FLAG_PRIVACY_LOCKED) == ApiBridgeLogic.PolicyDecision.ALLOW,
            "non-sensitive device domain allowed under privacy lock");
        check(ApiBridgeLogic.evaluateCallPolicy(true, customPol, ApiBridgeLogic.METHOD_LOCATION_GET,
            ApiBridgeLogic.INVOKE_FLAG_PRIVACY_LOCKED) == ApiBridgeLogic.PolicyDecision.DENY_PRIVACY_LOCKED,
            "location blocked under privacy lock");
        check(ApiBridgeLogic.evaluateCallPolicy(true, customPol, ApiBridgeLogic.METHOD_CAMERA_PHOTO, 0)
            == ApiBridgeLogic.PolicyDecision.ASK_USER, "camera ASK returns ASK_USER");
        check(ApiBridgeLogic.evaluateCallPolicy(true, customPol, ApiBridgeLogic.METHOD_NFC_STATUS, 0)
            == ApiBridgeLogic.PolicyDecision.DENY_POLICY, "nearby OFF returns DENY_POLICY");
        check(ApiBridgeLogic.evaluateCallPolicy(true, customPol, "sms.list", 0)
            == ApiBridgeLogic.PolicyDecision.DENY_UNKNOWN_METHOD, "unknown/excluded method denied");

        /* 3. Method name & token validation */
        check(ApiBridgeLogic.isValidMethodName("device.battery"), "valid dotted method");
        check(!ApiBridgeLogic.isValidMethodName(".leading"), "reject leading dot");
        check(!ApiBridgeLogic.isValidMethodName("bad..dot"), "reject double dot");
        check(!ApiBridgeLogic.isValidMethodName("Upper.Case"), "reject uppercase");
        check(ApiBridgeLogic.isValidActionToken("0123456789abcdef0123456789abcdef"), "valid 32-hex action token");
        check(!ApiBridgeLogic.isValidActionToken("0123456789ABCDEF0123456789abcdef"), "reject uppercase token");
        check(!ApiBridgeLogic.isValidActionToken("short"), "reject short token");
        check(ApiBridgeLogic.TERMUX_COMPAT_APPLETS.size() == 24, "24 termux compat applets registered");

        /* 4. Status flags & errno mapping */
        int sf = ApiBridgeLogic.packStatusFlags(true, true, true, 7);
        check((sf & ApiBridgeLogic.STATUS_SERVICE_READY) != 0, "ready flag set");
        check((sf & ApiBridgeLogic.STATUS_FGS_ACTIVE) != 0, "fgs flag set");
        check(ApiBridgeLogic.unpackActiveCalls(sf) == 7, "active calls unpacked");
        check(ApiBridgeLogic.resultCodeToErrno(ApiBridgeLogic.RESULT_OK) == 0, "ok -> 0");
        check(ApiBridgeLogic.resultCodeToErrno(ApiBridgeLogic.ERR_BUSY) == -16, "busy -> -EBUSY");
        check(ApiBridgeLogic.resultCodeToErrno(ApiBridgeLogic.ERR_UNKNOWN_METHOD) == -38, "unknown -> -ENOSYS");
        check(ApiBridgeLogic.resultCodeToErrno(ApiBridgeLogic.ERR_UNSUPPORTED) == -19, "unsupported -> -ENODEV");

        /* 5. Pure-JVM JSON codec roundtrip & strict error handling */
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("title", "Hello \"Oronix\"\nLine2\t\\ok");
        payload.put("count", Long.valueOf(42));
        payload.put("ratio", Double.valueOf(3.25));
        payload.put("enabled", Boolean.TRUE);
        payload.put("nothing", null);
        payload.put("tags", Arrays.asList("a", "b"));
        String encoded = ApiBridgeLogic.toJson(payload);
        Map<String, Object> decoded = ApiBridgeLogic.parseJsonObject(encoded);
        check("Hello \"Oronix\"\nLine2\t\\ok".equals(ApiBridgeLogic.getJsonString(decoded, "title", "")),
            "JSON string escape/unescape roundtrip");
        check(ApiBridgeLogic.getJsonInt(decoded, "count", 0) == 42, "JSON int roundtrip");
        check(Math.abs(ApiBridgeLogic.getJsonDouble(decoded, "ratio", 0.0) - 3.25) < 1e-9, "JSON double roundtrip");
        check(ApiBridgeLogic.getJsonBoolean(decoded, "enabled", false), "JSON boolean roundtrip");
        List<String> tags = ApiBridgeLogic.getJsonStringList(decoded, "tags");
        check(tags.size() == 2 && "a".equals(tags.get(0)) && "b".equals(tags.get(1)), "JSON string list roundtrip");

        checkThrows(() -> ApiBridgeLogic.parseJsonObject("[1,2,3]"), "root array rejected");
        checkThrows(() -> ApiBridgeLogic.parseJsonObject("{\"a\":1} trailing"), "trailing garbage rejected");
        checkThrows(() -> ApiBridgeLogic.parseJsonObject("{\"a\":\"unterminated"), "unterminated string rejected");
        StringBuilder deep = new StringBuilder();
        for (int i = 0; i < 24; i++) deep.append("{\"a\":");
        deep.append("1");
        for (int i = 0; i < 24; i++) deep.append("}");
        final String deepJson = deep.toString();
        checkThrows(() -> ApiBridgeLogic.parseJsonObject(deepJson), "excessive JSON depth rejected");

        /* 6. Static arm64 ELF64 validator */
        check(ApiBridgeLogic.validateStaticArm64Elf(buildMinimalArm64Elf(false, false)),
            "valid static arm64 ELF passes");
        check(!ApiBridgeLogic.validateStaticArm64Elf(buildMinimalArm64Elf(true, false)),
            "PT_INTERP rejected");
        check(!ApiBridgeLogic.validateStaticArm64Elf(buildMinimalArm64Elf(false, true)),
            "DT_NEEDED rejected");

        System.out.println("ApiBridgeLogicTest PASSED (" + passed + " assertions)");
    }
}
