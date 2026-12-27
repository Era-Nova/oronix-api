package today.honkai.oronix.apibridge;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.service.notification.StatusBarNotification;
import android.widget.Toast;
import java.io.Closeable;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import today.honkai.oronix.api.ApiBridgeLogic;
import today.honkai.oronix.api.ApiPolicyStateLogic;
import today.honkai.oronix.api.R;

/**
 * Domain 1 ({@code ui}) API handlers: toast, notify.post, notify.remove, notify.list,
 * dialog, share, clipboard.get, clipboard.set, and biometric.
 */
final class UiApiHandlers {
    private static final String TAG_USER_NOTIFY = "oronix_api_user";
    private static final String CHANNEL_USER_PREFIX = "apibridge_user_";
    private static final int MAX_BUTTONS = 3;
    private static final int MAX_CLIPBOARD_RETURN_CHARS = ApiBridgeLogic.MAX_JSON_BYTES - 2048;

    private static final Set<String> SUPPORTED_DIALOG_WIDGETS = Collections.unmodifiableSet(
        new HashSet<>(Arrays.asList("confirm", "text", "radio", "checkbox", "spinner", "sheet", "date", "time")));

    private static final AtomicInteger AUTO_NOTIFY_SEQ = new AtomicInteger(1);

    private UiApiHandlers() {}

    static void register(ApiHandlerRegistry reg) {
        List<String> none = Collections.emptyList();
        List<String> postNotifPerm = (Build.VERSION.SDK_INT >= 33)
            ? Collections.singletonList(Manifest.permission.POST_NOTIFICATIONS)
            : none;

        reg.register(ApiBridgeLogic.METHOD_UI_TOAST, ApiBridgeLogic.DOMAIN_UI, false, none,
            UiApiHandlers::handleToast);
        reg.register(ApiBridgeLogic.METHOD_UI_NOTIFY_POST, ApiBridgeLogic.DOMAIN_UI, false, postNotifPerm,
            UiApiHandlers::handleNotifyPost);
        reg.register(ApiBridgeLogic.METHOD_UI_NOTIFY_REMOVE, ApiBridgeLogic.DOMAIN_UI, false, none,
            UiApiHandlers::handleNotifyRemove);
        reg.register(ApiBridgeLogic.METHOD_UI_NOTIFY_LIST, ApiBridgeLogic.DOMAIN_UI, false, none,
            UiApiHandlers::handleNotifyList);
        reg.register(ApiBridgeLogic.METHOD_UI_DIALOG, ApiBridgeLogic.DOMAIN_UI, false, none,
            UiApiHandlers::handleDialog);
        reg.register(ApiBridgeLogic.METHOD_UI_SHARE, ApiBridgeLogic.DOMAIN_UI, false, none,
            UiApiHandlers::handleShare);
        reg.register(ApiBridgeLogic.METHOD_UI_CLIPBOARD_GET, ApiBridgeLogic.DOMAIN_UI, false, none,
            UiApiHandlers::handleClipboardGet);
        reg.register(ApiBridgeLogic.METHOD_UI_CLIPBOARD_SET, ApiBridgeLogic.DOMAIN_UI, false, none,
            UiApiHandlers::handleClipboardSet);
        reg.register(ApiBridgeLogic.METHOD_UI_BIOMETRIC, ApiBridgeLogic.DOMAIN_UI, false, none,
            UiApiHandlers::handleBiometric);
    }

    /* ======================== 1. ui.toast ======================== */

    private static void handleToast(ApiCallContext ctx) {
        Map<String, Object> args = ctx.args();
        String text = ApiBridgeLogic.getJsonString(args, "text", null);
        if (text == null) {
            text = ApiBridgeLogic.getJsonString(args, "message", null);
        }
        if (text == null || text.isEmpty()) {
            ctx.fail(ApiBridgeLogic.ERR_INVALID_ARGS, "Non-empty 'text' is required");
            return;
        }
        boolean isShort = ApiBridgeLogic.getJsonBoolean(args, "short", false);
        String durStr = ApiBridgeLogic.getJsonString(args, "duration", null);
        if (durStr != null) {
            isShort = "short".equalsIgnoreCase(durStr.trim());
        }
        final String msg = text;
        final int toastLen = isShort ? Toast.LENGTH_SHORT : Toast.LENGTH_LONG;
        final String durName = isShort ? "short" : "long";

        ctx.mainHandler().post(() -> {
            if (ctx.isCancelled()) return;
            Toast.makeText(ctx.appContext(), msg, toastLen).show();
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("shown", Boolean.TRUE);
            out.put("duration", durName);
            ctx.succeedData(out);
        });
    }

