package today.honkai.oronix.apibridge;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import today.honkai.oronix.api.ApiBridgeLogic;
import today.honkai.oronix.api.ApiPolicyStateLogic;
import today.honkai.oronix.api.R;
import today.honkai.oronix.core.CompanionPackageVerifier;

/**
 * Local control panel for Oronix API: verified host pairing status, master kill-switch,
 * companion-owned 5-domain policy ceilings ({@code OFF} / {@code ASK} / {@code ALLOW}),
 * runtime permissions, and live bounded audit log.
 *
 * Strictly zero AndroidX and zero legacy modal/dropdown widgets.
 */
public final class ApiBridgeSetupActivity extends Activity implements ApiBridgeHub.HubStateListener {
    private static final int REQ_PERM_NOTIFICATIONS = 2001;
    private static final int REQ_PERM_LOCATION = 2002;
    private static final int REQ_PERM_CAMERA = 2003;
    private static final int REQ_PERM_BLUETOOTH = 2004;

    private boolean isDarkTheme = false;
    private boolean updatingUi = false;

    private TextView hostStatusBadge;
    private TextView runtimeStatusText;
    private Switch masterSwitch;
    private TextView stopHardwareBtn;

    private final TextView[][] domainSegmentButtons = new TextView[ApiBridgeLogic.DOMAIN_COUNT][3];

    private PermRowViews permNotificationsRow;
    private PermRowViews permLocationRow;
    private PermRowViews permCameraRow;
    private PermRowViews permBluetoothRow;
    private PermRowViews permWriteSettingsRow;

    private TextView auditCountBadge;
    private LinearLayout auditListContainer;
    private final SimpleDateFormat timeFmt = new SimpleDateFormat("HH:mm:ss", Locale.US);

    private static final class PermRowViews {
        final TextView statusBadge;
        final TextView actionBtn;

        PermRowViews(TextView statusBadge, TextView actionBtn) {
            this.statusBadge = statusBadge;
            this.actionBtn = actionBtn;
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ApiBridgeHub.getInstance().ensureInitialized(getApplicationContext());
        rebuildUi();
    }

    @Override
    protected void onStart() {
        super.onStart();
        ApiBridgeHub.getInstance().addStateListener(this);
        refreshAllState();
        refreshHostVerificationAsync();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshPermissionsUi();
    }

    @Override
    protected void onStop() {
        ApiBridgeHub.getInstance().removeStateListener(this);
        super.onStop();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        boolean darkNow = (newConfig.uiMode & Configuration.UI_MODE_NIGHT_MASK)
            == Configuration.UI_MODE_NIGHT_YES;
        if (darkNow != isDarkTheme) {
            rebuildUi();
            refreshAllState();
            refreshHostVerificationAsync();
        }
    }

