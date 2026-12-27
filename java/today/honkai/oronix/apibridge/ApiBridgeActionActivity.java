package today.honkai.oronix.apibridge;

import android.Manifest;
import android.app.Activity;
import android.app.Dialog;
import android.app.KeyguardManager;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.hardware.biometrics.BiometricManager;
import android.hardware.biometrics.BiometricPrompt;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.CheckBox;
import android.widget.DatePicker;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.TimePicker;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import today.honkai.oronix.api.ApiBridgeLogic;
import today.honkai.oronix.api.R;

/**
 * Translucent BAL-safe UI trampoline guarded by a single-use 128-bit {@code actionToken}
 * (30s TTL). Missing, invalid, replayed, or expired tokens terminate silently with zero UI.
 *
 * Uses strictly native Material Views and {@link Dialog} (zero AndroidX, zero legacy
 * modal dialog / dropdown widgets).
 */
public final class ApiBridgeActionActivity extends Activity {
    private static final int REQ_PERMISSIONS = 1001;
    private static final int REQ_KEYGUARD_FALLBACK = 1002;

    private static final Set<String> ALLOWED_RUNTIME_PERMS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
        Manifest.permission.POST_NOTIFICATIONS,
        Manifest.permission.ACCESS_COARSE_LOCATION,
        Manifest.permission.ACCESS_FINE_LOCATION,
        Manifest.permission.CAMERA,
        Manifest.permission.BLUETOOTH_SCAN,
        Manifest.permission.BLUETOOTH_CONNECT
    )));

    private ApiBridgeHub.PendingAction activeAction;
    private Dialog activeDialog;
    private CancellationSignal biometricCancelSignal;
    private List<String> requestedPermissions = Collections.emptyList();
    private boolean delivered = false;
    private boolean isDarkTheme = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ApiBridgeHub.getInstance().ensureInitialized(getApplicationContext());

        Intent intent = getIntent();
        String token = intent != null ? intent.getStringExtra(ApiBridgeLogic.EXTRA_ACTION_TOKEN) : null;
        ApiBridgeHub.PendingAction claimed = ApiBridgeHub.getInstance().claimAction(token, this);
        if (claimed == null) {
            delivered = true;
            finish();
            return;
        }
        this.activeAction = claimed;
        this.isDarkTheme = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
            == Configuration.UI_MODE_NIGHT_YES;

        String kind = claimed.actionKind != null ? claimed.actionKind : "";
        switch (kind) {
            case "confirm":
                showPolicyConfirmDialog(claimed.params);
                break;
            case "dialog":
                showUserDialog(claimed.params);
                break;
            case "biometric":
                launchBiometricFlow(claimed.params);
                break;
            case "share":
                launchShareFlow(claimed.params);
                break;
            case "permission":
                launchPermissionFlow(claimed.params);
                break;
            default:
                completeAndFinish(ApiBridgeLogic.ERR_INVALID_ARGS, Collections.emptyMap());
                break;
        }
    }

    void cancelFromHub() {
        runOnUiThread(() -> {
            delivered = true;
            CancellationSignal sig = biometricCancelSignal;
            if (sig != null) {
                try {
                    sig.cancel();
                } catch (Throwable ignored) {
                }
            }
            dismissDialogQuietly();
            if (!isFinishing()) {
                finish();
            }
        });
    }

    @Override
    protected void onDestroy() {
        dismissDialogQuietly();
        CancellationSignal sig = biometricCancelSignal;
        if (sig != null) {
            try {
                sig.cancel();
            } catch (Throwable ignored) {
            }
            biometricCancelSignal = null;
        }
        if (!delivered && activeAction != null) {
            delivered = true;
            Map<String, Object> cancelRes = new LinkedHashMap<>();
            cancelRes.put("cancelled", Boolean.TRUE);
            ApiBridgeHub.getInstance().completeAction(
                activeAction.token, ApiBridgeLogic.ERR_USER_DENIED, cancelRes);
        }
        super.onDestroy();
    }

    private void completeAndFinish(int resultCode, Map<String, Object> resultData) {
        if (delivered) {
            return;
        }
        delivered = true;
        dismissDialogQuietly();
        if (activeAction != null) {
            ApiBridgeHub.getInstance().completeAction(activeAction.token, resultCode, resultData);
        }
        if (!isFinishing()) {
            finish();
        }
    }

    private void dismissDialogQuietly() {
        Dialog d = activeDialog;
        activeDialog = null;
        if (d != null && d.isShowing()) {
            try {
                d.dismiss();
            } catch (Throwable ignored) {
            }
        }
    }

    /* ======================== 1. POLICY_ASK CONFIRMATION ======================== */

    private void showPolicyConfirmDialog(Map<String, Object> params) {
        String method = ApiBridgeLogic.getJsonString(params, "method", "unknown");
        String domain = ApiBridgeLogic.getJsonString(params, "domain", "unknown");
        String argsSummary = ApiBridgeLogic.getJsonString(params, "args_summary", "");

        LinearLayout content = createCardRoot();

        /* Domain pill badge */
        TextView badge = new TextView(this);
        badge.setText(domain.toUpperCase(Locale.ROOT));
        badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        badge.setTypeface(Typeface.DEFAULT_BOLD);
        badge.setTextColor(colorAccent());
        badge.setBackground(makeRoundedDrawable(colorAccentSoft(), dp(8), 0, 0));
        badge.setPadding(dp(10), dp(4), dp(10), dp(4));
        LinearLayout.LayoutParams badgeLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        badgeLp.bottomMargin = dp(10);
        content.addView(badge, badgeLp);

        content.addView(makeDialogTitle(getString(R.string.confirm_title)));

        TextView body = makeDialogBody(getString(R.string.confirm_body, method));
        content.addView(body);

        if (!argsSummary.isEmpty()) {
            TextView detail = new TextView(this);
            detail.setText(argsSummary);
            detail.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
            detail.setTypeface(Typeface.MONOSPACE);
            detail.setTextColor(colorTextSecondary());
            detail.setBackground(makeRoundedDrawable(colorSurfaceSubtle(), dp(10), dp(1), colorBorder()));
            detail.setPadding(dp(12), dp(8), dp(12), dp(8));
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            dlp.topMargin = dp(8);
            content.addView(detail, dlp);
        }

        LinearLayout buttons = makeButtonBar(
            getString(R.string.action_deny),
            () -> {
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("allowed", Boolean.FALSE);
                completeAndFinish(ApiBridgeLogic.ERR_USER_DENIED, out);
            },
            getString(R.string.action_allow_once),
            () -> {
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("allowed", Boolean.TRUE);
                completeAndFinish(ApiBridgeLogic.RESULT_OK, out);
            });
        content.addView(buttons);

        showStyledDialog(content, () -> {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("allowed", Boolean.FALSE);
            completeAndFinish(ApiBridgeLogic.ERR_USER_DENIED, out);
        });
    }

    /* ======================== 2. USER DIALOG (ui.dialog) ======================== */

    private void showUserDialog(Map<String, Object> params) {
        String widget = ApiBridgeLogic.getJsonString(params, "widget", "text").trim().toLowerCase(Locale.ROOT);
        String title = ApiBridgeLogic.getJsonString(params, "title", "");
        String hint = ApiBridgeLogic.getJsonString(params, "hint", "");
        if (hint.isEmpty()) {
            hint = ApiBridgeLogic.getJsonString(params, "message", "");
        }
        List<String> values = ApiBridgeLogic.getJsonStringList(params, "values");

        LinearLayout content = createCardRoot();
        if (!title.isEmpty()) {
            content.addView(makeDialogTitle(title));
        } else {
            content.addView(makeDialogTitle(getString(R.string.dialog_default_title)));
        }

        Runnable onCancel = () -> {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("code", Integer.valueOf(-2));
            out.put("text", "");
            out.put("cancelled", Boolean.TRUE);
            if ("checkbox".equals(widget)) {
                out.put("values", Collections.emptyList());
            }
            if ("confirm".equals(widget)) {
                out.put("text", "no");
                out.put("confirmed", Boolean.FALSE);
            }
            completeAndFinish(ApiBridgeLogic.RESULT_OK, out);
        };

        switch (widget) {
            case "confirm": {
                if (!hint.isEmpty()) {
                    content.addView(makeDialogBody(hint));
                }
                content.addView(makeButtonBar(
                    getString(R.string.action_no),
                    onCancel,
                    getString(R.string.action_yes),
                    () -> {
                        Map<String, Object> out = new LinkedHashMap<>();
                        out.put("code", Integer.valueOf(-1));
                        out.put("text", "yes");
                        out.put("confirmed", Boolean.TRUE);
                        completeAndFinish(ApiBridgeLogic.RESULT_OK, out);
                    }));
                break;
            }
            case "text": {
                boolean multiline = ApiBridgeLogic.getJsonBoolean(params, "multiline", false);
                boolean password = ApiBridgeLogic.getJsonBoolean(params, "password", false);
                boolean number = ApiBridgeLogic.getJsonBoolean(params, "number", false);

                EditText input = new EditText(this);
                input.setHint(hint);
                input.setTextColor(colorTextPrimary());
                input.setHintTextColor(colorTextSecondary());
                input.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
                input.setBackground(makeRoundedDrawable(colorSurfaceSubtle(), dp(10), dp(1), colorBorder()));
                input.setPadding(dp(12), dp(10), dp(12), dp(10));
                int inputType = InputType.TYPE_CLASS_TEXT;
                if (number) {
                    inputType = InputType.TYPE_CLASS_NUMBER
                        | InputType.TYPE_NUMBER_FLAG_DECIMAL
                        | InputType.TYPE_NUMBER_FLAG_SIGNED;
                } else if (password) {
                    inputType = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD;
                } else if (multiline) {
                    inputType = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE;
                }
                input.setInputType(inputType);
                if (multiline && !password && !number) {
                    input.setMinLines(3);
                    input.setMaxLines(6);
                    input.setGravity(Gravity.TOP | Gravity.START);
                } else {
                    input.setSingleLine(true);
                }
                LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                ilp.topMargin = dp(8);
                content.addView(input, ilp);

                content.addView(makeButtonBar(
                    getString(R.string.action_cancel),
                    onCancel,
                    getString(R.string.action_ok),
                    () -> {
                        CharSequence cs = input.getText();
                        String textVal = cs != null ? cs.toString() : "";
                        Map<String, Object> out = new LinkedHashMap<>();
                        out.put("code", Integer.valueOf(-1));
                        out.put("text", textVal);
                        completeAndFinish(ApiBridgeLogic.RESULT_OK, out);
                    }));
                break;
            }
            case "radio":
            case "spinner":
            case "sheet": {
                if (!hint.isEmpty()) {
                    content.addView(makeDialogBody(hint));
                }
                ScrollView sv = makeBoundedScroll();
                RadioGroup rg = new RadioGroup(this);
                rg.setOrientation(RadioGroup.VERTICAL);
                for (int i = 0; i < values.size(); i++) {
                    RadioButton rb = new RadioButton(this);
                    rb.setId(View.generateViewId());
                    rb.setTag(Integer.valueOf(i));
                    rb.setText(values.get(i));
                    rb.setTextColor(colorTextPrimary());
                    rb.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
                    rb.setPadding(dp(8), dp(8), dp(8), dp(8));
                    if (i == 0) {
                        rb.setChecked(true);
                    }
                    rg.addView(rb);
                }
                sv.addView(rg);
                content.addView(sv);

                content.addView(makeButtonBar(
                    getString(R.string.action_cancel),
                    onCancel,
                    getString(R.string.action_ok),
                    () -> {
                        int checkedId = rg.getCheckedRadioButtonId();
                        int selIdx = -1;
                        String selText = "";
                        if (checkedId != -1) {
                            View v = rg.findViewById(checkedId);
                            if (v != null && v.getTag() instanceof Integer) {
                                selIdx = ((Integer) v.getTag()).intValue();
                                if (selIdx >= 0 && selIdx < values.size()) {
                                    selText = values.get(selIdx);
                                }
                            }
                        }
                        Map<String, Object> out = new LinkedHashMap<>();
                        out.put("code", Integer.valueOf(-1));
                        out.put("index", Integer.valueOf(selIdx));
                        out.put("text", selText);
                        completeAndFinish(ApiBridgeLogic.RESULT_OK, out);
                    }));
                break;
            }
            case "checkbox": {
                if (!hint.isEmpty()) {
                    content.addView(makeDialogBody(hint));
                }
                ScrollView sv = makeBoundedScroll();
                LinearLayout listBox = new LinearLayout(this);
                listBox.setOrientation(LinearLayout.VERTICAL);
                List<CheckBox> boxes = new ArrayList<>(values.size());
                for (int i = 0; i < values.size(); i++) {
                    CheckBox cb = new CheckBox(this);
                    cb.setText(values.get(i));
                    cb.setTextColor(colorTextPrimary());
                    cb.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
                    cb.setPadding(dp(8), dp(8), dp(8), dp(8));
                    boxes.add(cb);
                    listBox.addView(cb);
                }
                sv.addView(listBox);
                content.addView(sv);

                content.addView(makeButtonBar(
                    getString(R.string.action_cancel),
                    onCancel,
                    getString(R.string.action_ok),
                    () -> {
                        List<Map<String, Object>> selected = new ArrayList<>();
                        StringBuilder joined = new StringBuilder("[");
                        for (int i = 0; i < boxes.size(); i++) {
                            if (boxes.get(i).isChecked()) {
                                if (joined.length() > 1) joined.append(", ");
                                joined.append(values.get(i));
                                Map<String, Object> item = new LinkedHashMap<>();
                                item.put("index", Integer.valueOf(i));
                                item.put("text", values.get(i));
                                selected.add(item);
                            }
                        }
                        joined.append(']');
                        Map<String, Object> out = new LinkedHashMap<>();
                        out.put("code", Integer.valueOf(-1));
                        out.put("values", selected);
                        out.put("text", joined.toString());
                        completeAndFinish(ApiBridgeLogic.RESULT_OK, out);
                    }));
                break;
            }
            case "date": {
                ScrollView sv = makeBoundedScroll();
                DatePicker dpView = new DatePicker(this);
                sv.addView(dpView);
                content.addView(sv);

                content.addView(makeButtonBar(
                    getString(R.string.action_cancel),
                    onCancel,
                    getString(R.string.action_ok),
                    () -> {
                        int y = dpView.getYear();
                        int m = dpView.getMonth() + 1;
                        int d = dpView.getDayOfMonth();
                        String formatted = String.format(Locale.US, "%04d-%02d-%02d", y, m, d);
                        Map<String, Object> out = new LinkedHashMap<>();
                        out.put("code", Integer.valueOf(-1));
                        out.put("text", formatted);
                        out.put("year", Integer.valueOf(y));
                        out.put("month", Integer.valueOf(m));
                        out.put("day", Integer.valueOf(d));
                        completeAndFinish(ApiBridgeLogic.RESULT_OK, out);
                    }));
                break;
            }
            case "time": {
                ScrollView sv = makeBoundedScroll();
                TimePicker tpView = new TimePicker(this);
                tpView.setIs24HourView(Boolean.TRUE);
                sv.addView(tpView);
                content.addView(sv);

                content.addView(makeButtonBar(
                    getString(R.string.action_cancel),
                    onCancel,
                    getString(R.string.action_ok),
                    () -> {
                        int h = tpView.getHour();
                        int min = tpView.getMinute();
                        String formatted = String.format(Locale.US, "%02d:%02d", h, min);
                        Map<String, Object> out = new LinkedHashMap<>();
                        out.put("code", Integer.valueOf(-1));
                        out.put("text", formatted);
                        out.put("hour", Integer.valueOf(h));
                        out.put("minute", Integer.valueOf(min));
                        completeAndFinish(ApiBridgeLogic.RESULT_OK, out);
                    }));
                break;
            }
            default: {
                completeAndFinish(ApiBridgeLogic.ERR_INVALID_ARGS, Collections.emptyMap());
                return;
            }
        }

        showStyledDialog(content, onCancel);
    }

    /* ======================== 3. BIOMETRIC (ui.biometric) ======================== */

    private void launchBiometricFlow(Map<String, Object> params) {
        String title = ApiBridgeLogic.getJsonString(params, "title", getString(R.string.biometric_title));
        String subtitle = ApiBridgeLogic.getJsonString(params, "subtitle", "");
        String description = ApiBridgeLogic.getJsonString(params, "description", "");
        boolean allowCredential = ApiBridgeLogic.getJsonBoolean(params, "allow_device_credential", true);

        BiometricManager bm = getSystemService(BiometricManager.class);
        int authStatus = checkBiometricStatus(bm, allowCredential);
        if (authStatus != BiometricManager.BIOMETRIC_SUCCESS) {
            if (allowCredential && tryKeyguardFallback(title, description)) {
                return;
            }
            Map<String, Object> res = new LinkedHashMap<>();
            res.put("auth_result", "AUTH_RESULT_UNKNOWN");
            res.put("errors", Collections.singletonList(biometricStatusErrorName(authStatus)));
            completeAndFinish(ApiBridgeLogic.RESULT_OK, res);
            return;
        }

        BiometricPrompt.Builder builder = new BiometricPrompt.Builder(this)
            .setTitle(title);
        if (!subtitle.isEmpty()) {
            builder.setSubtitle(subtitle);
        }
        if (!description.isEmpty()) {
            builder.setDescription(description);
        }

        if (allowCredential) {
            if (Build.VERSION.SDK_INT >= 30) {
                builder.setAllowedAuthenticators(
                    BiometricManager.Authenticators.BIOMETRIC_WEAK
                        | BiometricManager.Authenticators.DEVICE_CREDENTIAL);
            } else {
                setDeviceCredentialAllowedLegacy(builder, true);
            }
        } else {
            builder.setNegativeButton(
                getString(R.string.action_cancel),
                getMainExecutor(),
                (dialog, which) -> {
                    Map<String, Object> res = new LinkedHashMap<>();
                    res.put("auth_result", "AUTH_RESULT_FAILURE");
                    res.put("errors", Collections.singletonList("ERROR_USER_CANCELED"));
                    completeAndFinish(ApiBridgeLogic.RESULT_OK, res);
                });
        }

        CancellationSignal sig = new CancellationSignal();
        this.biometricCancelSignal = sig;

        try {
            builder.build().authenticate(
                sig,
                getMainExecutor(),
                new BiometricPrompt.AuthenticationCallback() {
                    @Override
                    public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult result) {
                        Map<String, Object> res = new LinkedHashMap<>();
                        res.put("auth_result", "AUTH_RESULT_SUCCESS");
                        res.put("errors", Collections.emptyList());
                        completeAndFinish(ApiBridgeLogic.RESULT_OK, res);
                    }

                    @Override
                    public void onAuthenticationFailed() {
                        /* Prompt stays open for retry until success, lockout, or cancel. */
                    }

                    @Override
                    public void onAuthenticationError(int errorCode, CharSequence errString) {
                        Map<String, Object> res = new LinkedHashMap<>();
                        boolean unknownHw = (errorCode == BiometricPrompt.BIOMETRIC_ERROR_NO_BIOMETRICS
                            || errorCode == BiometricPrompt.BIOMETRIC_ERROR_HW_NOT_PRESENT
                            || errorCode == BiometricPrompt.BIOMETRIC_ERROR_HW_UNAVAILABLE
                            || errorCode == BiometricPrompt.BIOMETRIC_ERROR_NO_DEVICE_CREDENTIAL);
                        res.put("auth_result", unknownHw ? "AUTH_RESULT_UNKNOWN" : "AUTH_RESULT_FAILURE");
                        res.put("error_code", Integer.valueOf(errorCode));
                        res.put("errors", Collections.singletonList(biometricPromptErrorName(errorCode)));
                        if (errString != null && errString.length() > 0) {
                            res.put("error_message", errString.toString());
                        }
                        completeAndFinish(ApiBridgeLogic.RESULT_OK, res);
                    }
                });
        } catch (RuntimeException err) {
            if (allowCredential && tryKeyguardFallback(title, description)) {
                return;
            }
            Map<String, Object> res = new LinkedHashMap<>();
            res.put("auth_result", "AUTH_RESULT_UNKNOWN");
            res.put("errors", Collections.singletonList("ERROR_UNAVAILABLE"));
            completeAndFinish(ApiBridgeLogic.RESULT_OK, res);
        }
    }

    private int checkBiometricStatus(BiometricManager bm, boolean allowCredential) {
        if (bm == null) {
            return BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE;
        }
        if (Build.VERSION.SDK_INT >= 30) {
            int authenticators = BiometricManager.Authenticators.BIOMETRIC_WEAK;
            if (allowCredential) {
                authenticators |= BiometricManager.Authenticators.DEVICE_CREDENTIAL;
            }
            return bm.canAuthenticate(authenticators);
        }
        return canAuthenticateLegacy(bm);
    }

    @SuppressWarnings("deprecation")
    private static int canAuthenticateLegacy(BiometricManager bm) {
        return bm.canAuthenticate();
    }

    @SuppressWarnings("deprecation")
    private static void setDeviceCredentialAllowedLegacy(BiometricPrompt.Builder b, boolean allowed) {
        b.setDeviceCredentialAllowed(allowed);
    }

    private boolean tryKeyguardFallback(String title, String description) {
        KeyguardManager km = getSystemService(KeyguardManager.class);
        if (km == null || !km.isDeviceSecure()) {
            return false;
        }
        Intent credIntent = createConfirmDeviceCredentialIntentLegacy(km, title, description);
        if (credIntent == null) {
            return false;
        }
        try {
            startActivityForResultCompat(credIntent, REQ_KEYGUARD_FALLBACK);
            return true;
        } catch (ActivityNotFoundException | SecurityException ignored) {
            return false;
        }
    }

    @SuppressWarnings("deprecation")
    private static Intent createConfirmDeviceCredentialIntentLegacy(
            KeyguardManager km, String title, String description) {
        return km.createConfirmDeviceCredentialIntent(title, description);
    }

    @SuppressWarnings("deprecation")
    private void startActivityForResultCompat(Intent intent, int reqCode) {
        startActivityForResult(intent, reqCode);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_KEYGUARD_FALLBACK) {
            Map<String, Object> res = new LinkedHashMap<>();
            if (resultCode == RESULT_OK) {
                res.put("auth_result", "AUTH_RESULT_SUCCESS");
                res.put("errors", Collections.emptyList());
            } else {
                res.put("auth_result", "AUTH_RESULT_FAILURE");
                res.put("errors", Collections.singletonList("ERROR_USER_CANCELED"));
            }
            completeAndFinish(ApiBridgeLogic.RESULT_OK, res);
        }
    }

    private static String biometricStatusErrorName(int status) {
        switch (status) {
            case BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE:
                return "ERROR_HW_NOT_PRESENT";
            case BiometricManager.BIOMETRIC_ERROR_HW_UNAVAILABLE:
                return "ERROR_HW_UNAVAILABLE";
            case BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED:
                return "ERROR_NO_BIOMETRICS";
            default:
                return "ERROR_STATUS_" + status;
        }
    }

    private static String biometricPromptErrorName(int code) {
        switch (code) {
            case BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED:
            case BiometricPrompt.BIOMETRIC_ERROR_CANCELED:
                return "ERROR_USER_CANCELED";
            case BiometricPrompt.BIOMETRIC_ERROR_LOCKOUT:
                return "ERROR_LOCKOUT";
            case BiometricPrompt.BIOMETRIC_ERROR_LOCKOUT_PERMANENT:
                return "ERROR_LOCKOUT_PERMANENT";
            case BiometricPrompt.BIOMETRIC_ERROR_NO_BIOMETRICS:
                return "ERROR_NO_BIOMETRICS";
            case BiometricPrompt.BIOMETRIC_ERROR_HW_NOT_PRESENT:
                return "ERROR_HW_NOT_PRESENT";
            case BiometricPrompt.BIOMETRIC_ERROR_HW_UNAVAILABLE:
                return "ERROR_HW_UNAVAILABLE";
            case BiometricPrompt.BIOMETRIC_ERROR_TIMEOUT:
                return "ERROR_TIMEOUT";
            default:
                return "ERROR_" + code;
        }
    }

    /* ======================== 4. SHARE / OPEN URL (ui.share) ======================== */

    private void launchShareFlow(Map<String, Object> params) {
        String action = ApiBridgeLogic.getJsonString(params, "action", "send").trim().toLowerCase(Locale.ROOT);
        String mime = ApiBridgeLogic.getJsonString(params, "mime", "text/plain");
        String title = ApiBridgeLogic.getJsonString(params, "title", "");
        String text = ApiBridgeLogic.getJsonString(params, "text", "");
        String uriStr = ApiBridgeLogic.getJsonString(params, "uri", "");

        Intent target;
        boolean hasContentUri = !uriStr.isEmpty();
        Uri contentUri = hasContentUri ? Uri.parse(uriStr) : null;

        if ("view".equals(action) || "edit".equals(action)) {
            String intentAction = "edit".equals(action) ? Intent.ACTION_EDIT : Intent.ACTION_VIEW;
            if (contentUri != null) {
                target = new Intent(intentAction);
                target.setDataAndType(contentUri, mime);
                target.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } else if (!text.isEmpty()) {
                Uri parsed = Uri.parse(text);
                String scheme = parsed.getScheme();
                if (scheme != null && !"file".equalsIgnoreCase(scheme) && !"content".equalsIgnoreCase(scheme)) {
                    target = new Intent(intentAction);
                    target.setData(parsed);
                } else if ("view".equals(action) && scheme == null) {
                    /* Plain text without a URI scheme: fall back cleanly to ACTION_SEND. */
                    target = new Intent(Intent.ACTION_SEND);
                    target.setType("text/plain");
                    target.putExtra(Intent.EXTRA_TEXT, text);
                    if (!title.isEmpty()) {
                        target.putExtra(Intent.EXTRA_SUBJECT, title);
                    }
                } else {
                    completeAndFinish(ApiBridgeLogic.ERR_INVALID_ARGS, Collections.emptyMap());
                    return;
                }
            } else {
                completeAndFinish(ApiBridgeLogic.ERR_INVALID_ARGS, Collections.emptyMap());
                return;
            }
        } else {
            target = new Intent(Intent.ACTION_SEND);
            target.setType(mime);
            if (contentUri != null) {
                target.putExtra(Intent.EXTRA_STREAM, contentUri);
                target.setClipData(ClipData.newRawUri(title.isEmpty() ? "share" : title, contentUri));
                target.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            }
            if (!text.isEmpty()) {
                target.putExtra(Intent.EXTRA_TEXT, text);
            }
            if (!title.isEmpty()) {
                target.putExtra(Intent.EXTRA_SUBJECT, title);
            }
        }

        CharSequence chooserTitle = !title.isEmpty() ? title : getString(R.string.share_chooser_title);
        Intent chooser = Intent.createChooser(target, chooserTitle);
        if (contentUri != null) {
            chooser.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        }
        try {
            startActivity(chooser);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("shared", Boolean.TRUE);
            out.put("action", action);
            completeAndFinish(ApiBridgeLogic.RESULT_OK, out);
        } catch (ActivityNotFoundException | SecurityException err) {
            completeAndFinish(ApiBridgeLogic.ERR_UNSUPPORTED, Collections.emptyMap());
        }
    }

    /* ======================== 5. PERMISSION REQUEST FLOW ======================== */

    private void launchPermissionFlow(Map<String, Object> params) {
        List<String> raw = ApiBridgeLogic.getJsonStringList(params, "permissions");
        List<String> filtered = new ArrayList<>();
        for (String p : raw) {
            if (ALLOWED_RUNTIME_PERMS.contains(p)) {
                filtered.add(p);
            }
        }
        if (filtered.isEmpty()) {
            completeAndFinish(ApiBridgeLogic.ERR_INVALID_ARGS, Collections.emptyMap());
            return;
        }
        this.requestedPermissions = filtered;

        List<String> missing = new ArrayList<>();
        for (String p : filtered) {
            if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) {
                missing.add(p);
            }
        }
        if (missing.isEmpty()) {
            finishPermissionResult(filtered);
            return;
        }
        requestPermissions(missing.toArray(new String[0]), REQ_PERMISSIONS);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_PERMISSIONS) {
            finishPermissionResult(requestedPermissions);
        }
    }

    private void finishPermissionResult(List<String> perms) {
        Map<String, Object> permStatus = new LinkedHashMap<>();
        boolean allGranted = true;
        for (String p : perms) {
            boolean ok = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED;
            permStatus.put(p, Boolean.valueOf(ok));
            if (!ok) {
                allGranted = false;
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("granted", Boolean.valueOf(allGranted));
        out.put("permissions", permStatus);
        completeAndFinish(ApiBridgeLogic.RESULT_OK, out);
    }

    /* ======================== STYLED NATIVE DIALOG BUILDERS ======================== */

    private void showStyledDialog(View contentView, Runnable onCancel) {
        Dialog dialog = new Dialog(this);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setContentView(contentView);
        dialog.setCancelable(true);
        dialog.setCanceledOnTouchOutside(true);
        dialog.setOnCancelListener(d -> {
            if (onCancel != null) {
                onCancel.run();
            }
        });
        Window win = dialog.getWindow();
        if (win != null) {
            win.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            win.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            WindowManager.LayoutParams lp = win.getAttributes();
            lp.dimAmount = 0.52f;
            int maxWidth = Math.min(
                (int) (getResources().getDisplayMetrics().widthPixels * 0.90f),
                dp(420));
            lp.width = maxWidth;
            lp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
            win.setAttributes(lp);
        }
        this.activeDialog = dialog;
        dialog.show();
    }

    private LinearLayout createCardRoot() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackground(makeRoundedDrawable(colorCard(), dp(20), dp(1), colorBorder()));
        root.setPadding(dp(20), dp(20), dp(20), dp(16));
        return root;
    }

    private TextView makeDialogTitle(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setTextColor(colorTextPrimary());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(8);
        tv.setLayoutParams(lp);
        return tv;
    }

    private TextView makeDialogBody(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        tv.setTextColor(colorTextSecondary());
        tv.setLineSpacing(dp(2), 1.0f);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(6);
        tv.setLayoutParams(lp);
        return tv;
    }

    private ScrollView makeBoundedScroll() {
        ScrollView sv = new ScrollView(this);
        int maxH = Math.min((int) (getResources().getDisplayMetrics().heightPixels * 0.50f), dp(360));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(6);
        lp.bottomMargin = dp(4);
        sv.setLayoutParams(lp);
        sv.setVerticalFadingEdgeEnabled(true);
        sv.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or2, ob) -> {
            if (v.getHeight() > maxH) {
                ViewGroup.LayoutParams cur = v.getLayoutParams();
                cur.height = maxH;
                v.setLayoutParams(cur);
            }
        });
        return sv;
    }

    private LinearLayout makeButtonBar(
            String negativeLabel, Runnable onNegative,
            String positiveLabel, Runnable onPositive) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.topMargin = dp(18);
        row.setLayoutParams(rlp);

        TextView neg = makePillButton(negativeLabel, false);
        neg.setOnClickListener(v -> onNegative.run());
        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        nlp.rightMargin = dp(10);
        row.addView(neg, nlp);

        TextView pos = makePillButton(positiveLabel, true);
        pos.setOnClickListener(v -> onPositive.run());
        row.addView(pos);
        return row;
    }

    private TextView makePillButton(String label, boolean primary) {
        TextView btn = new TextView(this);
        btn.setText(label);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        btn.setTypeface(Typeface.DEFAULT_BOLD);
        btn.setGravity(Gravity.CENTER);
        btn.setMinWidth(dp(84));
        btn.setMinHeight(dp(40));
        btn.setPadding(dp(18), dp(8), dp(18), dp(8));
        if (primary) {
            btn.setTextColor(isDarkTheme ? Color.parseColor("#06281E") : Color.WHITE);
            btn.setBackground(makeRoundedDrawable(colorAccent(), dp(10), 0, 0));
        } else {
            btn.setTextColor(colorTextPrimary());
            btn.setBackground(makeRoundedDrawable(colorSurfaceSubtle(), dp(10), dp(1), colorBorder()));
        }
        return btn;
    }

    private GradientDrawable makeRoundedDrawable(int fillColor, int radiusPx, int strokeWidthPx, int strokeColor) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(fillColor);
        gd.setCornerRadius(radiusPx);
        if (strokeWidthPx > 0) {
            gd.setStroke(strokeWidthPx, strokeColor);
        }
        return gd;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private int colorCard() {
        return Color.parseColor(isDarkTheme ? "#181B20" : "#FFFFFF");
    }

    private int colorSurfaceSubtle() {
        return Color.parseColor(isDarkTheme ? "#20242B" : "#F3F4F6");
    }

    private int colorBorder() {
        return Color.parseColor(isDarkTheme ? "#2D323B" : "#E2E5EB");
    }

    private int colorTextPrimary() {
        return Color.parseColor(isDarkTheme ? "#F3F4F6" : "#111827");
    }

    private int colorTextSecondary() {
        return Color.parseColor(isDarkTheme ? "#9CA3AF" : "#4B5563");
    }

    private int colorAccent() {
        return Color.parseColor(isDarkTheme ? "#34D399" : "#059669");
    }

    private int colorAccentSoft() {
        return Color.parseColor(isDarkTheme ? "#064E3B" : "#ECFDF5");
    }
}