    /* ======================== 2. ui.notify.post ======================== */

    private static void handleNotifyPost(ApiCallContext ctx) {
        Context app = ctx.appContext();
        if (Build.VERSION.SDK_INT >= 33 && !ctx.hasPermission(Manifest.permission.POST_NOTIFICATIONS)) {
            ctx.fail(ApiBridgeLogic.ERR_NO_PERMISSION, "POST_NOTIFICATIONS permission not granted");
            return;
        }
        NotificationManager nm = app.getSystemService(NotificationManager.class);
        if (nm == null) {
            ctx.fail(ApiBridgeLogic.ERR_UNSUPPORTED, "NotificationManager unavailable");
            return;
        }

        Map<String, Object> args = ctx.args();
        String idStr = extractNotificationId(args);
        if (idStr == null || idStr.isEmpty()) {
            idStr = "notif_" + AUTO_NOTIFY_SEQ.getAndIncrement();
        }
        int notifId = ApiPolicyStateLogic.deriveUserNotificationId(idStr);

        String title = ApiBridgeLogic.getJsonString(args, "title", app.getString(R.string.app_name));
        String content = ApiBridgeLogic.getJsonString(args, "content", null);
        if (content == null) {
            content = ApiBridgeLogic.getJsonString(args, "text", "");
        }
        String priority = ApiPolicyStateLogic.normalizeNotifyPriority(
            ApiBridgeLogic.getJsonString(args, "priority", "default"));
        boolean ongoing = ApiBridgeLogic.getJsonBoolean(args, "ongoing", false);
        boolean alertOnce = ApiBridgeLogic.getJsonBoolean(args, "alert_once", false);
        String group = ApiBridgeLogic.getJsonString(args, "group", "");
        boolean waitForAction = ApiBridgeLogic.getJsonBoolean(args, "wait_for_action", false);

        String channelId = ensureUserNotifyChannel(app, nm, priority);

        Intent tapIntent = new Intent(app, ApiNotifyActionReceiver.class);
        tapIntent.setAction(ApiNotifyActionReceiver.ACTION_NOTIFY_TAP);
        tapIntent.putExtra(ApiNotifyActionReceiver.EXTRA_NOTIFY_ID, idStr);
        tapIntent.putExtra(ApiNotifyActionReceiver.EXTRA_ACTION_TAG,
            ApiBridgeLogic.getJsonString(args, "action", ""));
        PendingIntent tapPi = PendingIntent.getBroadcast(
            app,
            notifId * 8,
            tapIntent,
            PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        Intent dismissIntent = new Intent(app, ApiNotifyActionReceiver.class);
        dismissIntent.setAction(ApiNotifyActionReceiver.ACTION_NOTIFY_DISMISS);
        dismissIntent.putExtra(ApiNotifyActionReceiver.EXTRA_NOTIFY_ID, idStr);
        PendingIntent dismissPi = PendingIntent.getBroadcast(
            app,
            notifId * 8 + 1,
            dismissIntent,
            PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        Notification.Builder nb = new Notification.Builder(app, channelId)
            .setSmallIcon(R.drawable.ic_launcher_mono)
            .setContentTitle(title)
            .setContentText(content)
            .setOngoing(ongoing)
            .setOnlyAlertOnce(alertOnce)
            .setAutoCancel(!ongoing)
            .setContentIntent(tapPi)
            .setDeleteIntent(dismissPi);

        if (content.length() > 48 || content.indexOf('\n') >= 0) {
            nb.setStyle(new Notification.BigTextStyle().bigText(content));
        }
        if (!group.isEmpty()) {
            nb.setGroup(group);
        }

        if (args.containsKey("progress") || ApiBridgeLogic.getJsonBoolean(args, "progress_indeterminate", false)) {
            int max = Math.max(1, ApiBridgeLogic.getJsonInt(args, "progress_max", 100));
            int cur = Math.max(0, Math.min(max, ApiBridgeLogic.getJsonInt(args, "progress", 0)));
            boolean indet = ApiBridgeLogic.getJsonBoolean(args, "progress_indeterminate", false);
            nb.setProgress(max, cur, indet);
        }

        List<NotifyButtonSpec> buttons = parseButtons(args);
        for (int i = 0; i < buttons.size() && i < MAX_BUTTONS; i++) {
            NotifyButtonSpec spec = buttons.get(i);
            Intent btnIntent = new Intent(app, ApiNotifyActionReceiver.class);
            btnIntent.setAction(ApiNotifyActionReceiver.ACTION_NOTIFY_BUTTON);
            btnIntent.putExtra(ApiNotifyActionReceiver.EXTRA_NOTIFY_ID, idStr);
            btnIntent.putExtra(ApiNotifyActionReceiver.EXTRA_BUTTON_INDEX, i + 1);
            btnIntent.putExtra(ApiNotifyActionReceiver.EXTRA_ACTION_TAG, spec.actionTag);
            PendingIntent btnPi = PendingIntent.getBroadcast(
                app,
                notifId * 8 + 2 + i,
                btnIntent,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            Notification.Action act = new Notification.Action.Builder(
                Icon.createWithResource(app, R.drawable.ic_launcher_mono),
                spec.label,
                btnPi).build();
            nb.addAction(act);
        }

        long nowMs = System.currentTimeMillis();
        ApiBridgeHub.TrackedNotification meta = new ApiBridgeHub.TrackedNotification(
            idStr, notifId, title, content, group, ongoing, nowMs);

        ApiBridgeHub.ActiveCall waiter = (waitForAction && ctx instanceof ApiBridgeHub.ActiveCall)
            ? (ApiBridgeHub.ActiveCall) ctx
            : null;
        ApiBridgeHub.getInstance().registerUserNotification(meta, waiter);

        try {
            nm.notify(TAG_USER_NOTIFY, notifId, nb.build());
        } catch (SecurityException sec) {
            ApiBridgeHub.getInstance().unregisterUserNotification(idStr);
            ctx.fail(ApiBridgeLogic.ERR_NO_PERMISSION, "Failed to post notification: " + sec.getMessage());
            return;
        }

        if (waiter == null) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("id", idStr);
            out.put("posted", Boolean.TRUE);
            ctx.succeedData(out);
        }
    }

    private static final class NotifyButtonSpec {
        final String label;
        final String actionTag;

        NotifyButtonSpec(String label, String actionTag) {
            this.label = label;
            this.actionTag = actionTag;
        }
    }

    private static List<NotifyButtonSpec> parseButtons(Map<String, Object> args) {
        List<NotifyButtonSpec> out = new ArrayList<>();
        Object rawButtons = args.get("buttons");
        if (rawButtons instanceof List<?>) {
            for (Object item : (List<?>) rawButtons) {
                if (out.size() >= MAX_BUTTONS) break;
                if (item instanceof String) {
                    String s = ((String) item).trim();
                    if (!s.isEmpty()) {
                        out.add(new NotifyButtonSpec(s, s));
                    }
                } else if (item instanceof Map<?, ?>) {
                    Map<?, ?> m = (Map<?, ?>) item;
                    Object lblObj = m.get("label") != null ? m.get("label") : m.get("title");
                    Object actObj = m.get("action") != null ? m.get("action") : m.get("tag");
                    if (lblObj instanceof String && !((String) lblObj).trim().isEmpty()) {
                        String lbl = ((String) lblObj).trim();
                        String act = (actObj instanceof String) ? ((String) actObj).trim() : lbl;
                        out.add(new NotifyButtonSpec(lbl, act));
                    }
                }
            }
        }
        if (out.isEmpty()) {
            for (int idx = 1; idx <= MAX_BUTTONS; idx++) {
                String lbl = ApiBridgeLogic.getJsonString(args, "button" + idx, null);
                if (lbl != null && !lbl.trim().isEmpty()) {
                    String act = ApiBridgeLogic.getJsonString(args, "button" + idx + "_action", lbl.trim());
                    out.add(new NotifyButtonSpec(lbl.trim(), act));
                }
            }
        }
        return out;
    }

    private static String ensureUserNotifyChannel(
            Context app, NotificationManager nm, String priority) {
        String channelId = CHANNEL_USER_PREFIX + priority;
        int importance;
        int nameRes;
        switch (priority) {
            case "min":
                importance = NotificationManager.IMPORTANCE_MIN;
                nameRes = R.string.notif_channel_user_min;
                break;
            case "low":
                importance = NotificationManager.IMPORTANCE_LOW;
                nameRes = R.string.notif_channel_user_low;
                break;
            case "high":
                importance = NotificationManager.IMPORTANCE_HIGH;
                nameRes = R.string.notif_channel_user_high;
                break;
            case "default":
            default:
                importance = NotificationManager.IMPORTANCE_DEFAULT;
                nameRes = R.string.notif_channel_user_default;
                break;
        }
        NotificationChannel ch = new NotificationChannel(channelId, app.getString(nameRes), importance);
        nm.createNotificationChannel(ch);
        return channelId;
    }

    /* ======================== 3. ui.notify.remove ======================== */

    private static void handleNotifyRemove(ApiCallContext ctx) {
        NotificationManager nm = ctx.appContext().getSystemService(NotificationManager.class);
        if (nm == null) {
            ctx.fail(ApiBridgeLogic.ERR_UNSUPPORTED, "NotificationManager unavailable");
            return;
        }
        Map<String, Object> args = ctx.args();
        boolean removeAll = ApiBridgeLogic.getJsonBoolean(args, "all", false);
        if (removeAll) {
            List<ApiBridgeHub.TrackedNotification> all = ApiBridgeHub.getInstance().clearAllUserNotifications();
            for (ApiBridgeHub.TrackedNotification tn : all) {
                nm.cancel(TAG_USER_NOTIFY, tn.notifId);
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("removed", Boolean.TRUE);
            out.put("count", Integer.valueOf(all.size()));
            ctx.succeedData(out);
            return;
        }

        String idStr = extractNotificationId(args);
        if (idStr == null || idStr.isEmpty()) {
            ctx.fail(ApiBridgeLogic.ERR_INVALID_ARGS, "'id' or 'all': true is required");
            return;
        }
        ApiBridgeHub.TrackedNotification removed = ApiBridgeHub.getInstance().unregisterUserNotification(idStr);
        int notifId = (removed != null) ? removed.notifId : ApiPolicyStateLogic.deriveUserNotificationId(idStr);
        nm.cancel(TAG_USER_NOTIFY, notifId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", idStr);
        out.put("removed", Boolean.TRUE);
        ctx.succeedData(out);
    }

    /* ======================== 4. ui.notify.list ======================== */

    private static void handleNotifyList(ApiCallContext ctx) {
        NotificationManager nm = ctx.appContext().getSystemService(NotificationManager.class);
        if (nm == null) {
            ctx.fail(ApiBridgeLogic.ERR_UNSUPPORTED, "NotificationManager unavailable");
            return;
        }
        StatusBarNotification[] active = nm.getActiveNotifications();
        Set<Integer> liveIds = new HashSet<>();
        if (active != null) {
            for (StatusBarNotification sbn : active) {
                if (TAG_USER_NOTIFY.equals(sbn.getTag())) {
                    liveIds.add(Integer.valueOf(sbn.getId()));
                }
            }
        }
        ApiBridgeHub.getInstance().pruneUserNotifications(liveIds);
        List<ApiBridgeHub.TrackedNotification> tracked = ApiBridgeHub.getInstance().listUserNotifications();
        List<Map<String, Object>> list = new ArrayList<>(tracked.size());
        for (ApiBridgeHub.TrackedNotification tn : tracked) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", tn.id);
            item.put("title", tn.title);
            item.put("content", tn.content);
            item.put("group", tn.group);
            item.put("ongoing", Boolean.valueOf(tn.ongoing));
            item.put("posted_at_ms", Long.valueOf(tn.postedAtMs));
            list.add(item);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("notifications", list);
        out.put("count", Integer.valueOf(list.size()));
        ctx.succeedData(out);
    }

    private static String extractNotificationId(Map<String, Object> args) {
        Object raw = args.get("id");
        if (raw instanceof String) {
            return ((String) raw).trim();
        }
        if (raw instanceof Number) {
            return String.valueOf(((Number) raw).longValue());
        }
        return null;
    }

    /* ======================== 5. ui.dialog ======================== */

    private static void handleDialog(ApiCallContext ctx) {
        Map<String, Object> args = ctx.args();
        String widget = ApiBridgeLogic.getJsonString(args, "widget", null);
        if (widget == null) {
            widget = ApiBridgeLogic.getJsonString(args, "type", "text");
        }
        widget = widget.trim().toLowerCase(Locale.ROOT);
        if (!SUPPORTED_DIALOG_WIDGETS.contains(widget)) {
            ctx.fail(ApiBridgeLogic.ERR_INVALID_ARGS, "Unsupported dialog widget: " + widget);
            return;
        }
        List<String> values = ApiBridgeLogic.getJsonStringList(args, "values");
        if (values.isEmpty()) {
            values = ApiBridgeLogic.getJsonStringList(args, "items");
        }
        if (("radio".equals(widget) || "checkbox".equals(widget)
                || "spinner".equals(widget) || "sheet".equals(widget)) && values.isEmpty()) {
            ctx.fail(ApiBridgeLogic.ERR_INVALID_ARGS, "Dialog widget '" + widget + "' requires non-empty 'values'");
            return;
        }

        Closeable lease = ctx.acquireResourceLease(ApiCallContext.LEASE_DIALOG_UI, 5_000L);
        if (lease == null) {
            ctx.fail(ApiBridgeLogic.ERR_BUSY, "Another dialog is currently open");
            return;
        }

        Map<String, Object> params = new LinkedHashMap<>(args);
        params.put("widget", widget);
        if (!values.isEmpty()) {
            params.put("values", values);
        }

        ctx.requestActionUi("dialog", params, (resultCode, resultData) -> {
            if (resultCode == ApiBridgeLogic.RESULT_OK) {
                ctx.succeedData(resultData);
            } else {
                ctx.fail(resultCode, "Dialog failed: " + ApiBridgeLogic.resultCodeName(resultCode));
            }
        });
    }

    /* ======================== 6. ui.share ======================== */

    private static void handleShare(ApiCallContext ctx) {
        Map<String, Object> args = ctx.args();
        String action = ApiBridgeLogic.getJsonString(args, "action", "send").trim().toLowerCase(Locale.ROOT);
        if (!"send".equals(action) && !"view".equals(action) && !"edit".equals(action)) {
            ctx.fail(ApiBridgeLogic.ERR_INVALID_ARGS, "Unsupported share action: " + action);
            return;
        }
        String text = ApiBridgeLogic.getJsonString(args, "text", "");
        if (text.isEmpty()) {
            text = ApiBridgeLogic.getJsonString(args, "url", "");
        }
        String rawMime = ApiBridgeLogic.getJsonString(args, "mime", null);
        if (rawMime == null) {
            rawMime = ApiBridgeLogic.getJsonString(args, "content_type", null);
        }
        String title = ApiBridgeLogic.getJsonString(args, "title", "");
        String filename = ApiBridgeLogic.getJsonString(args, "filename", title);

        ParcelFileDescriptor inPfd = ctx.takeInputFd();
        String stagedUriStr = "";
        String effectiveMime;
        if (inPfd != null) {
            try {
                ApiShareProvider.StagedShare staged = ApiShareProvider.stageInputFd(
                    ctx.appContext(), inPfd, rawMime, filename);
                stagedUriStr = staged.uri.toString();
                effectiveMime = staged.mime;
            } catch (IOException ioe) {
                ctx.fail(ApiBridgeLogic.ERR_INVALID_ARGS,
                    ioe.getMessage() != null ? ioe.getMessage() : "Failed to stage shared input");
                return;
            }
        } else {
            if (text.isEmpty()) {
                ctx.fail(ApiBridgeLogic.ERR_INVALID_ARGS, "Either 'text'/'url' or input file descriptor is required");
                return;
            }
            effectiveMime = ApiPolicyStateLogic.normalizeMimeType(rawMime, "text/plain");
        }

        Map<String, Object> params = new LinkedHashMap<>();
        params.put("action", action);
        params.put("mime", effectiveMime);
        params.put("title", title);
        params.put("text", text);
        params.put("uri", stagedUriStr);

        ctx.requestActionUi("share", params, (resultCode, resultData) -> {
            if (resultCode == ApiBridgeLogic.RESULT_OK) {
                ctx.succeedData(resultData);
            } else {
                ctx.fail(resultCode, "Share failed: " + ApiBridgeLogic.resultCodeName(resultCode));
            }
        });
    }

    /* ======================== 7. ui.clipboard.get ======================== */

    private static void handleClipboardGet(ApiCallContext ctx) {
        ctx.mainHandler().post(() -> {
            if (ctx.isCancelled()) return;
            Context app = ctx.appContext();
            ClipboardManager cm = app.getSystemService(ClipboardManager.class);
            if (cm == null) {
                ctx.fail(ApiBridgeLogic.ERR_UNSUPPORTED, "ClipboardManager unavailable");
                return;
            }
            ClipData clip = null;
            try {
                if (cm.hasPrimaryClip()) {
                    clip = cm.getPrimaryClip();
                }
            } catch (SecurityException sec) {
                ctx.fail(ApiBridgeLogic.ERR_BACKGROUND_RESTRICTED,
                    "Clipboard read blocked while backgrounded");
                return;
            }
            if (clip == null || clip.getItemCount() == 0) {
                if (!ctx.isHostForeground()) {
                    ctx.fail(ApiBridgeLogic.ERR_BACKGROUND_RESTRICTED,
                        "Clipboard access is restricted while backgrounded on Android 10+");
                    return;
                }
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("text", "");
                out.put("has_clip", Boolean.FALSE);
                ctx.succeedData(out);
                return;
            }
            CharSequence cs = clip.getItemAt(0).coerceToText(app);
            String text = cs != null ? cs.toString() : "";
            boolean truncated = false;
            if (text.length() > MAX_CLIPBOARD_RETURN_CHARS) {
                text = text.substring(0, MAX_CLIPBOARD_RETURN_CHARS);
                truncated = true;
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("text", text);
            out.put("has_clip", Boolean.TRUE);
            if (truncated) {
                out.put("truncated", Boolean.TRUE);
            }
            ctx.succeedData(out);
        });
    }

    /* ======================== 8. ui.clipboard.set ======================== */

    private static void handleClipboardSet(ApiCallContext ctx) {
        Map<String, Object> args = ctx.args();
        if (!args.containsKey("text") || !(args.get("text") instanceof String)) {
            ctx.fail(ApiBridgeLogic.ERR_INVALID_ARGS, "'text' string is required");
            return;
        }
        String text = (String) args.get("text");
        String label = ApiBridgeLogic.getJsonString(args, "label", "Oronix API");

        ctx.mainHandler().post(() -> {
            if (ctx.isCancelled()) return;
            ClipboardManager cm = ctx.appContext().getSystemService(ClipboardManager.class);
            if (cm == null) {
                ctx.fail(ApiBridgeLogic.ERR_UNSUPPORTED, "ClipboardManager unavailable");
                return;
            }
            cm.setPrimaryClip(ClipData.newPlainText(label, text));
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("copied", Boolean.TRUE);
            out.put("length", Integer.valueOf(text.length()));
            ctx.succeedData(out);
        });
    }

    /* ======================== 9. ui.biometric ======================== */

    private static void handleBiometric(ApiCallContext ctx) {
        Closeable lease = ctx.acquireResourceLease(ApiCallContext.LEASE_BIOMETRIC, 5_000L);
        if (lease == null) {
            ctx.fail(ApiBridgeLogic.ERR_BUSY, "Biometric prompt already active");
            return;
        }
        Map<String, Object> params = new LinkedHashMap<>(ctx.args());
        ctx.requestActionUi("biometric", params, (resultCode, resultData) -> {
            if (resultCode == ApiBridgeLogic.RESULT_OK) {
                Map<String, Object> out = new LinkedHashMap<>(resultData);
                if (!out.containsKey("auth_result")) {
                    out.put("auth_result", "AUTH_RESULT_UNKNOWN");
                }
                ctx.succeedData(out);
            } else if (resultCode == ApiBridgeLogic.ERR_USER_DENIED) {
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("auth_result", "AUTH_RESULT_FAILURE");
                out.put("errors", Collections.singletonList("ERROR_USER_CANCELED"));
                ctx.succeedData(out);
            } else {
                ctx.fail(resultCode, "Biometric failed: " + ApiBridgeLogic.resultCodeName(resultCode));
            }
        });
    }
}