    @Override
    public void onHubStateChanged() {
        if (!isFinishing() && !isDestroyed()) {
            refreshHubBoundUi();
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        refreshPermissionsUi();
    }

    private void rebuildUi() {
        this.isDarkTheme = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
            == Configuration.UI_MODE_NIGHT_YES;

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(colorBg());
        scroll.setFillViewport(true);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        final int baseHPad = dp(16);
        final int baseVPad = dp(16);
        root.setPadding(baseHPad, baseVPad, baseHPad, baseVPad);
        scroll.addView(root, new ScrollView.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        root.setOnApplyWindowInsetsListener((v, insets) -> {
            int top = getSystemBarInsetTop(insets);
            int bottom = getSystemBarInsetBottom(insets);
            v.setPadding(baseHPad, baseVPad + top, baseHPad, baseVPad + bottom);
            return insets;
        });

        root.addView(buildHeaderSection());
        root.addView(buildMasterStatusCard());
        root.addView(buildPolicyCeilingsCard());
        root.addView(buildPermissionsCard());
        root.addView(buildAuditLogCard());

        setContentView(scroll);
    }

    /* ======================== HEADER ======================== */

    private View buildHeaderSection() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(14);
        box.setLayoutParams(lp);

        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView title = new TextView(this);
        title.setText(R.string.app_name);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(colorTextPrimary());
        titleRow.addView(title, new LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView offlineBadge = new TextView(this);
        offlineBadge.setText(R.string.badge_zero_internet);
        offlineBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        offlineBadge.setTypeface(Typeface.DEFAULT_BOLD);
        offlineBadge.setTextColor(colorAccent());
        offlineBadge.setBackground(makeRounded(colorAccentSoft(), dp(10), dp(1), colorAccentBorder()));
        offlineBadge.setPadding(dp(10), dp(4), dp(10), dp(4));
        titleRow.addView(offlineBadge);
        box.addView(titleRow);

        TextView subtitle = new TextView(this);
        subtitle.setText(R.string.app_subtitle);
        subtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        subtitle.setTextColor(colorTextSecondary());
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.topMargin = dp(4);
        box.addView(subtitle, slp);
        return box;
    }

    /* ======================== CARD 1: HOST & MASTER CONTROL ======================== */

    private View buildMasterStatusCard() {
        LinearLayout card = makeCard();

        hostStatusBadge = new TextView(this);
        hostStatusBadge.setText(R.string.host_status_checking);
        hostStatusBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        hostStatusBadge.setTypeface(Typeface.DEFAULT_BOLD);
        hostStatusBadge.setTextColor(colorTextSecondary());
        hostStatusBadge.setBackground(makeRounded(colorSubtleSurface(), dp(10), dp(1), colorBorder()));
        hostStatusBadge.setPadding(dp(12), dp(8), dp(12), dp(8));
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hlp.bottomMargin = dp(12);
        card.addView(hostStatusBadge, hlp);

        /* Master switch row */
        LinearLayout swRow = new LinearLayout(this);
        swRow.setOrientation(LinearLayout.HORIZONTAL);
        swRow.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout swLabels = new LinearLayout(this);
        swLabels.setOrientation(LinearLayout.VERTICAL);
        TextView swTitle = new TextView(this);
        swTitle.setText(R.string.master_switch_title);
        swTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f);
        swTitle.setTypeface(Typeface.DEFAULT_BOLD);
        swTitle.setTextColor(colorTextPrimary());
        swLabels.addView(swTitle);

        TextView swDesc = new TextView(this);
        swDesc.setText(R.string.master_switch_desc);
        swDesc.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        swDesc.setTextColor(colorTextSecondary());
        swLabels.addView(swDesc);

        swRow.addView(swLabels, new LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        masterSwitch = new Switch(this);
        masterSwitch.setOnCheckedChangeListener((btn, checked) -> {
            if (!updatingUi) {
                ApiBridgeHub.getInstance().setGlobalEnabled(getApplicationContext(), checked);
            }
        });
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mlp.leftMargin = dp(12);
        swRow.addView(masterSwitch, mlp);
        card.addView(swRow);

        /* Runtime line */
        runtimeStatusText = new TextView(this);
        runtimeStatusText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        runtimeStatusText.setTextColor(colorTextSecondary());
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.topMargin = dp(10);
        rlp.bottomMargin = dp(12);
        card.addView(runtimeStatusText, rlp);

        /* Stop active hardware button */
        stopHardwareBtn = new TextView(this);
        stopHardwareBtn.setText(R.string.btn_stop_active_hardware);
        stopHardwareBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        stopHardwareBtn.setTypeface(Typeface.DEFAULT_BOLD);
        stopHardwareBtn.setGravity(Gravity.CENTER);
        stopHardwareBtn.setPadding(dp(16), dp(11), dp(16), dp(11));
        stopHardwareBtn.setOnClickListener(v ->
            ApiBridgeHub.getInstance().stopAllActiveCalls(getString(R.string.stop_reason_setup_ui)));
        card.addView(stopHardwareBtn, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        return card;
    }

    /* ======================== CARD 2: 5-DOMAIN POLICY CEILINGS ======================== */

    private View buildPolicyCeilingsCard() {
        LinearLayout card = makeCard();
        card.addView(makeSectionTitle(getString(R.string.section_policies_title)));
        card.addView(makeSectionDesc(getString(R.string.section_policies_desc)));

        int[] titleRes = {
            R.string.domain_device_title,
            R.string.domain_ui_title,
            R.string.domain_location_title,
            R.string.domain_camera_title,
            R.string.domain_nearby_title
        };
        int[] descRes = {
            R.string.domain_device_desc,
            R.string.domain_ui_desc,
            R.string.domain_location_desc,
            R.string.domain_camera_desc,
            R.string.domain_nearby_desc
        };

        for (int d = 0; d < ApiBridgeLogic.DOMAIN_COUNT; d++) {
            if (d > 0) {
                card.addView(makeDivider());
            }
            card.addView(buildDomainRow(d, getString(titleRes[d]), getString(descRes[d])));
        }
        return card;
    }

    private View buildDomainRow(final int domain, String title, String desc) {
        LinearLayout block = new LinearLayout(this);
        block.setOrientation(LinearLayout.VERTICAL);
        block.setPadding(0, dp(10), 0, dp(10));

        TextView tvTitle = new TextView(this);
        tvTitle.setText(title);
        tvTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        tvTitle.setTypeface(Typeface.DEFAULT_BOLD);
        tvTitle.setTextColor(colorTextPrimary());
        block.addView(tvTitle);

        TextView tvDesc = new TextView(this);
        tvDesc.setText(desc);
        tvDesc.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        tvDesc.setTextColor(colorTextSecondary());
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dlp.topMargin = dp(2);
        dlp.bottomMargin = dp(8);
        block.addView(tvDesc, dlp);

        LinearLayout segBar = new LinearLayout(this);
        segBar.setOrientation(LinearLayout.HORIZONTAL);
        segBar.setBackground(makeRounded(colorSubtleSurface(), dp(12), dp(1), colorBorder()));
        segBar.setPadding(dp(3), dp(3), dp(3), dp(3));

        int[] labels = { R.string.policy_off, R.string.policy_ask, R.string.policy_allow };
        int[] policies = {
            ApiBridgeLogic.POLICY_OFF,
            ApiBridgeLogic.POLICY_ASK,
            ApiBridgeLogic.POLICY_ALLOW
        };

        for (int i = 0; i < 3; i++) {
            final int pol = policies[i];
            TextView seg = new TextView(this);
            seg.setText(labels[i]);
            seg.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
            seg.setTypeface(Typeface.DEFAULT_BOLD);
            seg.setGravity(Gravity.CENTER);
            seg.setPadding(dp(8), dp(8), dp(8), dp(8));
            seg.setOnClickListener(v ->
                ApiBridgeHub.getInstance().setDomainPolicy(getApplicationContext(), domain, pol));
            domainSegmentButtons[domain][i] = seg;

            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i > 0) {
                slp.leftMargin = dp(3);
            }
            segBar.addView(seg, slp);
        }

        block.addView(segBar, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return block;
    }

    /* ======================== CARD 3: RUNTIME PERMISSIONS ======================== */

    private View buildPermissionsCard() {
        LinearLayout card = makeCard();
        card.addView(makeSectionTitle(getString(R.string.section_permissions_title)));
        card.addView(makeSectionDesc(getString(R.string.section_permissions_desc)));

        permNotificationsRow = addPermissionRow(
            card,
            getString(R.string.perm_notifications_title),
            getString(R.string.perm_notifications_desc),
            () -> {
                if (Build.VERSION.SDK_INT >= 33) {
                    requestPermissions(
                        new String[] { Manifest.permission.POST_NOTIFICATIONS },
                        REQ_PERM_NOTIFICATIONS);
                } else {
                    openAppNotificationSettings();
                }
            },
            false);

        card.addView(makeDivider());
        permLocationRow = addPermissionRow(
            card,
            getString(R.string.perm_location_title),
            getString(R.string.perm_location_desc),
            () -> requestPermissions(
                new String[] {
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
                },
                REQ_PERM_LOCATION),
            false);

        card.addView(makeDivider());
        permCameraRow = addPermissionRow(
            card,
            getString(R.string.perm_camera_title),
            getString(R.string.perm_camera_desc),
            () -> requestPermissions(
                new String[] { Manifest.permission.CAMERA },
                REQ_PERM_CAMERA),
            false);

        card.addView(makeDivider());
        permBluetoothRow = addPermissionRow(
            card,
            getString(R.string.perm_bluetooth_title),
            getString(R.string.perm_bluetooth_desc),
            () -> {
                if (Build.VERSION.SDK_INT >= 31) {
                    requestPermissions(
                        new String[] {
                            Manifest.permission.BLUETOOTH_SCAN,
                            Manifest.permission.BLUETOOTH_CONNECT
                        },
                        REQ_PERM_BLUETOOTH);
                }
            },
            false);

        card.addView(makeDivider());
        permWriteSettingsRow = addPermissionRow(
            card,
            getString(R.string.perm_write_settings_title),
            getString(R.string.perm_write_settings_desc),
            this::openWriteSettingsScreen,
            true);

        return card;
    }

    private PermRowViews addPermissionRow(
            LinearLayout parent,
            String title,
            String desc,
            Runnable onGrant,
            boolean isSettingsAction) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(10), 0, dp(10));

        LinearLayout info = new LinearLayout(this);
        info.setOrientation(LinearLayout.VERTICAL);

        TextView tvTitle = new TextView(this);
        tvTitle.setText(title);
        tvTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
        tvTitle.setTypeface(Typeface.DEFAULT_BOLD);
        tvTitle.setTextColor(colorTextPrimary());
        info.addView(tvTitle);

        TextView tvDesc = new TextView(this);
        tvDesc.setText(desc);
        tvDesc.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        tvDesc.setTextColor(colorTextSecondary());
        info.addView(tvDesc);

        TextView statusBadge = new TextView(this);
        statusBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        statusBadge.setTypeface(Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.topMargin = dp(4);
        info.addView(statusBadge, slp);

        row.addView(info, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView btn = new TextView(this);
        btn.setText(isSettingsAction ? R.string.btn_open_settings : R.string.btn_grant);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        btn.setTypeface(Typeface.DEFAULT_BOLD);
        btn.setTextColor(isDarkTheme ? Color.parseColor("#06281E") : Color.WHITE);
        btn.setBackground(makeRounded(colorAccent(), dp(10), 0, 0));
        btn.setPadding(dp(14), dp(8), dp(14), dp(8));
        btn.setOnClickListener(v -> onGrant.run());
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.leftMargin = dp(10);
        row.addView(btn, blp);

        parent.addView(row);
        return new PermRowViews(statusBadge, btn);
    }

    /* ======================== CARD 4: RECENT AUDIT LOG ======================== */

    private View buildAuditLogCard() {
        LinearLayout card = makeCard();

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hlp.bottomMargin = dp(10);

        TextView title = makeSectionTitle(getString(R.string.section_audit_title));
        header.addView(title, new LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        auditCountBadge = new TextView(this);
        auditCountBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        auditCountBadge.setTypeface(Typeface.DEFAULT_BOLD);
        auditCountBadge.setTextColor(colorTextSecondary());
        auditCountBadge.setBackground(makeRounded(colorSubtleSurface(), dp(8), dp(1), colorBorder()));
        auditCountBadge.setPadding(dp(8), dp(3), dp(8), dp(3));
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.rightMargin = dp(8);
        header.addView(auditCountBadge, clp);

        TextView clearBtn = new TextView(this);
        clearBtn.setText(R.string.btn_clear);
        clearBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        clearBtn.setTypeface(Typeface.DEFAULT_BOLD);
        clearBtn.setTextColor(colorTextPrimary());
        clearBtn.setBackground(makeRounded(colorSubtleSurface(), dp(8), dp(1), colorBorder()));
        clearBtn.setPadding(dp(12), dp(5), dp(12), dp(5));
        clearBtn.setOnClickListener(v -> ApiBridgeHub.getInstance().clearAuditLog());
        header.addView(clearBtn);

        card.addView(header, hlp);

        auditListContainer = new LinearLayout(this);
        auditListContainer.setOrientation(LinearLayout.VERTICAL);
        card.addView(auditListContainer, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return card;
    }

    /* ======================== LIVE STATE REFRESH ======================== */

    private void refreshAllState() {
        refreshHubBoundUi();
        refreshPermissionsUi();
    }

    private void refreshHubBoundUi() {
        ApiBridgeHub hub = ApiBridgeHub.getInstance();
        boolean enabled = hub.isGlobalEnabled(this);
        int packed = hub.getDomainPolicyPacked(this);
        int activeCalls = hub.getActiveCallCount();
        int sessions = hub.getActiveSessionCount();
        boolean fgsActive = hub.isFgsActive();

        updatingUi = true;
        try {
            masterSwitch.setChecked(enabled);
        } finally {
            updatingUi = false;
        }

        String fgsLabel = getString(fgsActive ? R.string.fgs_state_active : R.string.fgs_state_idle);
        runtimeStatusText.setText(getString(
            R.string.status_runtime_line,
            Integer.valueOf(sessions),
            Integer.valueOf(activeCalls),
            fgsLabel));

        boolean busy = (activeCalls > 0 || fgsActive);
        if (busy) {
            stopHardwareBtn.setTextColor(colorDanger());
            stopHardwareBtn.setBackground(makeRounded(colorDangerSoft(), dp(12), dp(1), colorDangerBorder()));
        } else {
            stopHardwareBtn.setTextColor(colorTextSecondary());
            stopHardwareBtn.setBackground(makeRounded(colorSubtleSurface(), dp(12), dp(1), colorBorder()));
        }

        for (int d = 0; d < ApiBridgeLogic.DOMAIN_COUNT; d++) {
            int curPol = ApiBridgeLogic.unpackDomainPolicy(packed, d);
            for (int i = 0; i < 3; i++) {
                TextView seg = domainSegmentButtons[d][i];
                if (seg == null) continue;
                boolean selected = (i == curPol);
                if (selected) {
                    if (curPol == ApiBridgeLogic.POLICY_ALLOW) {
                        seg.setTextColor(isDarkTheme ? Color.parseColor("#06281E") : Color.WHITE);
                        seg.setBackground(makeRounded(colorAccent(), dp(9), 0, 0));
                    } else if (curPol == ApiBridgeLogic.POLICY_ASK) {
                        seg.setTextColor(isDarkTheme ? Color.parseColor("#2B1A00") : Color.WHITE);
                        seg.setBackground(makeRounded(colorWarn(), dp(9), 0, 0));
                    } else {
                        seg.setTextColor(colorTextPrimary());
                        seg.setBackground(makeRounded(colorOffSelected(), dp(9), dp(1), colorBorder()));
                    }
                } else {
                    seg.setTextColor(colorTextSecondary());
                    seg.setBackground(null);
                }
            }
        }

        refreshAuditList(hub.getAuditSnapshot());
    }

    private void refreshAuditList(List<ApiPolicyStateLogic.AuditEntry> entries) {
        auditCountBadge.setText(String.valueOf(entries.size()));
        auditListContainer.removeAllViews();

        if (entries.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText(R.string.audit_empty);
            empty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
            empty.setTextColor(colorTextSecondary());
            empty.setPadding(0, dp(6), 0, dp(6));
            auditListContainer.addView(empty);
            return;
        }

        for (int i = 0; i < entries.size(); i++) {
            if (i > 0) {
                auditListContainer.addView(makeDivider());
            }
            ApiPolicyStateLogic.AuditEntry e = entries.get(i);
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setPadding(0, dp(8), 0, dp(8));

            LinearLayout top = new LinearLayout(this);
            top.setOrientation(LinearLayout.HORIZONTAL);
            top.setGravity(Gravity.CENTER_VERTICAL);

            TextView methodTv = new TextView(this);
            methodTv.setText(e.method);
            methodTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
            methodTv.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
            methodTv.setTextColor(colorTextPrimary());
            methodTv.setSingleLine(true);
            methodTv.setEllipsize(TextUtils.TruncateAt.END);
            top.addView(methodTv, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            boolean ok = (e.resultCode == ApiBridgeLogic.RESULT_OK);
            TextView resBadge = new TextView(this);
            resBadge.setText(ok ? "OK" : ApiBridgeLogic.resultCodeName(e.resultCode));
            resBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
            resBadge.setTypeface(Typeface.DEFAULT_BOLD);
            resBadge.setTextColor(ok ? colorAccent() : colorDanger());
            resBadge.setBackground(makeRounded(
                ok ? colorAccentSoft() : colorDangerSoft(), dp(6), 0, 0));
            resBadge.setPadding(dp(7), dp(2), dp(7), dp(2));
            top.addView(resBadge);
            row.addView(top);

            String meta = timeFmt.format(new Date(e.timestampMs))
                + "  ·  " + e.domainLabel()
                + "  ·  " + e.durationMs + " ms";
            if (!e.detail.isEmpty() && !ok) {
                meta = meta + "  ·  " + e.detail;
            }
            TextView metaTv = new TextView(this);
            metaTv.setText(meta);
            metaTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
            metaTv.setTextColor(colorTextSecondary());
            metaTv.setSingleLine(true);
            metaTv.setEllipsize(TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            mlp.topMargin = dp(2);
            row.addView(metaTv, mlp);

            auditListContainer.addView(row);
        }
    }

    private void refreshPermissionsUi() {
        boolean notifOk = ApiBridgeHub.hasNotificationPermission(this);
        updatePermRow(permNotificationsRow, notifOk, false);

        boolean locOk = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED
            || checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
        updatePermRow(permLocationRow, locOk, false);

        boolean camOk = checkSelfPermission(Manifest.permission.CAMERA)
            == PackageManager.PERMISSION_GRANTED;
        updatePermRow(permCameraRow, camOk, false);

        if (Build.VERSION.SDK_INT >= 31) {
            boolean btOk = checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN)
                    == PackageManager.PERMISSION_GRANTED
                && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                    == PackageManager.PERMISSION_GRANTED;
            updatePermRow(permBluetoothRow, btOk, false);
        } else {
            updatePermRow(permBluetoothRow, true, true);
        }

        boolean writeSettingsOk = Settings.System.canWrite(this);
        updatePermRow(permWriteSettingsRow, writeSettingsOk, false);
    }

    private void updatePermRow(PermRowViews row, boolean granted, boolean installTime) {
        if (row == null) return;
        if (granted) {
            row.statusBadge.setText(installTime
                ? R.string.perm_status_install_time
                : R.string.perm_status_granted);
            row.statusBadge.setTextColor(colorAccent());
            row.actionBtn.setVisibility(View.GONE);
        } else {
            row.statusBadge.setText(R.string.perm_status_denied);
            row.statusBadge.setTextColor(colorWarn());
            row.actionBtn.setVisibility(View.VISIBLE);
        }
    }

    private void refreshHostVerificationAsync() {
        ApiBridgeHub.getInstance().workerExecutor().execute(() -> {
            CompanionPackageVerifier.VerifiedPackage vp =
                CompanionPackageVerifier.verifySameSignaturePackage(
                    getApplicationContext(), ApiBridgeLogic.HOST_PACKAGE);
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed() || hostStatusBadge == null) {
                    return;
                }
                int textRes;
                int fg;
                int bg;
                int stroke;
                switch (vp.status) {
                    case OK:
                        textRes = R.string.host_status_verified;
                        fg = colorAccent();
                        bg = colorAccentSoft();
                        stroke = colorAccentBorder();
                        break;
                    case NOT_INSTALLED:
                        textRes = R.string.host_status_not_installed;
                        fg = colorWarn();
                        bg = colorWarnSoft();
                        stroke = colorWarnBorder();
                        break;
                    case DISABLED:
                        textRes = R.string.host_status_disabled;
                        fg = colorWarn();
                        bg = colorWarnSoft();
                        stroke = colorWarnBorder();
                        break;
                    case SIGNATURE_MISMATCH:
                        textRes = R.string.host_status_sig_mismatch;
                        fg = colorDanger();
                        bg = colorDangerSoft();
                        stroke = colorDangerBorder();
                        break;
                    default:
                        textRes = R.string.host_status_uid_invalid;
                        fg = colorDanger();
                        bg = colorDangerSoft();
                        stroke = colorDangerBorder();
                        break;
                }
                hostStatusBadge.setText(textRes);
                hostStatusBadge.setTextColor(fg);
                hostStatusBadge.setBackground(makeRounded(bg, dp(10), dp(1), stroke));
            });
        });
    }

    private void openWriteSettingsScreen() {
        Intent i = new Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS);
        i.setData(Uri.parse("package:" + getPackageName()));
        try {
            startActivity(i);
        } catch (RuntimeException ignored) {
        }
    }

    private void openAppNotificationSettings() {
        Intent i = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
        i.putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName());
        try {
            startActivity(i);
        } catch (RuntimeException ignored) {
        }
    }

    /* ======================== UI PRIMITIVES & THEME ======================== */

    private LinearLayout makeCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(makeRounded(colorCard(), dp(16), dp(1), colorBorder()));
        card.setPadding(dp(16), dp(16), dp(16), dp(16));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(14);
        card.setLayoutParams(lp);
        return card;
    }

