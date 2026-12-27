package today.honkai.oronix.apibridge;

import android.app.Activity;
import android.os.Bundle;

/**
 * Local setup, per-domain policy ceiling, permission grant, and audit UI
 * (Stage 0 baseline stub).
 */
public final class ApiBridgeSetupActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ApiBridgeHub.getInstance().ensureInitialized(getApplicationContext());
    }
}
