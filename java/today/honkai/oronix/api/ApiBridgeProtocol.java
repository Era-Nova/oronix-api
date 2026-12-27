package today.honkai.oronix.api;

import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import java.io.Closeable;

/**
 * Compact hand-written Binder/Parcel IPC v1 wire contract shared byte-for-byte
 * between {@code today.honkai.oronix} and {@code today.honkai.oronix.api}.
 *
 * Security invariants:
 * - Both {@link ServiceStub} and {@link CallbackStub} verify {@code Binder.getCallingUid()}
 *   BEFORE reading a single Parcel byte.
 * - Zero generic {@code Parcelable} / {@code Bundle} gadgets: payloads use strictly primitive
 *   fields, bounds-checked UTF-8 strings ({@code <= ApiBridgeLogic.MAX_JSON_BYTES}), and optional
 *   {@link ParcelFileDescriptor} via {@link ParcelFileDescriptor#CREATOR} with guaranteed close
 *   on any error path.
 */
public final class ApiBridgeProtocol {
    public static final String SERVICE_DESCRIPTOR = "today.honkai.oronix.api.IApiBridgeService";
    public static final String CALLBACK_DESCRIPTOR = "today.honkai.oronix.api.IApiBridgeCallback";
    public static final int PROTOCOL_VERSION = ApiBridgeLogic.PROTOCOL_VERSION;

    /* IApiBridgeService transactions. */
    public static final int TX_GET_STATUS = IBinder.FIRST_CALL_TRANSACTION;              /* sync */
    public static final int TX_REGISTER_SESSION = IBinder.FIRST_CALL_TRANSACTION + 1;    /* sync */
    public static final int TX_UNREGISTER_SESSION = IBinder.FIRST_CALL_TRANSACTION + 2;  /* oneway */
    public static final int TX_LIST_CAPABILITIES = IBinder.FIRST_CALL_TRANSACTION + 3;   /* sync */
    public static final int TX_INVOKE = IBinder.FIRST_CALL_TRANSACTION + 4;              /* sync accept */
    public static final int TX_CANCEL = IBinder.FIRST_CALL_TRANSACTION + 5;              /* oneway */

    /* IApiBridgeCallback transactions (all FLAG_ONEWAY). */
    public static final int TX_CB_STATE_CHANGED = IBinder.FIRST_CALL_TRANSACTION;        /* oneway */
    public static final int TX_CB_EVENT = IBinder.FIRST_CALL_TRANSACTION + 1;            /* oneway */
    public static final int TX_CB_RESULT = IBinder.FIRST_CALL_TRANSACTION + 2;           /* oneway */

    private ApiBridgeProtocol() {}

    public static final class StatusReply {
        public final int protocolVersion;
        public final int statusFlags;
        public final int domainPolicyPacked;

        public StatusReply(int protocolVersion, int statusFlags, int domainPolicyPacked) {
            this.protocolVersion = protocolVersion;
            this.statusFlags = statusFlags;
            this.domainPolicyPacked = domainPolicyPacked;
        }
    }

    public static final class RegisterReply {
        public final int protocolVersion;
        public final int sessionToken;
        public final int statusFlags;
        public final int domainPolicyPacked;

        public RegisterReply(int protocolVersion, int sessionToken, int statusFlags, int domainPolicyPacked) {
            this.protocolVersion = protocolVersion;
            this.sessionToken = sessionToken;
            this.statusFlags = statusFlags;
            this.domainPolicyPacked = domainPolicyPacked;
        }
    }

    public static final class CapabilitiesReply {
        public final int statusFlags;
        public final int domainPolicyPacked;
        public final String capabilitiesJson;

        public CapabilitiesReply(int statusFlags, int domainPolicyPacked, String capabilitiesJson) {
            this.statusFlags = statusFlags;
            this.domainPolicyPacked = domainPolicyPacked;
            this.capabilitiesJson = clampString(capabilitiesJson, ApiBridgeLogic.MAX_JSON_BYTES);
        }
    }

    /* ======================== SERVICE STUB & PROXY ======================== */

    public abstract static class ServiceStub extends Binder {
        protected ServiceStub() {
            attachInterface(null, SERVICE_DESCRIPTOR);
        }

        protected abstract boolean isCallerAuthorized(int callingUid);

        protected abstract StatusReply onGetStatus();

        protected abstract RegisterReply onRegisterSession(
            int callingUid, int clientProtocolVersion, IBinder callbackBinder);

        protected abstract void onUnregisterSession(int callingUid, int sessionToken);

        protected abstract CapabilitiesReply onListCapabilities(int callingUid, int sessionToken);

