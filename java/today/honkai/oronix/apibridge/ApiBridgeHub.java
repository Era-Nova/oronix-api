package today.honkai.oronix.apibridge;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.drawable.Icon;
import android.hardware.biometrics.BiometricManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.os.SystemClock;
import android.os.Vibrator;
import android.os.VibratorManager;
import android.provider.Settings;
import android.system.Os;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import today.honkai.oronix.api.ApiBridgeLogic;
import today.honkai.oronix.api.ApiBridgeProtocol;
import today.honkai.oronix.api.ApiPolicyStateLogic;
import today.honkai.oronix.api.R;

/**
 * Thread-safe singleton hub coordinating Binder sessions, companion-owned domain policies,
 * bounded worker execution, hardware/FGS leases, BAL-safe Action UI tokens, user notification
 * waiters, and bounded audit logging for {@code today.honkai.oronix.api}.
 *
 * Locking discipline: {@link #lock} is a strict leaf mutex and is NEVER held across Binder IPC,
 * {@code linkToDeath}/{@code unlinkToDeath}, {@link SharedPreferences} disk I/O, Android system
 * managers, callbacks, or cancel hooks.
 */
public final class ApiBridgeHub {
    static final String PREFS_NAME = "apibridge_prefs";
    static final String PREF_GLOBAL_ENABLED = "global_enabled";
    static final String PREF_DOMAIN_POLICY_PACKED = "domain_policy_packed";

    private static final String CHANNEL_ACTION_PROMPTS = "apibridge_action_prompts";
    private static final String TAG_ACTION_NOTIFY = "oronix_api_action";
    private static final int ACTION_NOTIF_ID_BASE = 2000;
    private static final int ACTION_NOTIF_ID_SPAN = 1000;
    private static final long TEMP_FILE_SWEEP_AGE_MS = 5L * 60L * 1000L;

    private static final ApiBridgeHub INSTANCE = new ApiBridgeHub();

    public static ApiBridgeHub getInstance() {
        return INSTANCE;
    }

    public interface HubStateListener {
        void onHubStateChanged();
    }

    static final class HandlerEntry {
        final String method;
        final int domain;
        final boolean streaming;
        final List<String> requiredPermissions;
        final ApiHandler handler;

        HandlerEntry(
                String method,
                int domain,
                boolean streaming,
                List<String> requiredPermissions,
                ApiHandler handler) {
            this.method = method;
            this.domain = domain;
            this.streaming = streaming;
            this.requiredPermissions = requiredPermissions != null
                ? Collections.unmodifiableList(new ArrayList<>(requiredPermissions))
                : Collections.emptyList();
            this.handler = handler;
        }
    }

    static final class FgsSnapshot {
        final int combinedMask;
        final String label;
        final int leaseCount;

        FgsSnapshot(int combinedMask, String label, int leaseCount) {
            this.combinedMask = combinedMask;
            this.label = label;
            this.leaseCount = leaseCount;
        }
    }

    static final class TrackedNotification {
        final String id;
        final int notifId;
        final String title;
        final String content;
        final String group;
        final boolean ongoing;
        final long postedAtMs;

        TrackedNotification(
                String id,
                int notifId,
                String title,
                String content,
                String group,
                boolean ongoing,
                long postedAtMs) {
            this.id = id;
            this.notifId = notifId;
            this.title = title != null ? title : "";
            this.content = content != null ? content : "";
            this.group = group != null ? group : "";
            this.ongoing = ongoing;
            this.postedAtMs = postedAtMs;
        }
    }

    private static final class FgsLeaseEntry {
        final int leaseId;
        final int fgsTypeMask;
        final String label;
        final ActiveCall ownerCall;

        FgsLeaseEntry(int leaseId, int fgsTypeMask, String label, ActiveCall ownerCall) {
            this.leaseId = leaseId;
            this.fgsTypeMask = fgsTypeMask;
            this.label = label;
            this.ownerCall = ownerCall;
        }
    }

    private static final class SessionEntry {
        final int token;
        final int uid;
        final IBinder binder;
        final ApiBridgeProtocol.CallbackProxy proxy;
        final IBinder.DeathRecipient deathRecipient;
        final AtomicBoolean closed = new AtomicBoolean(false);

        SessionEntry(int token, int uid, IBinder binder, IBinder.DeathRecipient deathRecipient) {
            this.token = token;
            this.uid = uid;
            this.binder = binder;
            this.proxy = new ApiBridgeProtocol.CallbackProxy(binder);
            this.deathRecipient = deathRecipient;
        }
    }

    static final class PendingAction {
        final String token;
        final String actionKind;
        final Map<String, Object> params;
        final ActiveCall call;
        final ApiCallContext.ActionUiCallback callback;
        final long createdAtMs;
        final int notifId;
        final AtomicBoolean claimed = new AtomicBoolean(false);
        final AtomicBoolean completed = new AtomicBoolean(false);
        volatile Runnable timeoutRunnable;
        volatile boolean notificationPosted = false;
        volatile WeakReference<ApiBridgeActionActivity> activityRef = new WeakReference<>(null);

        PendingAction(
                String token,
                String actionKind,
                Map<String, Object> params,
                ActiveCall call,
                ApiCallContext.ActionUiCallback callback,
                long createdAtMs,
                int notifId) {
            this.token = token;
            this.actionKind = actionKind;
            this.params = params != null
                ? Collections.unmodifiableMap(new LinkedHashMap<>(params))
                : Collections.emptyMap();
            this.call = call;
            this.callback = callback;
            this.createdAtMs = createdAtMs;
            this.notifId = notifId;
        }
    }

    /**
     * Fair exclusive resource gate supporting timeout and instant wake-up upon call cancellation.
     */
    private static final class FairResourceGate {
        private final ReentrantLock gateLock = new ReentrantLock(true);
        private final Condition available = gateLock.newCondition();
        private boolean held = false;

        boolean tryAcquire(ActiveCall call, long timeoutMs) {
            long deadlineNs = (timeoutMs > 0L)
                ? (System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs))
                : 0L;
            Runnable wakeOnCancel = () -> {
                gateLock.lock();
                try {
                    available.signalAll();
                } finally {
                    gateLock.unlock();
                }
            };
            call.addCancelHook(wakeOnCancel);
            gateLock.lock();
            try {
                while (held) {
                    if (call.isCancelled() || call.isTerminated()) {
                        return false;
                    }
                    if (timeoutMs <= 0L) {
                        return false;
                    }
                    long remainingNs = deadlineNs - System.nanoTime();
                    if (remainingNs <= 0L) {
                        return false;
                    }
                    try {
                        available.awaitNanos(remainingNs);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return false;
                    }
                }
                if (call.isCancelled() || call.isTerminated()) {
                    return false;
                }
                held = true;
                return true;
            } finally {
                gateLock.unlock();
            }
        }

