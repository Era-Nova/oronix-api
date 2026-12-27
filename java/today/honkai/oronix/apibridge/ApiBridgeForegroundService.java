package today.honkai.oronix.apibridge;

import android.app.Service;
import android.content.Intent;
import android.os.IBinder;

/**
 * On-demand foreground service for Android 14/15 location/camera/sensor hardware leases
 * with visible status notification and Stop kill-switch (Stage 0 baseline stub).
 */
public final class ApiBridgeForegroundService extends Service {
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        stopSelf(startId);
        return START_NOT_STICKY;
    }
}
