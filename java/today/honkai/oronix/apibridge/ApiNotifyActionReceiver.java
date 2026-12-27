package today.honkai.oronix.apibridge;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import java.util.LinkedHashMap;
import java.util.Map;
import today.honkai.oronix.api.ApiBridgeLogic;

/**
 * Non-exported receiver for notification button/tap/dismiss and background Action UI cancel
 * {@code PendingIntent}s (all created with {@code FLAG_IMMUTABLE}).
 */
public final class ApiNotifyActionReceiver extends BroadcastReceiver {
    static final String ACTION_NOTIFY_BUTTON = "today.honkai.oronix.api.action.NOTIFY_BUTTON";
    static final String ACTION_NOTIFY_TAP = "today.honkai.oronix.api.action.NOTIFY_TAP";
    static final String ACTION_NOTIFY_DISMISS = "today.honkai.oronix.api.action.NOTIFY_DISMISS";
    static final String ACTION_UI_ACTION_CANCEL = "today.honkai.oronix.api.action.UI_ACTION_CANCEL";

    static final String EXTRA_NOTIFY_ID = "notify_id";
    static final String EXTRA_BUTTON_INDEX = "button_index";
    static final String EXTRA_ACTION_TAG = "action_tag";
    static final String EXTRA_ACTION_TOKEN = "action_token";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) {
            return;
        }
        String action = intent.getAction();
        if (action == null) {
            return;
        }
        ApiBridgeHub hub = ApiBridgeHub.getInstance();
        hub.ensureInitialized(context.getApplicationContext());

        if (ACTION_UI_ACTION_CANCEL.equals(action)) {
            String token = intent.getStringExtra(EXTRA_ACTION_TOKEN);
            if (ApiBridgeLogic.isValidActionToken(token)) {
                Map<String, Object> res = new LinkedHashMap<>();
                res.put("allowed", Boolean.FALSE);
                res.put("cancelled", Boolean.TRUE);
                hub.completeActionFromReceiver(token, ApiBridgeLogic.ERR_USER_DENIED, res);
            }
            return;
        }

        String notifyId = intent.getStringExtra(EXTRA_NOTIFY_ID);
        if (notifyId == null || notifyId.isEmpty()) {
            return;
        }
        if (ACTION_NOTIFY_BUTTON.equals(action)) {
            int btnIdx = intent.getIntExtra(EXTRA_BUTTON_INDEX, -1);
            String tag = intent.getStringExtra(EXTRA_ACTION_TAG);
            hub.onNotificationEvent(notifyId, "button", btnIdx, tag);
        } else if (ACTION_NOTIFY_TAP.equals(action)) {
            String tag = intent.getStringExtra(EXTRA_ACTION_TAG);
            hub.onNotificationEvent(notifyId, "tap", -1, tag);
        } else if (ACTION_NOTIFY_DISMISS.equals(action)) {
            hub.onNotificationEvent(notifyId, "dismiss", -1, "");
        }
    }
}
