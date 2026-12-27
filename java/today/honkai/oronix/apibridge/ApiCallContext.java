package today.honkai.oronix.apibridge;

import android.content.Context;
import android.os.Handler;
import android.os.ParcelFileDescriptor;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.util.Map;
import java.util.concurrent.Executor;

/**
 * Per-invocation execution context handed by {@link ApiBridgeHub} to domain {@link ApiHandler}s.
 *
 * All completion, event, lease, and action-UI methods are thread-safe and idempotent.
 */
public interface ApiCallContext {
    int FGS_TYPE_SPECIAL_USE = 1 << 0;
    int FGS_TYPE_LOCATION = 1 << 1;
    int FGS_TYPE_CAMERA = 1 << 2;

    /** Shared hardware mutex keys preventing conflicting exclusive operations. */
    String LEASE_CAMERA_TORCH = "camera_torch";
    String LEASE_DIALOG_UI = "dialog_ui";
    String LEASE_BIOMETRIC = "biometric";
    String LEASE_TTS = "tts";
    String LEASE_VIBRATE = "vibrate";
    String LEASE_BT_SCAN = "bt_scan";

    interface ActionUiCallback {
        /**
         * Invoked when the user finishes or cancels the BAL-safe trampoline UI action,
         * or when the action times out / is cancelled.
         */
        void onActionCompleted(int resultCode, Map<String, Object> resultData);
    }

    Context appContext();

    int sessionToken();

    int callId();

    int invokeFlags();

    boolean isHostForeground();

    boolean isStreaming();

    String method();

    String rawJsonArgs();

    Map<String, Object> args();

    /**
     * Takes ownership of the optional input {@link ParcelFileDescriptor} sent by the caller.
     * Subsequent calls return {@code null}. If never taken, {@link ApiBridgeHub} closes it
     * automatically when the invocation finishes.
     */
    ParcelFileDescriptor takeInputFd();

    boolean isCancelled();

    /**
     * Registers a cleanup hook invoked once on cancellation or termination. If the call is
     * already cancelled, {@code hook.run()} executes immediately.
     */
    void addCancelHook(Runnable hook);

    boolean hasPermission(String androidPermission);

    Handler mainHandler();

    Executor workerExecutor();

    /**
     * Acquires an exclusive short-lived hardware/UI lease identified by {@code resourceKey},
     * waiting up to {@code timeoutMs} (0 for non-blocking). Returns {@code null} if busy,
     * timed out, or cancelled. Returned lease is also auto-closed on call completion.
     */
    Closeable acquireResourceLease(String resourceKey, long timeoutMs);

    /**
     * Requests a foreground service lease (displaying an active hardware indicator + Stop
     * action on Android 14/15). Returns a {@link Closeable} lease (never null, best-effort)
     * that is also auto-closed on call completion.
     */
    Closeable acquireForegroundLease(int fgsTypeMask, String label);

    /**
     * Creates a private {@code 0600} temporary file in the companion cache directory for
     * staging binary output (e.g., Camera2 JPEG capture) before passing a duplicated FD back.
     */
    File createTempCacheFile(String prefix, String suffix) throws IOException;

    /**
     * Triggers a BAL-safe UI action (dialog / share / biometric / confirm / permission prompt)
     * via {@link ApiBridgeActionActivity}. Emits {@code EVENT_ACTION_REQUIRED} with a 128-bit
     * single-use {@code actionToken} when host is foreground, or posts an actionable notification
     * when backgrounded.
     */
    void requestActionUi(String actionKind, Map<String, Object> actionParams, ActionUiCallback callback);

    void emitEvent(int eventType, String jsonPayload);

    void emitDataEvent(Map<String, Object> data);

    void succeedData(Map<String, Object> data);

    void succeedData(Map<String, Object> data, ParcelFileDescriptor outPfd);

    void succeedJson(String jsonPayload, ParcelFileDescriptor outPfd);

    void fail(int resultCode, String message);
}
