package com.termux.app;

import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;

import com.termux.shared.termux.TermuxConstants;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A command that somebody outside this process has us start, on what the caller itself was started on: its files, its
 * pipes, its terminal. {@link ShellLauncher} is the caller, and gets here through {@link ShellIdentity} if the command
 * is to have the shell user's permissions, and through {@link ShellControlService} if not.
 * <p>
 * Android lets nobody put a descriptor into an intent, but it lets a binder through. Over the caller's we ask for the
 * command and the descriptors, and the command then runs on them with nothing in between.
 */
final class ShellCommand {

    static {
        // The app has no native code of its own: terminal-emulator/src/main/jni/shell-command.c.
        System.loadLibrary("termux");
    }

    /** What we ask of the caller: a command, and what it runs on. */
    static final int CALLER_GET = IBinder.FIRST_CALL_TRANSACTION;
    /** What we tell the caller: that it runs, with a {@link Control} and the controlling end of a terminal of ours. */
    static final int CALLER_STARTED = IBinder.FIRST_CALL_TRANSACTION + 1;
    /** What we tell the caller: that it ended, and how. */
    static final int CALLER_ENDED = IBinder.FIRST_CALL_TRANSACTION + 2;

    /** How a shell says that a command could not be started. */
    private static final int NOT_STARTED = 126;

    /** Passes signals on to the command, from the caller and when that is gone. Dies with this process. */
    private static final class Control extends Binder {
        private int mPid;

        synchronized void setPid(int pid) {
            mPid = pid;
        }

        synchronized void signal(int number) {
            if (mPid == 0) return;
            try {
                Os.kill(-mPid, number);
            } catch (ErrnoException ended) {
                // By itself.
            }
        }

        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
            if (code != FIRST_CALL_TRANSACTION) return false;
            signal(data.readInt());
            return true;
        }
    }

    private ShellCommand() {
    }

    /**
     * Starts the command that the caller names and returns when it has ended. One whose caller is gone is hung up on.
     *
     * @param word a word for the caller, which goes with our question
     * @param over what is to be done when the command has ended, before the caller hears of it, or when the caller is
     *             gone: both may happen
     */
    static void run(IBinder caller, long word, Runnable over) throws RemoteException {
        Control control = new Control();
        caller.linkToDeath(() -> {
            over.run();
            control.signal(OsConstants.SIGHUP);
        }, 0);
        int status = NOT_STARTED;
        String error = null;
        try {
            int pid = start(caller, word, control);
            if (pid == 0) return;
            status = waitFor(pid);
            // What it leaves running stays, whatever becomes of the caller.
            control.setPid(0);
        } catch (IOException | RuntimeException e) {
            error = e.toString();
        }
        over.run();
        Parcel ended = Parcel.obtain();
        ended.writeInt(status);
        ended.writeString(error);
        tell(caller, CALLER_ENDED, ended);
    }

    /** The PID, or 0 if the caller has nothing for us. */
    private static int start(IBinder caller, long word, Control control) throws RemoteException, IOException {
        List<ParcelFileDescriptor> open = new ArrayList<>();
        Parcel question = Parcel.obtain();
        Parcel answer = Parcel.obtain();
        try {
            question.writeStrongBinder(control);
            question.writeLong(word);
            if (!caller.transact(CALLER_GET, question, answer, 0)) return 0;
            answer.readException();
            String[] command = answer.createStringArray();
            if (command == null) return 0;
            // The caller's, if that is a program of the terminal. For one outside it is what a login has.
            String[] environment = answer.createStringArray();
            String directory = answer.readString();
            int umask = answer.readInt();
            int like = answer.readInt();
            if (environment == null) {
                Map<String, String> variables = new HashMap<>(System.getenv());
                variables.put("TERM", directory);
                environment = join(variables);
                directory = TermuxConstants.TERMUX_HOME_DIR_PATH;
                command = behind(ShellControlService.LOGIN, command);
            }

            int[] streams = new int[3];
            ParcelFileDescriptor terminal = null;
            int rows = answer.readInt();
            int columns = answer.readInt();
            if (rows > 0) {
                int[] ends = openTerminal(rows, columns);
                open.add(terminal = ParcelFileDescriptor.adoptFd(ends[0]));
                open.add(ParcelFileDescriptor.adoptFd(ends[1]));
                Arrays.fill(streams, ends[1]);
            }
            for (int i = 0; i < 3; i++) {
                if (answer.readInt() == 0) continue;
                ParcelFileDescriptor stream = answer.readFileDescriptor();
                open.add(stream);
                streams[i] = stream.getFd();
            }

            int pid = start(command, environment, directory, umask, like, streams[0], streams[1], streams[2]);
            control.setPid(pid);
            if (!caller.isBinderAlive()) control.signal(OsConstants.SIGHUP);

            Parcel started = Parcel.obtain();
            started.writeInt(terminal == null ? 0 : 1);
            if (terminal != null) started.writeFileDescriptor(terminal.getFileDescriptor());
            tell(caller, CALLER_STARTED, started);
            return pid;
        } finally {
            // Whoever reads what the command writes waits for the last of these to be closed, and the answer has its own.
            question.recycle();
            answer.recycle();
            for (ParcelFileDescriptor descriptor : open) descriptor.close();
        }
    }

    private static void tell(IBinder caller, int what, Parcel words) {
        Parcel answer = Parcel.obtain();
        try {
            caller.transact(what, words, answer, 0);
        } catch (RemoteException gone) {
            // Then it need not know.
        } finally {
            words.recycle();
            answer.recycle();
        }
    }

    private static String[] join(Map<String, String> variables) {
        List<String> joined = new ArrayList<>();
        for (Map.Entry<String, String> variable : variables.entrySet()) {
            joined.add(variable.getKey() + "=" + variable.getValue());
        }
        return joined.toArray(new String[0]);
    }

    private static String[] behind(String first, String[] rest) {
        List<String> all = new ArrayList<>(Arrays.asList(rest));
        all.add(0, first);
        return all.toArray(new String[0]);
    }

    /**
     * @param umask that of the command, or -1 for ours
     * @param like  a process whose priority it gets, or 0 for ours
     */
    private static native int start(String[] arguments, String[] environment, String directory, int umask, int like,
                                    int in, int out, int err) throws IOException;

    private static native int waitFor(int pid);

    /** The end that controls it, and the end for a command. */
    private static native int[] openTerminal(int rows, int columns) throws IOException;

}