    private TextView makeSectionTitle(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setTextColor(colorTextPrimary());
        return tv;
    }

    private TextView makeSectionDesc(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        tv.setTextColor(colorTextSecondary());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(3);
        lp.bottomMargin = dp(8);
        tv.setLayoutParams(lp);
        return tv;
    }

    private View makeDivider() {
        View v = new View(this);
        v.setBackgroundColor(colorBorder());
        v.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(1))));
        return v;
    }

    private GradientDrawable makeRounded(int fill, int radiusPx, int strokeWidthPx, int strokeColor) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(fill);
        gd.setCornerRadius(radiusPx);
        if (strokeWidthPx > 0) {
            gd.setStroke(strokeWidthPx, strokeColor);
        }
        return gd;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private static int getSystemBarInsetTop(WindowInsets insets) {
        if (Build.VERSION.SDK_INT >= 30) {
            Insets sb = insets.getInsets(WindowInsets.Type.systemBars());
            return sb.top;
        }
        return getSystemWindowInsetTopLegacy(insets);
    }

    private static int getSystemBarInsetBottom(WindowInsets insets) {
        if (Build.VERSION.SDK_INT >= 30) {
            Insets sb = insets.getInsets(WindowInsets.Type.systemBars());
            return sb.bottom;
        }
        return getSystemWindowInsetBottomLegacy(insets);
    }

    @SuppressWarnings("deprecation")
    private static int getSystemWindowInsetTopLegacy(WindowInsets insets) {
        return insets.getSystemWindowInsetTop();
    }

    @SuppressWarnings("deprecation")
    private static int getSystemWindowInsetBottomLegacy(WindowInsets insets) {
        return insets.getSystemWindowInsetBottom();
    }

    private int colorBg() {
        return Color.parseColor(isDarkTheme ? "#0E1013" : "#F4F5F7");
    }

    private int colorCard() {
        return Color.parseColor(isDarkTheme ? "#181B20" : "#FFFFFF");
    }

    private int colorSubtleSurface() {
        return Color.parseColor(isDarkTheme ? "#20242B" : "#F3F4F6");
    }

    private int colorOffSelected() {
        return Color.parseColor(isDarkTheme ? "#2D333E" : "#FFFFFF");
    }

    private int colorBorder() {
        return Color.parseColor(isDarkTheme ? "#2A2F38" : "#E2E5EB");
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

    private int colorAccentBorder() {
        return Color.parseColor(isDarkTheme ? "#065F46" : "#A7F3D0");
    }

    private int colorWarn() {
        return Color.parseColor(isDarkTheme ? "#FBBF24" : "#D97706");
    }

    private int colorWarnSoft() {
        return Color.parseColor(isDarkTheme ? "#451A03" : "#FFFBEB");
    }

    private int colorWarnBorder() {
        return Color.parseColor(isDarkTheme ? "#78350F" : "#FDE68A");
    }

    private int colorDanger() {
        return Color.parseColor(isDarkTheme ? "#F87171" : "#DC2626");
    }

    private int colorDangerSoft() {
        return Color.parseColor(isDarkTheme ? "#450A0A" : "#FEF2F2");
    }

    private int colorDangerBorder() {
        return Color.parseColor(isDarkTheme ? "#7F1D1D" : "#FECACA");
    }
}
