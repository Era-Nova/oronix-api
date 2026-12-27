package today.honkai.oronix.apibridge;

import android.app.Activity;
import android.os.Bundle;

/**
 * Translucent BAL-safe UI trampoline guarded by single-use 128-bit {@code actionToken}
 * (Stage 0 baseline stub).
 */
public final class ApiBridgeActionActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        finish();
    }
}
