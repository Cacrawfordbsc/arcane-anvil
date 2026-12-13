package forge.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import forge.download.ForkUpdater;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.UUID;

/** Stages only a user-selected, verified public self-update in Android's installer. */
public final class UpdateInstaller {
    private static final String TOKEN = "forge.app.update.TOKEN";
    private static final String ACTION = "forge.app.update.INSTALL_STATUS";
    // Only accessed on the Android UI thread, including the manifest receiver.
    private static UpdateInstaller active;
    private final Activity activity;
    private final PackageInstaller installer;
    private final String token = UUID.randomUUID().toString();
    private final Object commitLock = new Object();
    private volatile int sessionId = -1;
    private volatile boolean cancelled;
    private boolean handedOff;
    private AlertDialog dialog;

    private UpdateInstaller(Activity activity) {
        this.activity = activity;
        this.installer = activity.getPackageManager().getPackageInstaller();
    }

    static void start(Activity activity, ForkUpdater.AndroidIdentity identity, File apk,
                      long code, long size, String hash) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        if (!"com.arcaneanvil.app".equals(activity.getPackageName())
                || !activity.getPackageName().equals(identity.packageId())) return;
        if (active != null) {
            message(activity, "An Android installation is already in progress.");
            return;
        }
        if (!activity.getPackageManager().canRequestPackageInstalls()) {
            new AlertDialog.Builder(activity).setTitle("Allow update installation")
                    .setMessage("Android requires permission to install updates from Arcane Anvil. Open settings, allow this source, then return and check for updates again. The verified download can be reused.")
                    .setNegativeButton("Cancel", null).setPositiveButton("Open settings", (d, w) -> {
                        try {
                            activity.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                    Uri.parse("package:" + activity.getPackageName())));
                        } catch (RuntimeException e) { message(activity, "Open Android Settings and allow installation from Arcane Anvil, then retry."); }
                    }).show();
            return;
        }
        UpdateInstaller request = new UpdateInstaller(activity);
        active = request;
        request.dialog = new AlertDialog.Builder(activity).setTitle("Preparing verified update")
                .setMessage("Checking the APK again and preparing Android's installer…")
                .setNegativeButton("Cancel", (d, w) -> request.cancel()).setCancelable(false).show();
        Thread worker = new Thread(() -> request.stage(identity, apk, code, size, hash), "anvil-install-stage");
        worker.start();
    }

    private void stage(ForkUpdater.AndroidIdentity identity, File apk, long code, long size, String hash) {
        boolean committed = false;
        try {
            if (cancelled) return;
            if (code <= identity.versionCode() || size <= 0 || size > 2L * 1024 * 1024 * 1024
                    || !hash.matches("[0-9a-f]{64}")
                    || !Files.isRegularFile(apk.toPath(), LinkOption.NOFOLLOW_LINKS))
                throw new IOException("Invalid or non-newer update");
            identity.verifyArchive(apk, code);
            PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
            params.setAppPackageName(activity.getPackageName());
            params.setSize(size);
            if (Build.VERSION.SDK_INT >= 31) params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED);
            sessionId = installer.createSession(params);
            try (PackageInstaller.Session session = installer.openSession(sessionId)) {
                try (InputStream in = Files.newInputStream(apk.toPath(), LinkOption.NOFOLLOW_LINKS);
                     OutputStream out = session.openWrite("base.apk", 0, size)) {
                    ForkUpdater.copyVerified(in, out, size, hash);
                    session.fsync(out);
                }
                // Check the installed identity/version again before committing the exact verified bytes.
                if (code <= identity.versionCode()) throw new IOException("Installed version changed");
                synchronized (commitLock) {
                    if (cancelled) return;
                    Intent callback = new Intent(activity, StatusReceiver.class).setAction(ACTION).putExtra(TOKEN, token);
                    int flags = Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0;
                    PendingIntent result = PendingIntent.getBroadcast(activity, sessionId, callback, flags);
                    session.commit(result.getIntentSender());
                    committed = true;
                }
            }
        } catch (Exception ex) {
            activity.runOnUiThread(() -> finish("Could not prepare the verified update (" + ex.getClass().getSimpleName() + "). The download was retained. Check installation permission and storage, then retry."));
        } finally {
            if (!committed) abandon(installer, sessionId);
        }
    }

    /** A private, explicit mutable PendingIntent is needed for PackageInstaller's status extras. */
    public static final class StatusReceiver extends BroadcastReceiver {
        @Override public void onReceive(Context context, Intent intent) {
            if (!ACTION.equals(intent.getAction())) return;
            int id = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1);
            int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
            UpdateInstaller request = active;
            if (request == null || request.sessionId != id || !request.token.equals(intent.getStringExtra(TOKEN))) {
                // No foreground owner after process/activity destruction: do not launch UI in the background.
                if (status == PackageInstaller.STATUS_PENDING_USER_ACTION && id >= 0)
                    abandon(context.getPackageManager().getPackageInstaller(), id);
                return;
            }
            request.onStatus(intent, status);
        }
    }

    @SuppressWarnings("deprecation")
    private void onStatus(Intent intent, int status) {
        if (cancelled || activity.isFinishing() || activity.isDestroyed()) { cancel(); return; }
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent confirmation = intent.getParcelableExtra(Intent.EXTRA_INTENT);
            if (confirmation == null) { cancel(); message(activity, "Android did not provide an installation confirmation. Retry the update."); return; }
            dismiss();
            // Launch only from a fresh user action, not directly from a background receiver.
            dialog = new AlertDialog.Builder(activity).setTitle("Install verified update")
                    .setMessage("Android is ready to install the update. Confirm in the Android package installer. Arcane Anvil may close during installation.")
                    .setNegativeButton("Cancel", (d, w) -> cancel())
                    .setPositiveButton("Continue", (d, w) -> {
                        if (active != this || cancelled) return;
                        try { activity.startActivity(confirmation); handedOff = true; }
                        catch (RuntimeException ex) { cancel(); message(activity, "Unable to open Android's package installer. Retry the update."); }
                    }).setOnCancelListener(d -> cancel()).show();
        } else if (status == PackageInstaller.STATUS_SUCCESS) {
            finish("Android reports that the update was installed.");
        } else {
            finish("Android did not install the update (status " + status + "). The verified download was retained.");
        }
    }

    private void dismiss() { if (dialog != null) { dialog.dismiss(); dialog = null; } }
    private void finish(String text) {
        if (active != this) return;
        dismiss(); active = null;
        if (!activity.isFinishing() && !activity.isDestroyed()) message(activity, text);
    }
    private void cancel() {
        synchronized (commitLock) { cancelled = true; }
        dismiss(); if (active == this) active = null;
        abandon(installer, sessionId);
    }
    static void detach(Activity activity) {
        UpdateInstaller request = active;
        if (request == null || request.activity != activity) return;
        if (request.handedOff) { request.dismiss(); active = null; }
        else request.cancel();
    }
    private static void abandon(PackageInstaller installer, int id) {
        if (id >= 0) try { installer.abandonSession(id); } catch (RuntimeException ignored) { }
    }
    private static void message(Activity activity, String text) {
        if (!activity.isFinishing() && !activity.isDestroyed())
            new AlertDialog.Builder(activity).setTitle("Arcane Anvil updates").setMessage(text).setPositiveButton("OK", null).show();
    }
}
