package forge.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import forge.gui.GuiBase;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;

public class Launcher extends Activity {
    private static final String LAST_ORIENTATION = "anvil_last_startup_orientation";
    private AlertDialog orientationDialog;
    private boolean launched;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Intent incoming = getIntent();
        // Preserve the existing resume and text-share paths. Benchmarks start Main directly.
        if (Main.hasLiveInstance() || Intent.ACTION_SEND.equals(incoming.getAction())) {
            launchMain(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
            return;
        }
        int current = getResources().getConfiguration().orientation;
        int fallback = current == Configuration.ORIENTATION_LANDSCAPE
                ? ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                : ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT;
        int previous = getPreferences(MODE_PRIVATE).getInt(LAST_ORIENTATION, fallback);
        final int[] selected = {previous == ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE ? 1 : 0};
        orientationDialog = new AlertDialog.Builder(this)
                .setTitle("Choose screen orientation")
                .setSingleChoiceItems(new String[]{"Portrait", "Landscape"}, selected[0],
                        (dialog, which) -> selected[0] = which)
                .setPositiveButton("Continue", (dialog, which) -> {
                    int orientation = selected[0] == 1
                            ? ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                            : ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT;
                    getPreferences(MODE_PRIVATE).edit().putInt(LAST_ORIENTATION, orientation).apply();
                    launchMain(orientation);
                })
                .setNegativeButton("Cancel", (dialog, which) -> finish())
                .setOnCancelListener(dialog -> finish())
                .create();
        orientationDialog.show();
    }

    private void launchMain(int orientation) {
        if (launched || isFinishing() || isDestroyed()) return;
        launched = true;
        Intent main = new Intent(Launcher.this, Main.class);
        main.setFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
        // Never request a different orientation on a session that is already running.
        if (!Main.hasLiveInstance() && orientation != ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED) {
            main.putExtra(Main.EXTRA_STARTUP_ORIENTATION, orientation);
        }
        startActivity(main);

        Intent intent = getIntent();
        sendIntent(intent, intent.getAction(), intent.getType());

        finish();
        overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out);
    }

    @Override
    protected void onDestroy() {
        if (orientationDialog != null) {
            orientationDialog.dismiss();
            orientationDialog = null;
        }
        super.onDestroy();
    }

    private void sendIntent(Intent intent, String action, String type) {
        if (Intent.ACTION_SEND.equals(action) && type != null) {
            final Handler handler = new Handler();
            handler.postDelayed(() -> {
                if ("text/plain".equals(type)) {
                    Uri textUri = intent.getParcelableExtra(Intent.EXTRA_STREAM);
                    if (textUri != null) {
                        try {
                            InputStream in = getContentResolver().openInputStream(textUri);
                            BufferedReader r = new BufferedReader(new InputStreamReader(in));
                            StringBuilder total = new StringBuilder();
                            for (String line; (line = r.readLine()) != null; ) {
                                total.append(line).append('\n');
                            }
                            GuiBase.getInterface().copyToClipboard(total.toString());
                        } catch (Exception e) {
                            e.printStackTrace();
                        }
                    } else {
                        try {
                            GuiBase.getInterface().copyToClipboard(intent.getStringExtra(Intent.EXTRA_TEXT));
                        } catch (Exception e) {
                            e.printStackTrace();
                        }
                    }
                }
            }, 1500);
        }
    }
    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        String action = intent.getAction();
        String type = intent.getType();

        if (Intent.ACTION_SEND.equals(action) && type != null) {
            new Handler(Looper.getMainLooper()).postDelayed(() -> {
                if ("text/plain".equals(type)) {
                    Uri textUri = intent.getParcelableExtra(Intent.EXTRA_STREAM);
                    if (textUri != null) {
                        try {
                            InputStream in = getContentResolver().openInputStream(textUri);
                            BufferedReader r = new BufferedReader(new InputStreamReader(in));
                            StringBuilder total = new StringBuilder();
                            for (String line; (line = r.readLine()) != null; ) {
                                total.append(line).append('\n');
                            }
                            GuiBase.getInterface().copyToClipboard(total.toString());
                        } catch (Exception e) {
                            e.printStackTrace();
                        }
                    } else {
                        try {
                            GuiBase.getInterface().copyToClipboard(intent.getStringExtra(Intent.EXTRA_TEXT));
                        } catch (Exception e) {
                            e.printStackTrace();
                        }
                    }
                }
            }, 1500);
        }
    }
}
