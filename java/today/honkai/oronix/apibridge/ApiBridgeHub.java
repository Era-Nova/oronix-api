package today.honkai.oronix.apibridge;

import android.content.Context;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import today.honkai.oronix.api.ApiBridgeLogic;
import today.honkai.oronix.api.ApiBridgeProtocol;

/**
 * Central companion hub (Stage 0 baseline stub; full implementation in Stage 1).
 */
public final class ApiBridgeHub {
    private static final ApiBridgeHub INSTANCE = new ApiBridgeHub();

    public static ApiBridgeHub getInstance() {
        return INSTANCE;
    }

    private final Map<String, ApiHandler> handlers = new LinkedHashMap<>();
    private final Object lock = new Object();
    private boolean initialized = false;

    private ApiBridgeHub() {}

    public void ensureInitialized(Context ctx) {
        synchronized (lock) {
            if (initialized) return;
            initialized = true;
            ApiHandlerRegistry reg = (String method, int domain, boolean streaming,
                    List<String> perms, ApiHandler handler) -> {
                if (method != null && handler != null) {
                    handlers.put(method, handler);
                }
            };
            DeviceApiHandlers.register(reg);
            UiApiHandlers.register(reg);
            LocationNetworkHandlers.register(reg);
            CameraApiHandlers.register(reg);
            NearbyApiHandlers.register(reg);
        }
    }

    public ApiBridgeProtocol.StatusReply getStatus(Context ctx) {
        ensureInitialized(ctx);
        int sf = ApiBridgeLogic.packStatusFlags(true, true, false, 0);
        return new ApiBridgeProtocol.StatusReply(
            ApiBridgeLogic.PROTOCOL_VERSION, sf, ApiBridgeLogic.defaultDomainPoliciesPacked());
    }

    public ApiBridgeProtocol.RegisterReply registerSession(
            Context ctx, int callingUid, int clientVer, IBinder cb) {
        ensureInitialized(ctx);
        int sf = ApiBridgeLogic.packStatusFlags(true, true, false, 0);
        int pol = ApiBridgeLogic.defaultDomainPoliciesPacked();
        if (cb != null && clientVer == ApiBridgeLogic.PROTOCOL_VERSION) {
            try {
                new ApiBridgeProtocol.CallbackProxy(cb).sendStateChanged(1, sf, pol);
            } catch (Throwable ignored) {
            }
        }
        return new ApiBridgeProtocol.RegisterReply(ApiBridgeLogic.PROTOCOL_VERSION, 0, sf, pol);
    }

    public void unregisterSession(int callingUid, int sessionToken) {}

    public ApiBridgeProtocol.CapabilitiesReply listCapabilities(Context ctx, int callingUid, int sessionToken) {
        ensureInitialized(ctx);
        int sf = ApiBridgeLogic.packStatusFlags(true, true, false, 0);
        return new ApiBridgeProtocol.CapabilitiesReply(
            sf, ApiBridgeLogic.defaultDomainPoliciesPacked(), "{}");
    }

    public int invoke(
            Context ctx, int callingUid, int sessionToken, int callId, int invokeFlags,
            String method, String jsonArgs, ParcelFileDescriptor inPfd) {
        ApiBridgeProtocol.closeQuietly(inPfd);
        return ApiBridgeLogic.ERR_UNSUPPORTED;
    }

    public void cancel(int callingUid, int sessionToken, int callId) {}
}
