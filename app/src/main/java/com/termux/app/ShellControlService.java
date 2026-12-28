package com.termux.app;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import com.termux.R;
import com.termux.shared.data.IntentUtils;
import com.termux.shared.logger.Logger;
import com.termux.shared.notification.NotificationUtils;
import com.termux.shared.termux.TermuxConstants;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

/**
 * Privileged shell control service gated by {@code android.permission.ACCESS_CONTENT_PROVIDERS_EXTERNALLY}, which the
 * shell user has (ADB / Shizuku {@code rish}) and no ordinary app can be granted.
 * Supports headless first-time bootstrap ({@code a.x.BOOTSTRAP}) and command execution ({@code a.x.EXEC})
 * inside the app's UID without requiring an unlocked display.
 */
public class ShellControlService extends Service {

    private static final String LOG_TAG = "ShellControlService";

    private PowerManager.WakeLock acquireWakeLock() {
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        if (pm == null) return null;
        PowerManager.WakeLock wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, TermuxConstants.TERMUX_PACKAGE_NAME + ":ShellControl");
        wl.setReferenceCounted(false);
        wl.acquire(60 * 60 * 1000L);
        return wl;
    }

    private static void releaseWakeLock(PowerManager.WakeLock wl) {
        if (wl != null && wl.isHeld()) {
            try {
                wl.release();
            } catch (Exception ignored) {
            }
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onCreate() {
        runStartForeground();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        runStartForeground();
        if (intent == null) {
            stopAndFinish(startId);
            return START_NOT_STICKY;
        }

        final String action = intent.getAction();
        final String bootstrapAction = TermuxConstants.TERMUX_PACKAGE_NAME + ".BOOTSTRAP";
        final String execAction = TermuxConstants.TERMUX_PACKAGE_NAME + ".EXEC";

        if (bootstrapAction.equals(action)) {
            final String bootstrapURL = IntentUtils.getStringExtraIfSet(
                intent, TermuxConstants.TERMUX_PACKAGE_NAME + ".BOOTSTRAP_URL", null);
            final PowerManager.WakeLock wl = acquireWakeLock();
            new Thread(() -> {
                try {
                    File statusFile = getStatusFile("bootstrap-status.txt");
                    writeText(statusFile, "RUNNING\n");
                    String result;
                    if (bootstrapURL == null || bootstrapURL.isEmpty()) {
                        result = "ERR: missing " + TermuxConstants.TERMUX_PACKAGE_NAME + ".BOOTSTRAP_URL extra\n";
                    } else {
                        String err = TermuxInstaller.installBootstrapHeadless(ShellControlService.this, bootstrapURL);
                        if (err != null) {
                            result = "ERR: " + err + "\n";
                        } else {
                            result = "EXTRACT_OK\n" + runThroughLogin("BOOT", new String[]{
                                TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + "/login", "true"
                            });
                        }
                    }
                    writeText(statusFile, result);
                } finally {
                    releaseWakeLock(wl);
                    stopAndFinish(startId);
                }
            }, "ax-shell-bootstrap").start();
            return START_NOT_STICKY;
        }

        if (execAction.equals(action)) {
            final String cmd = IntentUtils.getStringExtraIfSet(
                intent, TermuxConstants.TERMUX_PACKAGE_NAME + ".EXEC_CMD", null);
            final PowerManager.WakeLock wl = acquireWakeLock();
            new Thread(() -> {
                try {
                    File statusFile = getStatusFile("exec-status.txt");
                    writeText(statusFile, "RUNNING\n");
                    String result;
                    if (cmd == null || cmd.isEmpty()) {
                        result = "ERR: missing " + TermuxConstants.TERMUX_PACKAGE_NAME + ".EXEC_CMD extra\n";
                    } else {
                        result = runThroughLogin("EXEC", new String[]{
                            TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + "/login", "bash", "-lc", cmd
                        });
                    }
                    writeText(statusFile, result);
                } finally {
                    releaseWakeLock(wl);
                    stopAndFinish(startId);
                }
            }, "ax-shell-exec").start();
            return START_NOT_STICKY;
        }

        stopAndFinish(startId);
        return START_NOT_STICKY;
    }

    private String runThroughLogin(String tag, String[] argv) {
        try {
            Process proc = new ProcessBuilder(argv)
                .directory(TermuxConstants.TERMUX_FILES_DIR)
                .redirectErrorStream(true)
                .start();
            StringBuilder sb = new StringBuilder();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    sb.append(line).append('\n');
                }
            }
            int rc = proc.waitFor();
            sb.append(rc == 0 ? (tag + "_OK\n") : (tag + "_ERR_EXIT_" + rc + "\n"));
            return sb.toString();
        } catch (Exception e) {
            Logger.logStackTraceWithMessage(LOG_TAG, tag + " failed", e);
            return "ERR_" + tag + ": " + Logger.getStackTracesMarkdownString(null, Logger.getStackTracesStringArray(e)) + "\n";
        }
    }

    private File getStatusFile(String name) {
        File extDir = getExternalFilesDir(null);
        return extDir != null ? new File(extDir, name) : null;
    }

    private static void writeText(File file, String text) {
        if (file == null) return;
        try (FileOutputStream fos = new FileOutputStream(file)) {
            fos.write(text.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            Logger.logStackTraceWithMessage(LOG_TAG, "Failed writing " + file, e);
        }
    }

    private void stopAndFinish(final int startId) {
        new Handler(Looper.getMainLooper()).post(() -> {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                stopForeground(true);
            }
            stopSelf(startId);
        });
    }

    private void runStartForeground() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationUtils.setupNotificationChannel(
                this,
                TermuxConstants.TERMUX_RUN_COMMAND_NOTIFICATION_CHANNEL_ID,
                TermuxConstants.TERMUX_RUN_COMMAND_NOTIFICATION_CHANNEL_NAME,
                NotificationManager.IMPORTANCE_LOW);
            Notification.Builder builder = NotificationUtils.geNotificationBuilder(
                this,
                TermuxConstants.TERMUX_RUN_COMMAND_NOTIFICATION_CHANNEL_ID,
                Notification.PRIORITY_LOW,
                TermuxConstants.TERMUX_RUN_COMMAND_NOTIFICATION_CHANNEL_NAME,
                null, null, null, null,
                NotificationUtils.NOTIFICATION_MODE_SILENT);
            if (builder != null) {
                builder.setShowWhen(false);
                builder.setSmallIcon(R.drawable.ic_service_notification);
                builder.setColor(0xFF607D8B);
                startForeground(TermuxConstants.TERMUX_RUN_COMMAND_NOTIFICATION_ID, builder.build());
            }
        }
    }
}
