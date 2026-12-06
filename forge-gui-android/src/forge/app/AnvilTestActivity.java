package forge.app;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.util.Log;
import forge.testing.AnvilTestRunner;
import java.io.File;

/** Opt-in benchmark launcher. Disabled in ordinary manifests; requires the DUMP permission. */
public final class AnvilTestActivity extends Activity {
    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (!"forge.app.dev".equals(getPackageName())) {
            finish();
            return;
        }
        final Intent intent = getIntent();
        final String id = intent.getStringExtra("run_id");
        try {
            if (id == null || !id.matches("[0-9a-f]{32}")) {
                throw new IllegalArgumentException("invalid run id");
            }
            File root = getExternalFilesDir("anvil-tests");
            if (root == null) throw new IllegalStateException("external files unavailable");
            File dir = new File(root, id);
            if (!dir.mkdir()) throw new IllegalStateException("run directory already exists or unavailable");
            AnvilTestRunner.enqueue(id, intent.getIntExtra("tokens", 101),
                    intent.getStringExtra("variant"), intent.getBooleanExtra("telemetry", false),
                    intent.getBooleanExtra("low_memory", true), intent.getLongExtra("seed", 42L), dir);
            Log.i("AnvilTest", "ANVIL_TEST " + id + " accepted");
            startActivity(new Intent(this, Main.class));
        } catch (RuntimeException e) {
            Log.e("AnvilTest", "ANVIL_TEST " + id + " launcher_error", e);
        } finally {
            finish();
        }
    }
}
