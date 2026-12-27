package today.honkai.oronix.apibridge;

import android.app.Service;
import android.content.Intent;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import today.honkai.oronix.api.ApiBridgeLogic;
import today.honkai.oronix.api.ApiBridgeProtocol;
import today.honkai.oronix.api.ApiBridgeVerifier;

/**
 * Bound Binder IPC v1 service exposed strictly to same-signature {@code today.honkai.oronix}.
 *
 * Pre-Parcel caller UID + signature verification is enforced inside
 * {@link ApiBridgeProtocol.ServiceStub#onTransact} via {@link #isCallerAuthorized(int)}.
 */
public final class ApiBridgeIpcService extends Service {
    private final ApiBridgeProtocol.ServiceStub binder = new ApiBridgeProtocol.ServiceStub() {
        @Override
        protected boolean isCallerAuthorized(int callingUid) {
            return ApiBridgeVerifier.verifyPeer(
                getApplicationContext(), callingUid, ApiBridgeLogic.HOST_PACKAGE);
        }

        @Override
        protected ApiBridgeProtocol.StatusReply onGetStatus() {
            return ApiBridgeHub.getInstance().getStatus(getApplicationContext());
        }

        @Override
        protected ApiBridgeProtocol.RegisterReply onRegisterSession(
                int callingUid, int clientProtocolVersion, IBinder callbackBinder) {
            return ApiBridgeHub.getInstance().registerSession(
                getApplicationContext(), callingUid, clientProtocolVersion, callbackBinder);
        }

        @Override
        protected void onUnregisterSession(int callingUid, int sessionToken) {
            ApiBridgeHub.getInstance().unregisterSession(callingUid, sessionToken);
        }

        @Override
        protected ApiBridgeProtocol.CapabilitiesReply onListCapabilities(
                int callingUid, int sessionToken) {
            return ApiBridgeHub.getInstance().listCapabilities(
                getApplicationContext(), callingUid, sessionToken);
        }

        @Override
        protected int onInvoke(
                int callingUid, int sessionToken, int callId, int invokeFlags,
                String method, String jsonArgs, ParcelFileDescriptor inPfd) {
            return ApiBridgeHub.getInstance().invoke(
                getApplicationContext(), callingUid, sessionToken, callId, invokeFlags,
                method, jsonArgs, inPfd);
        }

        @Override
        protected void onCancel(int callingUid, int sessionToken, int callId) {
            ApiBridgeHub.getInstance().cancel(callingUid, sessionToken, callId);
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        ApiBridgeHub.getInstance().ensureInitialized(getApplicationContext());
    }

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    @Override
    public boolean onUnbind(Intent intent) {
        ApiBridgeHub.getInstance().onAllClientsUnbound();
        return false;
    }

    @Override
    public void onDestroy() {
        ApiBridgeHub.getInstance().onAllClientsUnbound();
        super.onDestroy();
    }
}
