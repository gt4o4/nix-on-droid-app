package com.termux.app;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.RemoteException;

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
 * <p>
 * A command comes as text ({@code a.x.EXEC_CMD}), which {@code am} can send, and what it says goes to a file. Or the
 * caller sends a binder ({@code a.x.EXEC_CALLER}), and the command runs on the caller's own files, pipes and terminal,
 * see {@link ShellCommand}.
 */
public class ShellControlService extends Service {

    private static final String LOG_TAG = "ShellControlService";

    /** Gives what comes after it the terminal's environment, and is the user's shell alone. */
    static final String LOGIN = TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + "/login";

    private final Handler mHandler = new Handler(Looper.getMainLooper());

    /** How many commands run. While one does, the service keeps the app's process in the foreground. */
    private int mRunning;

    private int mLastStartId;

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
        mLastStartId = startId;
        if (intent == null) {
            stopIfIdle();
            return START_NOT_STICKY;
        }

        final String action = intent.getAction();
        final String bootstrapAction = TermuxConstants.TERMUX_PACKAGE_NAME + ".BOOTSTRAP";
        final String execAction = TermuxConstants.TERMUX_PACKAGE_NAME + ".EXEC";

        if (bootstrapAction.equals(action)) {
            final String bootstrapURL = IntentUtils.getStringExtraIfSet(
                intent, TermuxConstants.TERMUX_PACKAGE_NAME + ".BOOTSTRAP_URL", null);
            runInBackground("ax-shell-bootstrap", () -> {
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
                        result = "EXTRACT_OK\n" + runThroughLogin("BOOT", new String[]{LOGIN, "true"});
                    }
                }
                writeText(statusFile, result);
            });
            return START_NOT_STICKY;
        }

        if (execAction.equals(action)) {
            final String cmd = IntentUtils.getStringExtraIfSet(
                intent, TermuxConstants.TERMUX_PACKAGE_NAME + ".EXEC_CMD", null);
            final Bundle extras = intent.getExtras();
            final IBinder caller = extras == null ? null : extras.getBinder(TermuxConstants.TERMUX_PACKAGE_NAME + ".EXEC_CALLER");
            if (caller != null) {
                runInBackground("ax-shell-command", () -> {
                    try {
                        ShellCommand.run(caller, 0, () -> { });
                    } catch (RemoteException e) {
                        Logger.logStackTraceWithMessage(LOG_TAG, "The caller is gone", e);
                    }
                });
                return START_NOT_STICKY;
            }
            runInBackground("ax-shell-exec", () -> {
                File statusFile = getStatusFile("exec-status.txt");
                writeText(statusFile, "RUNNING\n");
                String result;
                if (cmd == null || cmd.isEmpty()) {
                    result = "ERR: missing " + TermuxConstants.TERMUX_PACKAGE_NAME + ".EXEC_CMD extra\n";
                } else {
                    result = runThroughLogin("EXEC", new String[]{LOGIN, "bash", "-lc", cmd});
                }
                writeText(statusFile, result);
            });
            return START_NOT_STICKY;
        }

        stopIfIdle();
        return START_NOT_STICKY;
    }

    private void runInBackground(String name, Runnable work) {
        mRunning++;
        final PowerManager.WakeLock wl = acquireWakeLock();
        new Thread(() -> {
            try {
                work.run();
            } catch (Throwable e) {
                // All terminal sessions hang on this process, and it would end with this.
                Logger.logStackTraceWithMessage(LOG_TAG, name + " failed", e);
            } finally {
                releaseWakeLock(wl);
                mHandler.post(() -> {
                    mRunning--;
                    stopIfIdle();
                });
            }
        }, name).start();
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

    private void stopIfIdle() {
        if (mRunning > 0) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            stopForeground(true);
        }
        // Not if there was another start since: Android ends the app when that one is not answered.
        stopSelf(mLastStartId);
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