        /**
         * Accepts an asynchronous API invocation. Implementations MUST take ownership of
         * {@code inPfd} (when non-null) and close it unconditionally on every path.
         */
        protected abstract int onInvoke(
            int callingUid,
            int sessionToken,
            int callId,
            int invokeFlags,
            String method,
            String jsonArgs,
            ParcelFileDescriptor inPfd);

        protected abstract void onCancel(int callingUid, int sessionToken, int callId);

        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
            if (code >= IBinder.FIRST_CALL_TRANSACTION && code <= IBinder.LAST_CALL_TRANSACTION) {
                int callingUid = Binder.getCallingUid();
                /* Enforce peer authorization BEFORE touching a single Parcel byte. */
                if (!isCallerAuthorized(callingUid)) {
                    throw new SecurityException("Unauthorized ApiBridge service caller");
                }
                switch (code) {
                    case TX_GET_STATUS: {
                        data.enforceInterface(SERVICE_DESCRIPTOR);
                        if (reply == null) return true;
                        StatusReply st = onGetStatus();
                        reply.writeNoException();
                        reply.writeInt(st != null ? st.protocolVersion : PROTOCOL_VERSION);
                        reply.writeInt(st != null ? st.statusFlags : 0);
                        reply.writeInt(st != null ? st.domainPolicyPacked : 0);
                        return true;
                    }
                    case TX_REGISTER_SESSION: {
                        data.enforceInterface(SERVICE_DESCRIPTOR);
                        int clientVer = data.readInt();
                        IBinder cbBinder = data.readStrongBinder();
                        if (reply == null) return true;
                        RegisterReply res = onRegisterSession(callingUid, clientVer, cbBinder);
                        reply.writeNoException();
                        reply.writeInt(res != null ? res.protocolVersion : PROTOCOL_VERSION);
                        reply.writeInt(res != null ? res.sessionToken : 0);
                        reply.writeInt(res != null ? res.statusFlags : 0);
                        reply.writeInt(res != null ? res.domainPolicyPacked : 0);
                        return true;
                    }
                    case TX_UNREGISTER_SESSION: {
                        data.enforceInterface(SERVICE_DESCRIPTOR);
                        int sessionToken = data.readInt();
                        if (sessionToken > 0) {
                            onUnregisterSession(callingUid, sessionToken);
                        }
                        return true;
                    }
                    case TX_LIST_CAPABILITIES: {
                        data.enforceInterface(SERVICE_DESCRIPTOR);
                        int sessionToken = data.readInt();
                        if (reply == null) return true;
                        CapabilitiesReply cap = (sessionToken > 0)
                            ? onListCapabilities(callingUid, sessionToken)
                            : new CapabilitiesReply(0, 0, "{}");
                        reply.writeNoException();
                        reply.writeInt(cap != null ? cap.statusFlags : 0);
                        reply.writeInt(cap != null ? cap.domainPolicyPacked : 0);
                        reply.writeString(cap != null ? clampString(cap.capabilitiesJson, ApiBridgeLogic.MAX_JSON_BYTES) : "{}");
                        return true;
                    }
                    case TX_INVOKE: {
                        data.enforceInterface(SERVICE_DESCRIPTOR);
                        int sessionToken = data.readInt();
                        int callId = data.readInt();
                        int invokeFlags = data.readInt();
                        String method = data.readString();
                        String jsonArgs = data.readString();
                        int hasFd = data.readInt();
                        ParcelFileDescriptor inPfd = null;
                        if (hasFd != 0) {
                            inPfd = ParcelFileDescriptor.CREATOR.createFromParcel(data);
                        }
                        int acceptCode;
                        boolean handedOff = false;
                        try {
                            if (sessionToken <= 0 || callId == 0) {
                                acceptCode = ApiBridgeLogic.ERR_SECURITY;
                            } else if (!ApiBridgeLogic.isValidMethodName(method)) {
                                acceptCode = ApiBridgeLogic.ERR_INVALID_ARGS;
                            } else if (jsonArgs != null && jsonArgs.length() > ApiBridgeLogic.MAX_JSON_BYTES) {
                                acceptCode = ApiBridgeLogic.ERR_INVALID_ARGS;
                            } else {
                                handedOff = true;
                                acceptCode = onInvoke(
                                    callingUid,
                                    sessionToken,
                                    callId,
                                    invokeFlags,
                                    method,
                                    jsonArgs != null ? jsonArgs : "{}",
                                    inPfd);
                            }
                        } finally {
                            if (!handedOff) {
                                closeQuietly(inPfd);
                            }
                        }
                        if (reply != null) {
                            reply.writeNoException();
                            reply.writeInt(acceptCode);
                        }
                        return true;
                    }
                    case TX_CANCEL: {
                        data.enforceInterface(SERVICE_DESCRIPTOR);
                        int sessionToken = data.readInt();
                        int callId = data.readInt();
                        if (sessionToken > 0 && callId != 0) {
                            onCancel(callingUid, sessionToken, callId);
                        }
                        return true;
                    }
                    default:
                        break;
                }
            }
            return super.onTransact(code, data, reply, flags);
        }
    }

    public static final class ServiceProxy {
        private final IBinder remote;

        public ServiceProxy(IBinder remote) {
            this.remote = remote;
        }

        public IBinder asBinder() {
            return remote;
        }

        public StatusReply getStatus() throws RemoteException {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(SERVICE_DESCRIPTOR);
                if (!remote.transact(TX_GET_STATUS, data, reply, 0)) {
                    throw new RemoteException("TX_GET_STATUS not handled");
                }
                reply.readException();
                int ver = reply.readInt();
                int sf = reply.readInt();
                int pol = reply.readInt();
                return new StatusReply(ver, sf, pol);
            } finally {
                reply.recycle();
                data.recycle();
            }
        }

        public RegisterReply registerSession(int clientProtocolVersion, IBinder callbackBinder)
                throws RemoteException {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(SERVICE_DESCRIPTOR);
                data.writeInt(clientProtocolVersion);
                data.writeStrongBinder(callbackBinder);
                if (!remote.transact(TX_REGISTER_SESSION, data, reply, 0)) {
                    throw new RemoteException("TX_REGISTER_SESSION not handled");
                }
                reply.readException();
                int ver = reply.readInt();
                int tok = reply.readInt();
                int sf = reply.readInt();
                int pol = reply.readInt();
                return new RegisterReply(ver, tok, sf, pol);
            } finally {
                reply.recycle();
                data.recycle();
            }
        }

        public void unregisterSession(int sessionToken) throws RemoteException {
            Parcel data = Parcel.obtain();
            try {
                data.writeInterfaceToken(SERVICE_DESCRIPTOR);
                data.writeInt(sessionToken);
                remote.transact(TX_UNREGISTER_SESSION, data, null, IBinder.FLAG_ONEWAY);
            } finally {
                data.recycle();
            }
        }

        public CapabilitiesReply listCapabilities(int sessionToken) throws RemoteException {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(SERVICE_DESCRIPTOR);
                data.writeInt(sessionToken);
                if (!remote.transact(TX_LIST_CAPABILITIES, data, reply, 0)) {
                    throw new RemoteException("TX_LIST_CAPABILITIES not handled");
                }
                reply.readException();
                int sf = reply.readInt();
                int pol = reply.readInt();
                String json = reply.readString();
                return new CapabilitiesReply(sf, pol, json);
            } finally {
                reply.recycle();
                data.recycle();
            }
        }

        public int invoke(
                int sessionToken,
                int callId,
                int invokeFlags,
                String method,
                String jsonArgs,
                ParcelFileDescriptor inPfd) throws RemoteException {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(SERVICE_DESCRIPTOR);
                data.writeInt(sessionToken);
                data.writeInt(callId);
                data.writeInt(invokeFlags);
                data.writeString(method);
                data.writeString(clampString(jsonArgs, ApiBridgeLogic.MAX_JSON_BYTES));
                if (inPfd != null) {
                    data.writeInt(1);
                    inPfd.writeToParcel(data, 0);
                } else {
                    data.writeInt(0);
                }
                if (!remote.transact(TX_INVOKE, data, reply, 0)) {
                    throw new RemoteException("TX_INVOKE not handled");
                }
                reply.readException();
                return reply.readInt();
            } finally {
                reply.recycle();
                data.recycle();
            }
        }

        public void cancel(int sessionToken, int callId) throws RemoteException {
            Parcel data = Parcel.obtain();
            try {
                data.writeInterfaceToken(SERVICE_DESCRIPTOR);
                data.writeInt(sessionToken);
                data.writeInt(callId);
                remote.transact(TX_CANCEL, data, null, IBinder.FLAG_ONEWAY);
            } finally {
                data.recycle();
            }
        }
    }

    /* ======================== CALLBACK STUB & PROXY ======================== */

    public abstract static class CallbackStub extends Binder {
        protected CallbackStub() {
            attachInterface(null, CALLBACK_DESCRIPTOR);
        }

        protected abstract boolean isCallerAuthorized(int callingUid);

        protected abstract void onStateChanged(int sessionToken, int statusFlags, int domainPolicyPacked);

        protected abstract void onEvent(int sessionToken, int callId, int eventType, String jsonPayload);

        /**
         * Delivers a terminal call result. Implementations take ownership of {@code outPfd}
         * (when non-null) and MUST close it unconditionally.
         */
        protected abstract void onResult(
            int sessionToken,
            int callId,
            int resultCode,
            String jsonPayload,
            ParcelFileDescriptor outPfd);

        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
            if (code >= IBinder.FIRST_CALL_TRANSACTION && code <= IBinder.LAST_CALL_TRANSACTION) {
                int callingUid = Binder.getCallingUid();
                if (!isCallerAuthorized(callingUid)) {
                    throw new SecurityException("Unauthorized ApiBridge callback caller");
                }
                switch (code) {
                    case TX_CB_STATE_CHANGED: {
                        data.enforceInterface(CALLBACK_DESCRIPTOR);
                        int tok = data.readInt();
                        int sf = data.readInt();
                        int pol = data.readInt();
                        onStateChanged(tok, sf, pol);
                        return true;
                    }
                    case TX_CB_EVENT: {
                        data.enforceInterface(CALLBACK_DESCRIPTOR);
                        int tok = data.readInt();
                        int callId = data.readInt();
                        int eventType = data.readInt();
                        String payload = clampString(data.readString(), ApiBridgeLogic.MAX_JSON_BYTES);
                        onEvent(tok, callId, eventType, payload);
                        return true;
                    }
                    case TX_CB_RESULT: {
                        data.enforceInterface(CALLBACK_DESCRIPTOR);
                        int tok = data.readInt();
                        int callId = data.readInt();
                        int resultCode = data.readInt();
                        String payload = clampString(data.readString(), ApiBridgeLogic.MAX_JSON_BYTES);
                        int hasFd = data.readInt();
                        ParcelFileDescriptor outPfd = null;
                        if (hasFd != 0) {
                            outPfd = ParcelFileDescriptor.CREATOR.createFromParcel(data);
                        }
                        onResult(tok, callId, resultCode, payload, outPfd);
                        return true;
                    }
                    default:
                        break;
                }
            }
            return super.onTransact(code, data, reply, flags);
        }
    }

    public static final class CallbackProxy {
        private final IBinder remote;

        public CallbackProxy(IBinder remote) {
            this.remote = remote;
        }

        public IBinder asBinder() {
            return remote;
        }

        public void sendStateChanged(int sessionToken, int statusFlags, int domainPolicyPacked)
                throws RemoteException {
            Parcel data = Parcel.obtain();
            try {
                data.writeInterfaceToken(CALLBACK_DESCRIPTOR);
                data.writeInt(sessionToken);
                data.writeInt(statusFlags);
                data.writeInt(domainPolicyPacked);
                remote.transact(TX_CB_STATE_CHANGED, data, null, IBinder.FLAG_ONEWAY);
            } finally {
                data.recycle();
            }
        }

        public void sendEvent(int sessionToken, int callId, int eventType, String jsonPayload)
                throws RemoteException {
            Parcel data = Parcel.obtain();
            try {
                data.writeInterfaceToken(CALLBACK_DESCRIPTOR);
                data.writeInt(sessionToken);
                data.writeInt(callId);
                data.writeInt(eventType);
                data.writeString(clampString(jsonPayload, ApiBridgeLogic.MAX_JSON_BYTES));
                remote.transact(TX_CB_EVENT, data, null, IBinder.FLAG_ONEWAY);
            } finally {
                data.recycle();
            }
        }

        /**
         * Sends terminal call result and closes {@code outPfd} unconditionally in {@code finally}
         * once Binder has duplicated the descriptor into the transaction buffer.
         */
        public void sendResult(
                int sessionToken,
                int callId,
                int resultCode,
                String jsonPayload,
                ParcelFileDescriptor outPfd) throws RemoteException {
            Parcel data = Parcel.obtain();
            try {
                data.writeInterfaceToken(CALLBACK_DESCRIPTOR);
                data.writeInt(sessionToken);
                data.writeInt(callId);
                data.writeInt(resultCode);
                data.writeString(clampString(jsonPayload, ApiBridgeLogic.MAX_JSON_BYTES));
                if (outPfd != null) {
                    data.writeInt(1);
                    outPfd.writeToParcel(data, 0);
                } else {
                    data.writeInt(0);
                }
                remote.transact(TX_CB_RESULT, data, null, IBinder.FLAG_ONEWAY);
            } finally {
                data.recycle();
                closeQuietly(outPfd);
            }
        }
    }

    public static String clampString(String s, int maxLen) {
        if (s == null) return "";
        return (s.length() <= maxLen) ? s : s.substring(0, maxLen);
    }

    public static void closeQuietly(Closeable c) {
        if (c == null) return;
        try {
            c.close();
        } catch (Throwable ignored) {
        }
    }
}