        void release() {
            gateLock.lock();
            try {
                held = false;
                available.signal();
            } finally {
                gateLock.unlock();
            }
        }
    }

    private final Object initLock = new Object();
    private final Object prefsIoLock = new Object();
    private final Object lock = new Object();

    private volatile boolean initialized = false;
    private volatile Context appContext;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final SecureRandom secureRandom = new SecureRandom();
    private final ExecutorService workerExecutor;
    private final ExecutorService notifyExecutor;

    private final Map<String, HandlerEntry> handlers = new LinkedHashMap<>();
    private final Map<Integer, SessionEntry> sessions = new LinkedHashMap<>();
    private final Map<Long, ActiveCall> activeCalls = new LinkedHashMap<>();
    private final Map<Integer, FgsLeaseEntry> fgsLeases = new LinkedHashMap<>();
    private final Map<String, PendingAction> pendingActions = new LinkedHashMap<>();
    private final Map<String, TrackedNotification> userNotifications = new LinkedHashMap<>();
    private final Map<String, ActiveCall> notificationWaiters = new HashMap<>();
    private final ConcurrentHashMap<String, FairResourceGate> resourceGates = new ConcurrentHashMap<>();
    private final CopyOnWriteArrayList<HubStateListener> stateListeners = new CopyOnWriteArrayList<>();

    private final ApiPolicyStateLogic.AuditRingBuffer auditBuffer =
        new ApiPolicyStateLogic.AuditRingBuffer(ApiBridgeLogic.MAX_AUDIT_ENTRIES);

    private boolean globalEnabled = true;
    private int domainPolicyPacked = ApiBridgeLogic.defaultDomainPoliciesPacked();
    private int nextSessionToken = 1;
    private int nextFgsLeaseId = 1;
    private final AtomicInteger actionNotifSeq = new AtomicInteger(0);

    private ApiBridgeHub() {
        ThreadFactory workerFactory = new ThreadFactory() {
            private final AtomicInteger seq = new AtomicInteger(1);

            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "ApiBridgeWorker-" + seq.getAndIncrement());
                t.setDaemon(true);
                return t;
            }
        };
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
            ApiBridgeLogic.MAX_CONCURRENT_CALLS,
            ApiBridgeLogic.MAX_CONCURRENT_CALLS,
            30L,
            TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(ApiBridgeLogic.MAX_CONCURRENT_CALLS * 4),
            workerFactory);
        pool.allowCoreThreadTimeOut(true);
        this.workerExecutor = pool;

        ThreadFactory notifyFactory = r -> {
            Thread t = new Thread(r, "ApiBridgeNotify");
            t.setDaemon(true);
            return t;
        };
        ThreadPoolExecutor notifyPool = new ThreadPoolExecutor(
            1, 1, 15L, TimeUnit.SECONDS, new LinkedBlockingQueue<>(128), notifyFactory);
        notifyPool.allowCoreThreadTimeOut(true);
        this.notifyExecutor = notifyPool;
    }

    public void ensureInitialized(Context ctx) {
        if (initialized) {
            return;
        }
        if (ctx == null) {
            return;
        }
        final Context app = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        synchronized (initLock) {
            if (initialized) {
                return;
            }
            /* Read preferences and build handler registry strictly outside leaf lock. */
            SharedPreferences sp = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            boolean loadedEnabled = sp.getBoolean(PREF_GLOBAL_ENABLED, true);
            int defaultPacked = ApiBridgeLogic.defaultDomainPoliciesPacked();
            int loadedPacked = ApiPolicyStateLogic.normalizeDomainPolicyPacked(
                sp.getInt(PREF_DOMAIN_POLICY_PACKED, defaultPacked));

            Map<String, HandlerEntry> registered = new LinkedHashMap<>();
            ApiHandlerRegistry reg = (String method, int domain, boolean streaming,
                    List<String> perms, ApiHandler handler) -> {
                if (method != null && handler != null && ApiBridgeLogic.isValidMethodName(method)) {
                    registered.put(method, new HandlerEntry(method, domain, streaming, perms, handler));
                }
            };
            DeviceApiHandlers.register(reg);
            UiApiHandlers.register(reg);
            LocationNetworkHandlers.register(reg);
            CameraApiHandlers.register(reg);
            NearbyApiHandlers.register(reg);

            synchronized (lock) {
                this.appContext = app;
                this.globalEnabled = loadedEnabled;
                this.domainPolicyPacked = loadedPacked;
                this.handlers.clear();
                this.handlers.putAll(registered);
                this.initialized = true;
            }

            /* Opportunistically sweep stale tmp/share files off the caller thread. */
            submitWorkerQuietly(() -> {
                sweepTempCacheDir(app);
                ApiShareProvider.cleanupStaleFiles(app);
            });
        }
    }

    Executor workerExecutor() {
        return workerExecutor;
    }

    Handler mainHandler() {
        return mainHandler;
    }

    /* ======================== LOCAL POLICY & UI API ======================== */

    public boolean isGlobalEnabled(Context ctx) {
        ensureInitialized(ctx);
        synchronized (lock) {
            return globalEnabled;
        }
    }

    public void setGlobalEnabled(Context ctx, boolean enabled) {
        ensureInitialized(ctx);
        List<ActiveCall> toCancel = Collections.emptyList();
        boolean changed;
        synchronized (lock) {
            changed = (globalEnabled != enabled);
            globalEnabled = enabled;
            if (!enabled && !activeCalls.isEmpty()) {
                toCancel = new ArrayList<>(activeCalls.values());
            }
        }
        if (ctx != null) {
            persistPolicySnapshot(ctx.getApplicationContext());
        }
        for (ActiveCall c : toCancel) {
            c.cancel(ApiBridgeLogic.ERR_DISABLED, "Companion disabled by user", true);
        }
        if (changed) {
            broadcastStateChangedAsync();
            notifyStateListeners();
        }
    }

    public int getDomainPolicyPacked(Context ctx) {
        ensureInitialized(ctx);
        synchronized (lock) {
            return domainPolicyPacked;
        }
    }

    public void setDomainPolicy(Context ctx, int domain, int policy) {
        ensureInitialized(ctx);
        if (!ApiBridgeLogic.isValidDomain(domain)) {
            return;
        }
        int safePolicy = ApiBridgeLogic.isValidPolicy(policy) ? policy : ApiBridgeLogic.POLICY_OFF;
        List<ActiveCall> toCancel = Collections.emptyList();
        boolean changed;
        synchronized (lock) {
            int updated = ApiBridgeLogic.withDomainPolicy(domainPolicyPacked, domain, safePolicy);
            changed = (updated != domainPolicyPacked);
            domainPolicyPacked = updated;
            if (safePolicy == ApiBridgeLogic.POLICY_OFF && !activeCalls.isEmpty()) {
                toCancel = new ArrayList<>();
                for (ActiveCall c : activeCalls.values()) {
                    if (c.domain == domain) {
                        toCancel.add(c);
                    }
                }
            }
        }
        if (ctx != null) {
            persistPolicySnapshot(ctx.getApplicationContext());
        }
        for (ActiveCall c : toCancel) {
            c.cancel(ApiBridgeLogic.ERR_POLICY_DENIED, "Domain policy set to OFF", true);
        }
        if (changed) {
            broadcastStateChangedAsync();
            notifyStateListeners();
        }
    }

    public void stopAllActiveCalls(String reason) {
        String msg = (reason != null && !reason.isEmpty()) ? reason : "Stopped by user";
        List<ActiveCall> calls;
        List<PendingAction> orphanActions;
        Context ctx;
        synchronized (lock) {
            calls = new ArrayList<>(activeCalls.values());
            orphanActions = new ArrayList<>(pendingActions.values());
            ctx = appContext;
        }
        for (ActiveCall c : calls) {
            c.cancel(ApiBridgeLogic.ERR_CANCELLED, msg, true);
        }
        for (PendingAction act : orphanActions) {
            cancelPendingActionInternal(act, ApiBridgeLogic.ERR_CANCELLED);
        }
        if (ctx != null) {
            ApiBridgeForegroundService.stop(ctx);
        }
        broadcastStateChangedAsync();
        notifyStateListeners();
    }

    public int getActiveCallCount() {
        synchronized (lock) {
            return activeCalls.size();
        }
    }

    public int getActiveSessionCount() {
        synchronized (lock) {
            return sessions.size();
        }
    }

    public boolean isFgsActive() {
        synchronized (lock) {
            return !fgsLeases.isEmpty();
        }
    }

    public List<ApiPolicyStateLogic.AuditEntry> getAuditSnapshot() {
        synchronized (lock) {
            return auditBuffer.snapshotNewestFirst();
        }
    }

    public void clearAuditLog() {
        synchronized (lock) {
            auditBuffer.clear();
        }
        notifyStateListeners();
    }

    public void addStateListener(HubStateListener listener) {
        if (listener != null) {
            stateListeners.addIfAbsent(listener);
        }
    }

    public void removeStateListener(HubStateListener listener) {
        if (listener != null) {
            stateListeners.remove(listener);
        }
    }

    private void notifyStateListeners() {
        if (stateListeners.isEmpty()) {
            return;
        }
        mainHandler.post(() -> {
            for (HubStateListener l : stateListeners) {
                try {
                    l.onHubStateChanged();
                } catch (Throwable ignored) {
                }
            }
        });
    }

    private void persistPolicySnapshot(Context ctx) {
        if (ctx == null) return;
        synchronized (prefsIoLock) {
            boolean enabled;
            int packed;
            synchronized (lock) {
                enabled = globalEnabled;
                packed = domainPolicyPacked;
            }
            SharedPreferences sp = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            sp.edit()
                .putBoolean(PREF_GLOBAL_ENABLED, enabled)
                .putInt(PREF_DOMAIN_POLICY_PACKED, packed)
                .apply();
        }
    }

    /* ======================== BINDER IPC METHODS ======================== */

    public ApiBridgeProtocol.StatusReply getStatus(Context ctx) {
        ensureInitialized(ctx);
        int sf;
        int pol;
        synchronized (lock) {
            sf = buildStatusFlagsLocked();
            pol = domainPolicyPacked;
        }
        return new ApiBridgeProtocol.StatusReply(ApiBridgeLogic.PROTOCOL_VERSION, sf, pol);
    }

    public ApiBridgeProtocol.RegisterReply registerSession(
            Context ctx, int callingUid, int clientProtocolVersion, IBinder callbackBinder) {
        ensureInitialized(ctx);
        int sf;
        int pol;
        if (callbackBinder == null || clientProtocolVersion != ApiBridgeLogic.PROTOCOL_VERSION) {
            synchronized (lock) {
                sf = buildStatusFlagsLocked();
                pol = domainPolicyPacked;
            }
            return new ApiBridgeProtocol.RegisterReply(ApiBridgeLogic.PROTOCOL_VERSION, 0, sf, pol);
        }

        final AtomicReference<SessionEntry> entryRef = new AtomicReference<>();
        IBinder.DeathRecipient dr = () -> {
            SessionEntry dead = entryRef.get();
            if (dead != null) {
                closeSessionInternal(dead, false);
            }
        };

        int assignedToken;
        synchronized (lock) {
            assignedToken = allocateSessionTokenLocked();
        }
        SessionEntry entry = new SessionEntry(assignedToken, callingUid, callbackBinder, dr);
        entryRef.set(entry);

        /* Link to death strictly outside leaf lock. */
        try {
            callbackBinder.linkToDeath(dr, 0);
        } catch (RemoteException deadEx) {
            synchronized (lock) {
                sf = buildStatusFlagsLocked();
                pol = domainPolicyPacked;
            }
            return new ApiBridgeProtocol.RegisterReply(ApiBridgeLogic.PROTOCOL_VERSION, 0, sf, pol);
        }

        boolean inserted = false;
        synchronized (lock) {
            if (!entry.closed.get()) {
                sessions.put(assignedToken, entry);
                inserted = true;
            }
            sf = buildStatusFlagsLocked();
            pol = domainPolicyPacked;
        }
        if (!inserted) {
            unlinkQuietly(callbackBinder, dr);
            return new ApiBridgeProtocol.RegisterReply(ApiBridgeLogic.PROTOCOL_VERSION, 0, sf, pol);
        }
        notifyStateListeners();
        return new ApiBridgeProtocol.RegisterReply(
            ApiBridgeLogic.PROTOCOL_VERSION, assignedToken, sf, pol);
    }

    public void unregisterSession(int callingUid, int sessionToken) {
        SessionEntry target = null;
        synchronized (lock) {
            SessionEntry existing = sessions.get(sessionToken);
            if (existing != null && existing.uid == callingUid) {
                target = existing;
            }
        }
        if (target != null) {
            closeSessionInternal(target, false);
        }
    }

    void onAllClientsUnbound() {
        List<SessionEntry> all;
        synchronized (lock) {
            all = new ArrayList<>(sessions.values());
        }
        for (SessionEntry entry : all) {
            closeSessionInternal(entry, false);
        }
    }

    private void closeSessionInternal(SessionEntry entry, boolean notifyCallback) {
        if (!entry.closed.compareAndSet(false, true)) {
            return;
        }
        List<ActiveCall> sessionCalls = new ArrayList<>();
        synchronized (lock) {
            SessionEntry cur = sessions.get(entry.token);
            if (cur == entry) {
                sessions.remove(entry.token);
            }
            for (ActiveCall c : activeCalls.values()) {
                if (c.sessionToken == entry.token) {
                    sessionCalls.add(c);
                }
            }
        }
        unlinkQuietly(entry.binder, entry.deathRecipient);
        for (ActiveCall c : sessionCalls) {
            c.cancel(ApiBridgeLogic.ERR_CANCELLED, "Binder session disconnected", notifyCallback);
        }
        broadcastStateChangedAsync();
        notifyStateListeners();
    }

    public ApiBridgeProtocol.CapabilitiesReply listCapabilities(
            Context ctx, int callingUid, int sessionToken) {
        ensureInitialized(ctx);
        boolean authorizedSession;
        int sf;
        int pol;
        synchronized (lock) {
            SessionEntry s = sessions.get(sessionToken);
            authorizedSession = (s != null && s.uid == callingUid && !s.closed.get());
            sf = buildStatusFlagsLocked();
            pol = domainPolicyPacked;
        }
        if (!authorizedSession) {
            return new ApiBridgeProtocol.CapabilitiesReply(sf, pol, "{}");
        }
        String json = ApiBridgeLogic.toJson(buildCapabilitiesMap(ctx));
        return new ApiBridgeProtocol.CapabilitiesReply(sf, pol, json);
    }

    public int invoke(
            Context ctx,
            int callingUid,
            int sessionToken,
            int callId,
            int invokeFlags,
            String method,
            String jsonArgs,
            ParcelFileDescriptor inPfd) {
        boolean fdTransferred = false;
        try {
            ensureInitialized(ctx);
            if (!ApiBridgeLogic.isValidMethodName(method)) {
                return ApiBridgeLogic.ERR_INVALID_ARGS;
            }
            Map<String, Object> parsedArgs;
            try {
                parsedArgs = ApiBridgeLogic.parseJsonObject(jsonArgs);
            } catch (IllegalArgumentException badJson) {
                recordAudit(method, ApiBridgeLogic.domainForMethod(method),
                    ApiBridgeLogic.ERR_INVALID_ARGS, 0L, "Invalid JSON args");
                return ApiBridgeLogic.ERR_INVALID_ARGS;
            }

            final long callKey = makeCallKey(sessionToken, callId);
            final SessionEntry session;
            final ApiBridgeLogic.PolicyDecision decision;
            final HandlerEntry handlerEntry;
            final ActiveCall activeCall;
            final Context app;

            int earlyRejectCode = -1;
            synchronized (lock) {
                session = sessions.get(sessionToken);
                if (session == null || session.uid != callingUid || session.closed.get()) {
                    return ApiBridgeLogic.ERR_SECURITY;
                }
                if (activeCalls.containsKey(callKey)) {
                    return ApiBridgeLogic.ERR_BUSY;
                }
                if (activeCalls.size() >= ApiBridgeLogic.MAX_CONCURRENT_CALLS) {
                    return ApiBridgeLogic.ERR_TOO_MANY_CALLS;
                }
                decision = ApiBridgeLogic.evaluateCallPolicy(
                    globalEnabled, domainPolicyPacked, method, invokeFlags);
                int denyCode = ApiPolicyStateLogic.policyDecisionToErrorCode(decision);
                if (denyCode != ApiBridgeLogic.RESULT_OK) {
                    auditBuffer.record(
                        System.currentTimeMillis(),
                        method,
                        ApiBridgeLogic.domainForMethod(method),
                        denyCode,
                        0L,
                        ApiBridgeLogic.resultCodeName(denyCode));
                    earlyRejectCode = denyCode;
                    handlerEntry = null;
                    activeCall = null;
                    app = null;
                } else {
                    if (!ApiBridgeLogic.isSystemMethod(method)) {
                        handlerEntry = handlers.get(method);
                        if (handlerEntry == null) {
                            auditBuffer.record(
                                System.currentTimeMillis(),
                                method,
                                ApiBridgeLogic.domainForMethod(method),
                                ApiBridgeLogic.ERR_UNSUPPORTED,
                                0L,
                                "Handler not registered");
                            earlyRejectCode = ApiBridgeLogic.ERR_UNSUPPORTED;
                            activeCall = null;
                            app = null;
                        } else {
                            app = this.appContext != null ? this.appContext : ctx.getApplicationContext();
                            activeCall = new ActiveCall(
                                app,
                                session,
                                callKey,
                                sessionToken,
                                callId,
                                invokeFlags,
                                method,
                                ApiBridgeLogic.domainForMethod(method),
                                jsonArgs != null ? jsonArgs : "{}",
                                parsedArgs,
                                inPfd);
                            fdTransferred = true;
                            activeCalls.put(callKey, activeCall);
                        }
                    } else {
                        handlerEntry = null;
                        app = this.appContext != null ? this.appContext : ctx.getApplicationContext();
                        activeCall = new ActiveCall(
                            app,
                            session,
                            callKey,
                            sessionToken,
                            callId,
                            invokeFlags,
                            method,
                            ApiBridgeLogic.domainForMethod(method),
                            jsonArgs != null ? jsonArgs : "{}",
                            parsedArgs,
                            inPfd);
                        fdTransferred = true;
                        activeCalls.put(callKey, activeCall);
                    }
                }
            }
            if (earlyRejectCode >= 0) {
                notifyStateListeners();
                return earlyRejectCode;
            }

            broadcastStateChangedAsync();
            notifyStateListeners();

            Runnable dispatchTask = () -> runCall(activeCall, decision, handlerEntry);
            try {
                workerExecutor.execute(dispatchTask);
            } catch (RejectedExecutionException rej) {
                activeCall.fail(ApiBridgeLogic.ERR_TOO_MANY_CALLS, "Worker queue saturated");
                return ApiBridgeLogic.ERR_TOO_MANY_CALLS;
            }
            return ApiBridgeLogic.INVOKE_ACCEPTED;
        } finally {
            if (!fdTransferred) {
                ApiBridgeProtocol.closeQuietly(inPfd);
            }
        }
    }

    public void cancel(int callingUid, int sessionToken, int callId) {
        long callKey = makeCallKey(sessionToken, callId);
        ActiveCall target = null;
        synchronized (lock) {
            SessionEntry s = sessions.get(sessionToken);
            if (s != null && s.uid == callingUid) {
                target = activeCalls.get(callKey);
            }
        }
        if (target != null) {
            target.cancel(ApiBridgeLogic.ERR_CANCELLED, "Cancelled by caller", true);
        }
    }

    private void runCall(
            ActiveCall call,
            ApiBridgeLogic.PolicyDecision decision,
            HandlerEntry handlerEntry) {
        if (call.isCancelled() || call.isTerminated()) {
            return;
        }
        if (decision == ApiBridgeLogic.PolicyDecision.ASK_USER) {
            Map<String, Object> confirmParams = new LinkedHashMap<>();
            confirmParams.put("method", call.method);
            confirmParams.put("domain", ApiBridgeLogic.domainName(call.domain));
            confirmParams.put("args_summary", summarizeArgsForConfirm(call.args));
            confirmParams.put("ttl_ms", Long.valueOf(ApiBridgeLogic.ACTION_TOKEN_TTL_MS));
            call.requestActionUi("confirm", confirmParams, (resultCode, resultData) -> {
                if (call.isCancelled() || call.isTerminated()) {
                    return;
                }
                if (resultCode != ApiBridgeLogic.RESULT_OK) {
                    call.fail(resultCode, "Confirmation rejected: " + ApiBridgeLogic.resultCodeName(resultCode));
                    return;
                }
                boolean allowed = ApiBridgeLogic.getJsonBoolean(resultData, "allowed", false);
                if (!allowed) {
                    call.fail(ApiBridgeLogic.ERR_USER_DENIED, "User denied API request");
                    return;
                }
                /* Re-check companion policy after user approval in case it was turned OFF meanwhile. */
                ApiBridgeLogic.PolicyDecision recheck;
                synchronized (lock) {
                    recheck = ApiBridgeLogic.evaluateCallPolicy(
                        globalEnabled, domainPolicyPacked, call.method, call.invokeFlags);
                }
                int denyCode = ApiPolicyStateLogic.policyDecisionToErrorCode(recheck);
                if (denyCode != ApiBridgeLogic.RESULT_OK) {
                    call.fail(denyCode, "Policy changed before execution");
                    return;
                }
                executeAuthorizedCall(call, handlerEntry);
            });
            return;
        }
        executeAuthorizedCall(call, handlerEntry);
    }

    private void executeAuthorizedCall(ActiveCall call, HandlerEntry handlerEntry) {
        if (call.isCancelled() || call.isTerminated()) {
            return;
        }
        try {
            if (ApiBridgeLogic.METHOD_SYSTEM_STATUS.equals(call.method)) {
                call.succeedData(buildSystemStatusMap());
            } else if (ApiBridgeLogic.METHOD_SYSTEM_CAPS.equals(call.method)) {
                call.succeedData(buildCapabilitiesMap(call.appCtx));
            } else if (handlerEntry != null) {
                handlerEntry.handler.handle(call);
            } else {
                call.fail(ApiBridgeLogic.ERR_UNSUPPORTED, "Method handler unavailable");
            }
        } catch (SecurityException sec) {
            call.fail(ApiBridgeLogic.ERR_NO_PERMISSION,
                sec.getMessage() != null ? sec.getMessage() : "Permission denied");
        } catch (IllegalArgumentException arg) {
            call.fail(ApiBridgeLogic.ERR_INVALID_ARGS,
                arg.getMessage() != null ? arg.getMessage() : "Invalid arguments");
        } catch (Throwable t) {
            call.fail(ApiBridgeLogic.ERR_INTERNAL,
                t.getClass().getSimpleName() + ": " + (t.getMessage() != null ? t.getMessage() : "internal error"));
        }
    }

    /* ======================== CAPABILITIES & STATUS BUILDERS ======================== */

    private Map<String, Object> buildSystemStatusMap() {
        boolean enabled;
        int packed;
        boolean fgs;
        int active;
        int sessionCount;
        synchronized (lock) {
            enabled = globalEnabled;
            packed = domainPolicyPacked;
            fgs = !fgsLeases.isEmpty();
            active = activeCalls.size();
            sessionCount = sessions.size();
        }
        int statusFlags = ApiBridgeLogic.packStatusFlags(true, enabled, fgs, active);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("protocol_version", Integer.valueOf(ApiBridgeLogic.PROTOCOL_VERSION));
        out.put("global_enabled", Boolean.valueOf(enabled));
        out.put("status_flags", Integer.valueOf(statusFlags));
        out.put("domain_policy_packed", Integer.valueOf(packed));
        out.put("fgs_active", Boolean.valueOf(fgs));
        out.put("active_calls", Integer.valueOf(active));
        out.put("active_sessions", Integer.valueOf(sessionCount));
        out.put("max_concurrent_calls", Integer.valueOf(ApiBridgeLogic.MAX_CONCURRENT_CALLS));
        out.put("domains", buildDomainsMap(packed));
        return out;
    }

    private Map<String, Object> buildCapabilitiesMap(Context ctx) {
        Context app = ctx != null ? ctx.getApplicationContext() : this.appContext;
        boolean enabled;
        int packed;
        boolean fgs;
        int active;
        Map<String, HandlerEntry> handlerSnap;
        synchronized (lock) {
            enabled = globalEnabled;
            packed = domainPolicyPacked;
            fgs = !fgsLeases.isEmpty();
            active = activeCalls.size();
            handlerSnap = new LinkedHashMap<>(handlers);
        }
        int sf = ApiBridgeLogic.packStatusFlags(true, enabled, fgs, active);

        Map<String, Object> root = new LinkedHashMap<>();
        root.put("protocol_version", Integer.valueOf(ApiBridgeLogic.PROTOCOL_VERSION));
        root.put("global_enabled", Boolean.valueOf(enabled));
        root.put("status_flags", Integer.valueOf(sf));
        root.put("fgs_active", Boolean.valueOf(fgs));
        root.put("active_calls", Integer.valueOf(active));
        root.put("max_concurrent_calls", Integer.valueOf(ApiBridgeLogic.MAX_CONCURRENT_CALLS));
        root.put("domains", buildDomainsMap(packed));

        Map<String, Object> methodsMap = new LinkedHashMap<>();
        Map<String, Object> sysStatusMeta = new LinkedHashMap<>();
        sysStatusMeta.put("domain", "system");
        sysStatusMeta.put("streaming", Boolean.FALSE);
        sysStatusMeta.put("registered", Boolean.TRUE);
        methodsMap.put(ApiBridgeLogic.METHOD_SYSTEM_STATUS, sysStatusMeta);

        Map<String, Object> sysCapsMeta = new LinkedHashMap<>();
        sysCapsMeta.put("domain", "system");
        sysCapsMeta.put("streaming", Boolean.FALSE);
        sysCapsMeta.put("registered", Boolean.TRUE);
        methodsMap.put(ApiBridgeLogic.METHOD_SYSTEM_CAPS, sysCapsMeta);

        for (HandlerEntry e : handlerSnap.values()) {
            Map<String, Object> mm = new LinkedHashMap<>();
            mm.put("domain", ApiBridgeLogic.domainName(e.domain));
            mm.put("streaming", Boolean.valueOf(e.streaming));
            mm.put("registered", Boolean.TRUE);
            mm.put("required_permissions", e.requiredPermissions);
            boolean permsOk = true;
            if (app != null) {
                for (String perm : e.requiredPermissions) {
                    if (!checkPermissionSafe(app, perm)) {
                        permsOk = false;
                        break;
                    }
                }
            }
            mm.put("permissions_granted", Boolean.valueOf(permsOk));
            methodsMap.put(e.method, mm);
        }
        root.put("methods", methodsMap);

        Map<String, Object> permsMap = new LinkedHashMap<>();
        if (app != null) {
            permsMap.put("post_notifications", Boolean.valueOf(hasNotificationPermission(app)));
            permsMap.put("access_fine_location", Boolean.valueOf(
                checkPermissionSafe(app, Manifest.permission.ACCESS_FINE_LOCATION)));
            permsMap.put("access_coarse_location", Boolean.valueOf(
                checkPermissionSafe(app, Manifest.permission.ACCESS_COARSE_LOCATION)));
            permsMap.put("camera", Boolean.valueOf(
                checkPermissionSafe(app, Manifest.permission.CAMERA)));
            if (Build.VERSION.SDK_INT >= 31) {
                permsMap.put("bluetooth_scan", Boolean.valueOf(
                    checkPermissionSafe(app, Manifest.permission.BLUETOOTH_SCAN)));
                permsMap.put("bluetooth_connect", Boolean.valueOf(
                    checkPermissionSafe(app, Manifest.permission.BLUETOOTH_CONNECT)));
            } else {
                permsMap.put("bluetooth_scan", Boolean.TRUE);
                permsMap.put("bluetooth_connect", Boolean.TRUE);
            }
            permsMap.put("write_settings", Boolean.valueOf(Settings.System.canWrite(app)));
        }
        root.put("permissions", permsMap);

        Map<String, Object> hw = new LinkedHashMap<>();
        if (app != null) {
            PackageManager pm = app.getPackageManager();
            if (pm != null) {
                hw.put("camera", Boolean.valueOf(pm.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)));
                hw.put("camera_flash", Boolean.valueOf(pm.hasSystemFeature(PackageManager.FEATURE_CAMERA_FLASH)));
                hw.put("location", Boolean.valueOf(pm.hasSystemFeature(PackageManager.FEATURE_LOCATION)));
                hw.put("wifi", Boolean.valueOf(pm.hasSystemFeature(PackageManager.FEATURE_WIFI)));
                hw.put("bluetooth", Boolean.valueOf(pm.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH)));
                hw.put("bluetooth_le", Boolean.valueOf(pm.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)));
                hw.put("nfc", Boolean.valueOf(pm.hasSystemFeature(PackageManager.FEATURE_NFC)));
                hw.put("consumer_ir", Boolean.valueOf(pm.hasSystemFeature(PackageManager.FEATURE_CONSUMER_IR)));
            }
            hw.put("vibrator", Boolean.valueOf(hasVibratorCompat(app)));
            hw.put("biometric", Boolean.valueOf(hasBiometricCompat(app)));
        }
        root.put("hardware", hw);
        return root;
    }

    private static Map<String, Object> buildDomainsMap(int packed) {
        Map<String, Object> domains = new LinkedHashMap<>();
        for (int d = 0; d < ApiBridgeLogic.DOMAIN_COUNT; d++) {
            int p = ApiBridgeLogic.unpackDomainPolicy(packed, d);
            Map<String, Object> dm = new LinkedHashMap<>();
            dm.put("id", Integer.valueOf(d));
            dm.put("policy", ApiBridgeLogic.policyName(p));
            dm.put("policy_code", Integer.valueOf(p));
            dm.put("privacy_sensitive", Boolean.valueOf(ApiBridgeLogic.isPrivacySensitiveDomain(d)));
            domains.put(ApiBridgeLogic.domainName(d), dm);
        }
        return domains;
    }

    /* ======================== FGS LEASE COORDINATION ======================== */

    FgsSnapshot getFgsSnapshot() {
        synchronized (lock) {
            int combined = 0;
            String lastLabel = "";
            for (FgsLeaseEntry e : fgsLeases.values()) {
                combined |= e.fgsTypeMask;
                if (e.label != null && !e.label.isEmpty()) {
                    lastLabel = e.label;
                }
            }
            return new FgsSnapshot(combined, lastLabel, fgsLeases.size());
        }
    }

    void onFgsTimeout() {
        List<ActiveCall> fgsCalls = new ArrayList<>();
        synchronized (lock) {
            for (FgsLeaseEntry e : fgsLeases.values()) {
                if (e.ownerCall != null && !fgsCalls.contains(e.ownerCall)) {
                    fgsCalls.add(e.ownerCall);
                }
            }
        }
        for (ActiveCall c : fgsCalls) {
            c.cancel(ApiBridgeLogic.ERR_TIMEOUT, "Foreground service timeout", true);
        }
    }

    private Closeable acquireFgsLeaseInternal(ActiveCall call, int fgsTypeMask, String label) {
        int safeMask = (fgsTypeMask != 0) ? fgsTypeMask : ApiCallContext.FGS_TYPE_SPECIAL_USE;
        String safeLabel = ApiBridgeLogic.sanitizeSingleLine(
            (label != null && !label.isEmpty()) ? label : call.method, 64);
        int leaseId;
        FgsSnapshot snap;
        synchronized (lock) {
            leaseId = nextFgsLeaseId++;
            fgsLeases.put(leaseId, new FgsLeaseEntry(leaseId, safeMask, safeLabel, call));
            snap = computeFgsSnapshotLocked();
        }
        ApiBridgeForegroundService.syncState(call.appCtx, snap.combinedMask, snap.label);
        broadcastStateChangedAsync();
        notifyStateListeners();

        final AtomicBoolean closed = new AtomicBoolean(false);
        Closeable handle = () -> {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            FgsSnapshot remaining;
            synchronized (lock) {
                fgsLeases.remove(leaseId);
                remaining = computeFgsSnapshotLocked();
            }
            if (remaining.leaseCount == 0) {
                ApiBridgeForegroundService.stop(call.appCtx);
            } else {
                ApiBridgeForegroundService.syncState(call.appCtx, remaining.combinedMask, remaining.label);
            }
            broadcastStateChangedAsync();
            notifyStateListeners();
        };
        call.trackLease(handle);
        return handle;
    }

    private FgsSnapshot computeFgsSnapshotLocked() {
        int combined = 0;
        String lastLabel = "";
        for (FgsLeaseEntry e : fgsLeases.values()) {
            combined |= e.fgsTypeMask;
            if (e.label != null && !e.label.isEmpty()) {
                lastLabel = e.label;
            }
        }
        return new FgsSnapshot(combined, lastLabel, fgsLeases.size());
    }

    /* ======================== BAL-SAFE ACTION UI COORDINATION ======================== */

    private void startActionUi(
            ActiveCall call,
            String actionKind,
            Map<String, Object> actionParams,
            ApiCallContext.ActionUiCallback callback) {
        if (callback == null) {
            return;
        }
        if (call.isCancelled() || call.isTerminated()) {
            submitWorkerQuietly(() -> callback.onActionCompleted(
                ApiBridgeLogic.ERR_CANCELLED, Collections.emptyMap()));
            return;
        }
        boolean hostForeground = call.isHostForeground();
        if (!hostForeground && !hasNotificationPermission(call.appCtx)) {
            submitWorkerQuietly(() -> callback.onActionCompleted(
                ApiBridgeLogic.ERR_BACKGROUND_RESTRICTED, Collections.emptyMap()));
            return;
        }

        byte[] rand = new byte[16];
        secureRandom.nextBytes(rand);
        String token = ApiPolicyStateLogic.formatHexToken(rand);
        int notifId = ACTION_NOTIF_ID_BASE + (Math.abs(actionNotifSeq.getAndIncrement()) % ACTION_NOTIF_ID_SPAN);
        long now = SystemClock.elapsedRealtime();

        PendingAction action = new PendingAction(
            token, actionKind, actionParams, call, callback, now, notifId);

        synchronized (lock) {
            pendingActions.put(token, action);
        }

        Runnable timeoutTask = () -> {
            if (action.claimed.get() || action.completed.get()) {
                return;
            }
            cancelPendingActionInternal(action, ApiBridgeLogic.ERR_TIMEOUT);
        };
        action.timeoutRunnable = timeoutTask;
        mainHandler.postDelayed(timeoutTask, ApiBridgeLogic.ACTION_TOKEN_TTL_MS);

        call.addCancelHook(() -> cancelPendingActionInternal(action, ApiBridgeLogic.ERR_CANCELLED));

        /* Always emit EVENT_ACTION_REQUIRED so foreground host can immediately trampoline. */
        Map<String, Object> evtData = new LinkedHashMap<>();
        evtData.put("action_token", token);
        evtData.put("action_kind", actionKind);
        evtData.put("component_package", ApiBridgeLogic.COMPANION_PACKAGE);
        evtData.put("component_class", ApiBridgeLogic.ACTION_ACTIVITY_CLASS);
        evtData.put("extra_key", ApiBridgeLogic.EXTRA_ACTION_TOKEN);
        evtData.put("ttl_ms", Long.valueOf(ApiBridgeLogic.ACTION_TOKEN_TTL_MS));
        Map<String, Object> evtEnvelope = new LinkedHashMap<>();
        evtEnvelope.put("event_type", Integer.valueOf(ApiBridgeLogic.EVENT_ACTION_REQUIRED));
        evtEnvelope.put("data", evtData);
        call.emitEvent(ApiBridgeLogic.EVENT_ACTION_REQUIRED, ApiBridgeLogic.toJson(evtEnvelope));

        if (!hostForeground) {
            postBackgroundActionNotification(call.appCtx, action);
        }
    }

    PendingAction claimAction(String token, ApiBridgeActionActivity activity) {
        if (!ApiBridgeLogic.isValidActionToken(token)) {
            return null;
        }
        PendingAction action;
        synchronized (lock) {
            action = pendingActions.get(token);
        }
        if (action == null) {
            return null;
        }
        long now = SystemClock.elapsedRealtime();
        if (ApiPolicyStateLogic.isTokenExpired(action.createdAtMs, now, ApiBridgeLogic.ACTION_TOKEN_TTL_MS)) {
            cancelPendingActionInternal(action, ApiBridgeLogic.ERR_TIMEOUT);
            return null;
        }
        if (action.completed.get() || action.call.isCancelled() || action.call.isTerminated()) {
            cancelPendingActionInternal(action, ApiBridgeLogic.ERR_CANCELLED);
            return null;
        }
        if (!action.claimed.compareAndSet(false, true)) {
            return null;
        }
        action.activityRef = new WeakReference<>(activity);
        Runnable tr = action.timeoutRunnable;
        if (tr != null) {
            mainHandler.removeCallbacks(tr);
        }
        if (action.notificationPosted) {
            cancelActionNotification(action.call.appCtx, action.notifId);
        }
        return action;
    }

    void completeAction(String token, int resultCode, Map<String, Object> resultData) {
        if (!ApiBridgeLogic.isValidActionToken(token)) {
            return;
        }
        PendingAction action;
        synchronized (lock) {
            action = pendingActions.remove(token);
        }
        if (action == null) {
            return;
        }
        finishPendingAction(action, resultCode, resultData);
    }

    void completeActionFromReceiver(String token, int resultCode, Map<String, Object> resultData) {
        if (!ApiBridgeLogic.isValidActionToken(token)) {
            return;
        }
        PendingAction action;
        synchronized (lock) {
            action = pendingActions.get(token);
            if (action != null && !action.claimed.get()) {
                pendingActions.remove(token);
            } else {
                action = null;
            }
        }
        if (action != null) {
            finishPendingAction(action, resultCode, resultData);
        }
    }

    private void cancelPendingActionInternal(PendingAction action, int resultCode) {
        if (action.completed.get()) {
            return;
        }
        synchronized (lock) {
            pendingActions.remove(action.token);
        }
        ApiBridgeActionActivity act = action.activityRef.get();
        if (act != null) {
            act.cancelFromHub();
        }
        finishPendingAction(action, resultCode, Collections.emptyMap());
    }

    private void finishPendingAction(
            PendingAction action, int resultCode, Map<String, Object> resultData) {
        if (!action.completed.compareAndSet(false, true)) {
            return;
        }
        Runnable tr = action.timeoutRunnable;
        if (tr != null) {
            mainHandler.removeCallbacks(tr);
        }
        if (action.notificationPosted) {
            cancelActionNotification(action.call.appCtx, action.notifId);
        }
        Map<String, Object> safeData = resultData != null ? resultData : Collections.emptyMap();
        submitWorkerQuietly(() -> {
            try {
                action.callback.onActionCompleted(resultCode, safeData);
            } catch (Throwable ignored) {
            }
        });
    }

    private void postBackgroundActionNotification(Context ctx, PendingAction action) {
        NotificationManager nm = ctx.getSystemService(NotificationManager.class);
        if (nm == null) {
            return;
        }
        NotificationChannel ch = new NotificationChannel(
            CHANNEL_ACTION_PROMPTS,
            ctx.getString(R.string.notif_channel_actions),
            NotificationManager.IMPORTANCE_HIGH);
        ch.setDescription(ctx.getString(R.string.notif_channel_actions_desc));
        nm.createNotificationChannel(ch);

        Intent openIntent = new Intent(ctx, ApiBridgeActionActivity.class);
        openIntent.putExtra(ApiBridgeLogic.EXTRA_ACTION_TOKEN, action.token);
        openIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS);
        PendingIntent contentPi = PendingIntent.getActivity(
            ctx,
            action.notifId,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        Intent denyIntent = new Intent(ctx, ApiNotifyActionReceiver.class);
        denyIntent.setAction(ApiNotifyActionReceiver.ACTION_UI_ACTION_CANCEL);
        denyIntent.putExtra(ApiNotifyActionReceiver.EXTRA_ACTION_TOKEN, action.token);
        PendingIntent denyPi = PendingIntent.getBroadcast(
            ctx,
            action.notifId + ACTION_NOTIF_ID_SPAN,
            denyIntent,
            PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        String title;
        String text;
        if ("confirm".equals(action.actionKind)) {
            title = ctx.getString(R.string.confirm_title);
            String m = ApiBridgeLogic.getJsonString(action.params, "method", action.call.method);
            text = ctx.getString(R.string.notif_action_confirm_text, m);
        } else {
            title = ctx.getString(R.string.notif_action_prompt_title);
            text = ctx.getString(R.string.notif_action_prompt_text, action.call.method);
        }

        Notification.Action cancelAct = new Notification.Action.Builder(
            Icon.createWithResource(ctx, R.drawable.ic_launcher_mono),
            ctx.getString(R.string.action_deny),
            denyPi).build();

        Notification notif = new Notification.Builder(ctx, CHANNEL_ACTION_PROMPTS)
            .setSmallIcon(R.drawable.ic_launcher_mono)
            .setContentTitle(title)
            .setContentText(text)
            .setCategory(Notification.CATEGORY_PROMO)
            .setAutoCancel(true)
            .setTimeoutAfter(ApiBridgeLogic.ACTION_TOKEN_TTL_MS)
            .setContentIntent(contentPi)
            .setDeleteIntent(denyPi)
            .addAction(cancelAct)
            .build();

        try {
            nm.notify(TAG_ACTION_NOTIFY, action.notifId, notif);
            action.notificationPosted = true;
        } catch (SecurityException ignored) {
        }
    }

    private void cancelActionNotification(Context ctx, int notifId) {
        try {
            NotificationManager nm = ctx.getSystemService(NotificationManager.class);
            if (nm != null) {
                nm.cancel(TAG_ACTION_NOTIFY, notifId);
            }
        } catch (Throwable ignored) {
        }
    }

    /* ======================== USER NOTIFICATION REGISTRY ======================== */

    void registerUserNotification(TrackedNotification meta, ActiveCall waiterCall) {
        synchronized (lock) {
            userNotifications.put(meta.id, meta);
            if (waiterCall != null) {
                notificationWaiters.put(meta.id, waiterCall);
            }
        }
        if (waiterCall != null) {
            waiterCall.addCancelHook(() -> {
                synchronized (lock) {
                    if (notificationWaiters.get(meta.id) == waiterCall) {
                        notificationWaiters.remove(meta.id);
                    }
                }
            });
        }
    }

    TrackedNotification unregisterUserNotification(String id) {
        ActiveCall waiter;
        TrackedNotification removed;
        synchronized (lock) {
            removed = userNotifications.remove(id);
            waiter = notificationWaiters.remove(id);
        }
        if (waiter != null && !waiter.isTerminated()) {
            Map<String, Object> res = new LinkedHashMap<>();
            res.put("event", "removed");
            res.put("id", id);
            waiter.succeedData(res);
        }
        return removed;
    }

    List<TrackedNotification> listUserNotifications() {
        synchronized (lock) {
            return new ArrayList<>(userNotifications.values());
        }
    }

    List<TrackedNotification> clearAllUserNotifications() {
        List<TrackedNotification> all;
        List<ActiveCall> waiters;
        synchronized (lock) {
            all = new ArrayList<>(userNotifications.values());
            userNotifications.clear();
            waiters = new ArrayList<>(notificationWaiters.values());
            notificationWaiters.clear();
        }
        for (ActiveCall w : waiters) {
            if (!w.isTerminated()) {
                w.fail(ApiBridgeLogic.ERR_CANCELLED, "Notification cleared");
            }
        }
        return all;
    }

    void pruneUserNotifications(Set<Integer> activeAndroidNotifIds) {
        if (activeAndroidNotifIds == null) return;
        synchronized (lock) {
            Iterator<Map.Entry<String, TrackedNotification>> it = userNotifications.entrySet().iterator();
            while (it.hasNext()) {
                TrackedNotification tn = it.next().getValue();
                if (!activeAndroidNotifIds.contains(Integer.valueOf(tn.notifId))) {
                    it.remove();
                    notificationWaiters.remove(tn.id);
                }
            }
        }
    }

    void onNotificationEvent(String id, String eventType, int buttonIndex, String actionTag) {
        if (id == null || id.isEmpty()) return;
        ActiveCall waiter;
        synchronized (lock) {
            if ("dismiss".equals(eventType)) {
                userNotifications.remove(id);
                waiter = notificationWaiters.remove(id);
            } else {
                waiter = notificationWaiters.remove(id);
            }
        }
        if (waiter != null && !waiter.isTerminated()) {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("event", eventType);
            data.put("id", id);
            if (buttonIndex >= 0) {
                data.put("button_index", Integer.valueOf(buttonIndex));
            }
            if (actionTag != null && !actionTag.isEmpty()) {
                data.put("action", actionTag);
            }
            waiter.succeedData(data);
        }
    }

    /* ======================== ACTIVE CALL IMPLEMENTATION ======================== */

    final class ActiveCall implements ApiCallContext {
        final Context appCtx;
        final SessionEntry session;
        final long callKey;
        final int sessionToken;
        final int callId;
        final int invokeFlags;
        final String method;
        final int domain;
        final String rawJsonArgs;
        final Map<String, Object> args;
        final long startedElapsedMs;

        private final AtomicReference<ParcelFileDescriptor> inPfdRef;
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private final AtomicBoolean completed = new AtomicBoolean(false);
        private final Object callLock = new Object();
        private boolean terminated = false;
        private final List<Runnable> cancelHooks = new ArrayList<>();
        private final List<Closeable> leases = new ArrayList<>();
        private final List<File> tempFiles = new ArrayList<>();

        ActiveCall(
                Context appCtx,
                SessionEntry session,
                long callKey,
                int sessionToken,
                int callId,
                int invokeFlags,
                String method,
                int domain,
                String rawJsonArgs,
                Map<String, Object> args,
                ParcelFileDescriptor inPfd) {
            this.appCtx = appCtx;
            this.session = session;
            this.callKey = callKey;
            this.sessionToken = sessionToken;
            this.callId = callId;
            this.invokeFlags = invokeFlags;
            this.method = method;
            this.domain = domain;
            this.rawJsonArgs = rawJsonArgs;
            this.args = Collections.unmodifiableMap(new LinkedHashMap<>(args));
            this.inPfdRef = new AtomicReference<>(inPfd);
            this.startedElapsedMs = SystemClock.elapsedRealtime();
        }

        boolean isTerminated() {
            synchronized (callLock) {
                return terminated;
            }
        }

        void trackLease(Closeable lease) {
            if (lease == null) return;
            boolean closeNow = false;
            synchronized (callLock) {
                if (terminated) {
                    closeNow = true;
                } else {
                    leases.add(lease);
                }
            }
            if (closeNow) {
                ApiBridgeProtocol.closeQuietly(lease);
            }
        }

        @Override
        public Context appContext() {
            return appCtx;
        }

        @Override
        public int sessionToken() {
            return sessionToken;
        }

        @Override
        public int callId() {
            return callId;
        }

        @Override
        public int invokeFlags() {
            return invokeFlags;
        }

        @Override
        public boolean isHostForeground() {
            return (invokeFlags & ApiBridgeLogic.INVOKE_FLAG_HOST_FOREGROUND) != 0;
        }

        @Override
        public boolean isStreaming() {
            return (invokeFlags & ApiBridgeLogic.INVOKE_FLAG_STREAM) != 0;
        }

        @Override
        public String method() {
            return method;
        }

        @Override
        public String rawJsonArgs() {
            return rawJsonArgs;
        }

        @Override
        public Map<String, Object> args() {
            return args;
        }

        @Override
        public ParcelFileDescriptor takeInputFd() {
            return inPfdRef.getAndSet(null);
        }

        @Override
        public boolean isCancelled() {
            return cancelled.get();
        }

        @Override
        public void addCancelHook(Runnable hook) {
            if (hook == null) return;
            boolean runNow = false;
            synchronized (callLock) {
                if (terminated) {
                    runNow = true;
                } else {
                    cancelHooks.add(hook);
                }
            }
            if (runNow) {
                runQuietly(hook);
            }
        }

        @Override
        public boolean hasPermission(String androidPermission) {
            return checkPermissionSafe(appCtx, androidPermission);
        }

        @Override
        public Handler mainHandler() {
            return mainHandler;
        }

        @Override
        public Executor workerExecutor() {
            return workerExecutor;
        }

        @Override
        public Closeable acquireResourceLease(String resourceKey, long timeoutMs) {
            if (resourceKey == null || resourceKey.isEmpty() || isCancelled() || isTerminated()) {
                return null;
            }
            FairResourceGate gate = resourceGates.computeIfAbsent(resourceKey, k -> new FairResourceGate());
            if (!gate.tryAcquire(this, Math.max(0L, timeoutMs))) {
                return null;
            }
            final AtomicBoolean released = new AtomicBoolean(false);
            Closeable lease = () -> {
                if (released.compareAndSet(false, true)) {
                    gate.release();
                }
            };
            if (isCancelled() || isTerminated()) {
                ApiBridgeProtocol.closeQuietly(lease);
                return null;
            }
            trackLease(lease);
            return lease;
        }

        @Override
        public Closeable acquireForegroundLease(int fgsTypeMask, String label) {
            if (isCancelled() || isTerminated()) {
                return () -> {};
            }
            return acquireFgsLeaseInternal(this, fgsTypeMask, label);
        }

        @Override
        public File createTempCacheFile(String prefix, String suffix) throws IOException {
            File tmpDir = new File(appCtx.getCacheDir(), "tmp");
            if (!tmpDir.exists() && !tmpDir.mkdirs() && !tmpDir.isDirectory()) {
                throw new IOException("Failed to create temp cache directory");
            }
            try {
                Os.chmod(tmpDir.getPath(), 0700);
            } catch (Throwable ignored) {
            }
            String safePrefix = sanitizeFileToken(prefix, "api_", 24);
            String safeSuffix = sanitizeFileToken(suffix, ".tmp", 16);
            byte[] rand = new byte[16];
            secureRandom.nextBytes(rand);
            String name = safePrefix + ApiPolicyStateLogic.formatHexToken(rand) + safeSuffix;
            File out = new File(tmpDir, name);
            if (!out.createNewFile()) {
                throw new IOException("Temp file collision");
            }
            try {
                Os.chmod(out.getPath(), 0600);
            } catch (Throwable ignored) {
            }
            boolean deleteNow = false;
            synchronized (callLock) {
                if (terminated) {
                    deleteNow = true;
                } else {
                    tempFiles.add(out);
                }
            }
            if (deleteNow) {
                out.delete();
                throw new IOException("Call already terminated");
            }
            return out;
        }

        @Override
        public void requestActionUi(
                String actionKind,
                Map<String, Object> actionParams,
                ActionUiCallback callback) {
            startActionUi(this, actionKind, actionParams, callback);
        }

        @Override
        public void emitEvent(int eventType, String jsonPayload) {
            if (completed.get() || cancelled.get() || session.closed.get()) {
                return;
            }
            try {
                session.proxy.sendEvent(
                    sessionToken,
                    callId,
                    eventType,
                    jsonPayload != null ? jsonPayload : "{}");
            } catch (RemoteException dead) {
                closeSessionInternal(session, false);
            }
        }

        @Override
        public void emitDataEvent(Map<String, Object> data) {
            Map<String, Object> env = new LinkedHashMap<>();
            env.put("event_type", Integer.valueOf(ApiBridgeLogic.EVENT_DATA));
            env.put("data", data != null ? data : Collections.emptyMap());
            emitEvent(ApiBridgeLogic.EVENT_DATA, ApiBridgeLogic.toJson(env));
        }

        @Override
        public void succeedData(Map<String, Object> data) {
            succeedData(data, null);
        }

        @Override
        public void succeedData(Map<String, Object> data, ParcelFileDescriptor outPfd) {
            Map<String, Object> env = new LinkedHashMap<>();
            env.put("ok", Boolean.TRUE);
            env.put("code", Integer.valueOf(ApiBridgeLogic.RESULT_OK));
            env.put("data", data != null ? data : Collections.emptyMap());
            succeedJson(ApiBridgeLogic.toJson(env), outPfd);
        }

        @Override
        public void succeedJson(String jsonPayload, ParcelFileDescriptor outPfd) {
            completeInternal(
                ApiBridgeLogic.RESULT_OK,
                jsonPayload != null ? jsonPayload : "{}",
                outPfd,
                true,
                "");
        }

        @Override
        public void fail(int resultCode, String message) {
            int errCode = (resultCode == ApiBridgeLogic.RESULT_OK)
                ? ApiBridgeLogic.ERR_INTERNAL
                : resultCode;
            completeInternal(
                errCode,
                ApiBridgeLogic.buildErrorJson(errCode, message),
                null,
                true,
                message != null ? message : ApiBridgeLogic.resultCodeName(errCode));
        }

        void cancel(int resultCode, String message, boolean sendCallback) {
            cancelled.set(true);
            completeInternal(
                resultCode,
                ApiBridgeLogic.buildErrorJson(resultCode, message),
                null,
                sendCallback,
                message != null ? message : ApiBridgeLogic.resultCodeName(resultCode));
        }

        private void completeInternal(
                int resultCode,
                String jsonPayload,
                ParcelFileDescriptor outPfd,
                boolean sendCallback,
                String auditDetail) {
            if (!completed.compareAndSet(false, true)) {
                ApiBridgeProtocol.closeQuietly(outPfd);
                return;
            }
            long durationMs = Math.max(0L, SystemClock.elapsedRealtime() - startedElapsedMs);
            synchronized (lock) {
                activeCalls.remove(callKey);
                auditBuffer.record(
                    System.currentTimeMillis(),
                    method,
                    domain,
                    resultCode,
                    durationMs,
                    auditDetail);
            }

            /* Deliver Binder callback strictly outside leaf lock; outPfd closed unconditionally. */
            if (sendCallback && !session.closed.get()) {
                try {
                    session.proxy.sendResult(sessionToken, callId, resultCode, jsonPayload, outPfd);
                } catch (RemoteException dead) {
                    closeSessionInternal(session, false);
                }
            } else {
                ApiBridgeProtocol.closeQuietly(outPfd);
            }

            cleanupResources();
            broadcastStateChangedAsync();
            notifyStateListeners();
        }

        private void cleanupResources() {
            ApiBridgeProtocol.closeQuietly(inPfdRef.getAndSet(null));
            List<Runnable> hooksCopy;
            List<Closeable> leasesCopy;
            List<File> tmpCopy;
            synchronized (callLock) {
                terminated = true;
                hooksCopy = new ArrayList<>(cancelHooks);
                cancelHooks.clear();
                leasesCopy = new ArrayList<>(leases);
                leases.clear();
                tmpCopy = new ArrayList<>(tempFiles);
                tempFiles.clear();
            }
            /* Run cancel hooks in LIFO order outside any lock. */
            for (int i = hooksCopy.size() - 1; i >= 0; i--) {
                runQuietly(hooksCopy.get(i));
            }
            for (int i = leasesCopy.size() - 1; i >= 0; i--) {
                ApiBridgeProtocol.closeQuietly(leasesCopy.get(i));
            }
            for (File f : tmpCopy) {
                try {
                    if (f != null && f.exists()) {
                        f.delete();
                    }
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /* ======================== INTERNAL HELPERS ======================== */

    private int buildStatusFlagsLocked() {
        return ApiBridgeLogic.packStatusFlags(
            true, globalEnabled, !fgsLeases.isEmpty(), activeCalls.size());
    }

    private int allocateSessionTokenLocked() {
        for (int tries = 0; tries < 1024; tries++) {
            int candidate = nextSessionToken++;
            if (nextSessionToken <= 0) {
                nextSessionToken = 1;
            }
            if (candidate > 0 && !sessions.containsKey(candidate)) {
                return candidate;
            }
        }
        return Math.max(1, nextSessionToken++);
    }

    private void broadcastStateChangedAsync() {
        try {
            notifyExecutor.execute(this::broadcastStateChangedNow);
        } catch (RejectedExecutionException ignored) {
        }
    }

    private void broadcastStateChangedNow() {
        List<SessionEntry> targets;
        int sf;
        int pol;
        synchronized (lock) {
            if (sessions.isEmpty()) {
                return;
            }
            targets = new ArrayList<>(sessions.values());
            sf = buildStatusFlagsLocked();
            pol = domainPolicyPacked;
        }
        for (SessionEntry s : targets) {
            if (s.closed.get()) continue;
            try {
                s.proxy.sendStateChanged(s.token, sf, pol);
            } catch (RemoteException dead) {
                closeSessionInternal(s, false);
            }
        }
    }

    private void recordAudit(String method, int domain, int resultCode, long durationMs, String detail) {
        synchronized (lock) {
            auditBuffer.record(
                System.currentTimeMillis(), method, domain, resultCode, durationMs, detail);
        }
        notifyStateListeners();
    }

    private void submitWorkerQuietly(Runnable task) {
        try {
            workerExecutor.execute(task);
        } catch (RejectedExecutionException ignored) {
        }
    }

    private static long makeCallKey(int sessionToken, int callId) {
        return (((long) sessionToken) << 32) | (callId & 0xFFFFFFFFL);
    }

    private static void unlinkQuietly(IBinder binder, IBinder.DeathRecipient dr) {
        if (binder == null || dr == null) return;
        try {
            binder.unlinkToDeath(dr, 0);
        } catch (RuntimeException ignored) {
        }
    }

    private static void runQuietly(Runnable r) {
        if (r == null) return;
        try {
            r.run();
        } catch (Throwable ignored) {
        }
    }

    private static boolean checkPermissionSafe(Context ctx, String permission) {
        if (ctx == null || permission == null || permission.isEmpty()) {
            return false;
        }
        if (Manifest.permission.WRITE_SETTINGS.equals(permission)) {
            return Settings.System.canWrite(ctx);
        }
        try {
            return ctx.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable ignored) {
            return false;
        }
    }

    static boolean hasNotificationPermission(Context ctx) {
        if (ctx == null) return false;
        if (Build.VERSION.SDK_INT >= 33) {
            if (!checkPermissionSafe(ctx, Manifest.permission.POST_NOTIFICATIONS)) {
                return false;
            }
        }
        NotificationManager nm = ctx.getSystemService(NotificationManager.class);
        return nm == null || nm.areNotificationsEnabled();
    }

    static boolean hasVibratorCompat(Context ctx) {
        if (ctx == null) return false;
        Vibrator v = getVibratorCompat(ctx);
        return v != null && v.hasVibrator();
    }

    static Vibrator getVibratorCompat(Context ctx) {
        if (ctx == null) return null;
        if (Build.VERSION.SDK_INT >= 31) {
            VibratorManager vm = ctx.getSystemService(VibratorManager.class);
            return vm != null ? vm.getDefaultVibrator() : null;
        }
        return getVibratorLegacy(ctx);
    }

    @SuppressWarnings("deprecation")
    private static Vibrator getVibratorLegacy(Context ctx) {
        return (Vibrator) ctx.getSystemService(Context.VIBRATOR_SERVICE);
    }

    static boolean hasBiometricCompat(Context ctx) {
        if (ctx == null) return false;
        BiometricManager bm = ctx.getSystemService(BiometricManager.class);
        if (bm == null) return false;
        int res;
        if (Build.VERSION.SDK_INT >= 30) {
            res = bm.canAuthenticate(
                BiometricManager.Authenticators.BIOMETRIC_WEAK
                    | BiometricManager.Authenticators.DEVICE_CREDENTIAL);
        } else {
            res = canAuthenticateLegacy(bm);
        }
        return res == BiometricManager.BIOMETRIC_SUCCESS;
    }

    @SuppressWarnings("deprecation")
    private static int canAuthenticateLegacy(BiometricManager bm) {
        return bm.canAuthenticate();
    }

    private static String summarizeArgsForConfirm(Map<String, Object> args) {
        if (args == null || args.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        int count = 0;
        for (Map.Entry<String, Object> e : args.entrySet()) {
            if (count >= 4) {
                sb.append(", ...");
                break;
            }
            String k = e.getKey();
            if (k == null) continue;
            if (count > 0) sb.append(", ");
            sb.append(ApiBridgeLogic.sanitizeSingleLine(k, 24)).append('=');
            Object v = e.getValue();
            if ("password".equalsIgnoreCase(k) || "secret".equalsIgnoreCase(k) || "token".equalsIgnoreCase(k)) {
                sb.append("***");
            } else {
                sb.append(ApiBridgeLogic.sanitizeSingleLine(String.valueOf(v), 32));
            }
            count++;
        }
        return ApiBridgeLogic.sanitizeSingleLine(sb.toString(), 120);
    }

    private static String sanitizeFileToken(String raw, String fallback, int maxLen) {
        if (raw == null || raw.isEmpty()) return fallback;
        StringBuilder sb = new StringBuilder(Math.min(raw.length(), maxLen));
        for (int i = 0; i < raw.length() && sb.length() < maxLen; i++) {
            char c = raw.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '_' || c == '-' || c == '.') {
                sb.append(c);
            }
        }
        return sb.length() > 0 ? sb.toString() : fallback;
    }

    private static void sweepTempCacheDir(Context ctx) {
        try {
            File tmpDir = new File(ctx.getCacheDir(), "tmp");
            File[] files = tmpDir.listFiles();
            if (files == null) return;
            long cutoff = System.currentTimeMillis() - TEMP_FILE_SWEEP_AGE_MS;
            for (File f : files) {
                if (f.isFile() && f.lastModified() < cutoff) {
                    f.delete();
                }
            }
        } catch (Throwable ignored) {
        }
    }
}
