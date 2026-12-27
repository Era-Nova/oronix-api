package today.honkai.oronix.apibridge;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.os.IBinder;
import today.honkai.oronix.api.ApiPolicyStateLogic;
import today.honkai.oronix.api.R;

/**
 * On-demand foreground service for Android 10-15 hardware leases (location, camera, sensors)
 * with dynamic permission-masked {@code foregroundServiceType} and a one-tap "Stop All"
 * kill-switch notification action.
 */
public final class ApiBridgeForegroundService extends Service {
    private static final String CHANNEL_FGS = "apibridge_hardware_fgs";
    private static final int NOTIF_ID = 1;

    private static final String ACTION_SYNC = "today.honkai.oronix.api.fgs.SYNC";
    private static final String ACTION_STOP_ALL = "today.honkai.oronix.api.fgs.STOP_ALL";
    private static final String EXTRA_FGS_MASK = "fgs_mask";
    private static final String EXTRA_LABEL = "fgs_label";

    private boolean foregroundActive = false;

    static void syncState(Context ctx, int fgsTypeMask, String label) {
        if (ctx == null) return;
        Context app = ctx.getApplicationContext();
        Intent intent = new Intent(app, ApiBridgeForegroundService.class);
        intent.setAction(ACTION_SYNC);
        intent.putExtra(EXTRA_FGS_MASK, fgsTypeMask);
        intent.putExtra(EXTRA_LABEL, label != null ? label : "");
        try {
            app.startForegroundService(intent);
        } catch (RuntimeException ignored) {
            /* Best-effort on OEM / Android 12+ background FGS restrictions. */
        }
    }

    static void stop(Context ctx) {
        if (ctx == null) return;
        try {
            ctx.getApplicationContext().stopService(
                new Intent(ctx.getApplicationContext(), ApiBridgeForegroundService.class));
        } catch (RuntimeException ignored) {
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        ApiBridgeHub.getInstance().ensureInitialized(getApplicationContext());
        String action = intent != null ? intent.getAction() : null;
        if (ACTION_STOP_ALL.equals(action)) {
            ApiBridgeHub.getInstance().stopAllActiveCalls(
                getString(R.string.stop_reason_notification));
            stopForegroundAndSelf();
            return START_NOT_STICKY;
        }

        ApiBridgeHub.FgsSnapshot snap = ApiBridgeHub.getInstance().getFgsSnapshot();
        int requestedMask = snap.combinedMask;
        String activeLabel = snap.label;
        if (requestedMask == 0 && intent != null) {
            requestedMask = intent.getIntExtra(EXTRA_FGS_MASK, 0);
        }
        if ((activeLabel == null || activeLabel.isEmpty()) && intent != null) {
            activeLabel = intent.getStringExtra(EXTRA_LABEL);
        }

        Notification notif = buildNotification(activeLabel, snap.leaseCount);
        int effectiveMask = computeEffectiveFgsMask(requestedMask);
        boolean entered = enterForegroundSafe(notif, effectiveMask);

        if (snap.leaseCount <= 0 || !entered) {
            stopForegroundAndSelf();
            return START_NOT_STICKY;
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onTimeout(int startId) {
        ApiBridgeHub.getInstance().onFgsTimeout();
        stopForegroundAndSelf();
    }

    @Override
    public void onTimeout(int startId, int fgsType) {
        ApiBridgeHub.getInstance().onFgsTimeout();
        stopForegroundAndSelf();
    }

    @Override
    public void onDestroy() {
        foregroundActive = false;
        super.onDestroy();
    }

    private Notification buildNotification(String label, int leaseCount) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) {
            NotificationChannel ch = new NotificationChannel(
                CHANNEL_FGS,
                getString(R.string.notif_channel_fgs),
                NotificationManager.IMPORTANCE_LOW);
            ch.setDescription(getString(R.string.notif_channel_fgs_desc));
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }

        Intent openSetup = new Intent(this, ApiBridgeSetupActivity.class);
        openSetup.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent contentPi = PendingIntent.getActivity(
            this,
            101,
            openSetup,
            PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        Intent stopIntent = new Intent(this, ApiBridgeForegroundService.class);
        stopIntent.setAction(ACTION_STOP_ALL);
        PendingIntent stopPi = PendingIntent.getService(
            this,
            102,
            stopIntent,
            PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        String body;
        if (label != null && !label.isEmpty()) {
            body = (leaseCount > 1)
                ? getString(R.string.fgs_notif_multi_text, label, Integer.valueOf(leaseCount))
                : label;
        } else {
            body = getString(R.string.fgs_notif_default_text);
        }

        Notification.Action stopAction = new Notification.Action.Builder(
            Icon.createWithResource(this, R.drawable.ic_launcher_mono),
            getString(R.string.action_stop_all),
            stopPi).build();

        return new Notification.Builder(this, CHANNEL_FGS)
            .setSmallIcon(R.drawable.ic_launcher_mono)
            .setContentTitle(getString(R.string.fgs_notif_title))
            .setContentText(body)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setContentIntent(contentPi)
            .addAction(stopAction)
            .build();
    }

    private int computeEffectiveFgsMask(int requestedMask) {
        boolean hasLoc = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED
            || checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
        boolean hasCam = checkSelfPermission(Manifest.permission.CAMERA)
            == PackageManager.PERMISSION_GRANTED;
        int normalizedReq = (requestedMask != 0) ? requestedMask : ApiCallContext.FGS_TYPE_SPECIAL_USE;
        return ApiPolicyStateLogic.computeEffectiveFgsMask(
            normalizedReq, hasLoc, hasCam, Build.VERSION.SDK_INT);
    }

    private boolean enterForegroundSafe(Notification notif, int effectiveMask) {
        int androidType = toAndroidFgsType(effectiveMask);
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                int type34 = (androidType != 0)
                    ? androidType
                    : ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE;
                startForeground(NOTIF_ID, notif, type34);
            } else if (androidType != 0) {
                startForeground(NOTIF_ID, notif, androidType);
            } else {
                startForeground(NOTIF_ID, notif);
            }
            foregroundActive = true;
            return true;
        } catch (RuntimeException firstErr) {
            /* Fall back to SPECIAL_USE on API 34+ or untyped on API 29-33 if a specific hardware type was rejected. */
            try {
                if (Build.VERSION.SDK_INT >= 34) {
                    startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
                } else {
                    startForeground(NOTIF_ID, notif);
                }
                foregroundActive = true;
                return true;
            } catch (RuntimeException ignored) {
                return false;
            }
        }
    }

    private static int toAndroidFgsType(int effectiveMask) {
        int out = 0;
        if ((effectiveMask & ApiPolicyStateLogic.FGS_MASK_LOCATION) != 0) {
            out |= ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION;
        }
        if ((effectiveMask & ApiPolicyStateLogic.FGS_MASK_CAMERA) != 0 && Build.VERSION.SDK_INT >= 30) {
            out |= ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA;
        }
        if ((effectiveMask & ApiPolicyStateLogic.FGS_MASK_SPECIAL_USE) != 0 && Build.VERSION.SDK_INT >= 34) {
            out |= ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE;
        }
        return out;
    }

    private void stopForegroundAndSelf() {
        if (foregroundActive) {
            stopForegroundCompat();
            foregroundActive = false;
        }
        stopSelf();
    }

    private void stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= 33) {
            stopForeground(STOP_FOREGROUND_REMOVE);
        } else {
            stopForegroundLegacy();
        }
    }

    @SuppressWarnings("deprecation")
    private void stopForegroundLegacy() {
        stopForeground(true);
    }
}
