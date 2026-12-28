package com.termux.app;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;

import java.util.HashSet;
import java.util.Set;

/**
 * Lets the shell user lend its permissions to the terminal ({@code rish --lend}). Android has it do that only for a
 * UID in which an instrumentation runs that it started, and this is that instrumentation. The lending itself is
 * between the shell user's program and Android: while it lasts, Android answers a check of a lent permission for
 * every program of the terminal as it does for the shell user.
 * <p>
 * The program hands us a binder of its own and we end when that dies, for the lending ends with us and not with the
 * program. Android starts one that never ended again in the app's next process, where the binder is dead already.
 * <p>
 * All terminal sessions hang on this process. Nothing may be thrown out of here, and the program has to start us
 * without a restart (am's {@code --no-restart}): Android stops the app otherwise, at the start and at the end.
 */
public class ShellIdentity extends Instrumentation implements IBinder.DeathRecipient {

    /** The binder of the shell user's program. */
    public static final String ARGUMENT_SHELL = "shell";

    private static final String LOG_TAG = "ShellIdentity";

    /** A permission of the shell user that no app like ours can hold by itself. */
    private static final String LENT = "android.permission.FORCE_STOP_PACKAGES";

    /**
     * The programs that lend to us now. Each has an instance of its own here, but Android knows one instrumentation
     * of a process, the one that was started last: whoever ends it ends the lending for all, so the last one does.
     */
    private static final Set<IBinder> sShells = new HashSet<>();

    /** Kept, since the news of its death goes with the object. */
    private IBinder mShell;

    @Override
    public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        try {
            mShell = arguments.getBinder(ARGUMENT_SHELL);
            synchronized (sShells) {
                mShell.linkToDeath(this, 0);
                sShells.add(mShell);
            }
        } catch (Throwable e) {
            Log.w(LOG_TAG, "No program of the shell user to lend us anything", e);
            binderDied();
        }
    }

    @Override
    public void binderDied() {
        synchronized (sShells) {
            sShells.remove(mShell);
        }
        end(20);
    }

    /**
     * Ends the instrumentation if nobody lends to us any more. Android may have kept this process frozen, and then
     * the news of one program's death comes together with the start of the next: permissions that are still lent are
     * either those of the next one, which will be here in a moment, or left over by a program that was killed.
     */
    private void end(int tries) {
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            synchronized (sShells) {
                if (!sShells.isEmpty()) return;
            }
            try {
                if (tries > 0 && getContext().checkCallingOrSelfPermission(LENT) == PackageManager.PERMISSION_GRANTED) {
                    end(tries - 1);
                } else {
                    finish(Activity.RESULT_OK, new Bundle());
                }
            } catch (Throwable e) {
                Log.e(LOG_TAG, "Failed to finish", e);
            }
        }, 50);
    }

}
