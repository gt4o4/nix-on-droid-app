package com.termux.app;

import android.app.Activity;
import android.app.Instrumentation;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Runs a command of the terminal with the shell user's permissions ({@code rish --lend}). Android lets the shell user
 * lend its permissions to a UID in which an instrumentation runs that it started, and this is that instrumentation:
 * while it lasts, Android answers a check of a lent permission for every program of the terminal as it does for the
 * shell user. It lasts as long as the command that it starts, see {@link ShellCommand}.
 * <p>
 * All terminal sessions hang on this process. Nothing may be thrown out of here, and we have to be started without a
 * restart (am's {@code --no-restart}): Android stops the app otherwise, at the start and at the end.
 */
public class ShellIdentity extends Instrumentation {

    /** The binder of the program that lends and names the command. */
    public static final String ARGUMENT_CALLER = "caller";

    private static final String LOG_TAG = "ShellIdentity";

    /**
     * How many of us there are. Android knows one instrumentation of a process, the one that was started last, and
     * whoever finishes ends the lending for all: so the last one does.
     */
    private static int sRunning;
    /**
     * When one of us last finished, by {@link SystemClock#elapsedRealtime()}. Another that Android had started by then
     * and that was not here yet is finished with it: the caller compares, and starts another.
     */
    private static long sFinished;

    private final AtomicBoolean mOver = new AtomicBoolean();
    private Bundle mArguments;

    @Override
    public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        mArguments = arguments;
        synchronized (ShellIdentity.class) {
            sRunning++;
        }
        start();
    }

    /** In a thread of its own. */
    @Override
    public void onStart() {
        try {
            long finished;
            synchronized (ShellIdentity.class) {
                finished = sFinished;
            }
            ShellCommand.run(mArguments.getBinder(ARGUMENT_CALLER), finished, this::over);
        } catch (Throwable e) {
            Log.e(LOG_TAG, "No command", e);
        }
        over();
    }

    private void over() {
        if (mOver.getAndSet(true)) return;
        synchronized (ShellIdentity.class) {
            if (--sRunning > 0) return;
            try {
                finish(Activity.RESULT_OK, new Bundle());
            } catch (Throwable e) {
                Log.e(LOG_TAG, "Failed to finish", e);
            }
            sFinished = SystemClock.elapsedRealtime();
        }
    }

}
