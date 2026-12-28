package com.termux.app;

import android.annotation.SuppressLint;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.os.RemoteException;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;

import com.termux.shared.termux.TermuxConstants;

import java.io.FileDescriptor;
import java.io.InterruptedIOException;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * No part of the app, but a program that app_process runs from its APK, as am.jar is one: has the app start a command
 * on what the program itself was started on, and returns its status. {@link ShellCommand} is the other end.
 * <p>
 * The shell user runs it as it is ({@code rish} from shared storage), and the command gets what a login has. A program
 * of the terminal comes with Shizuku's binder ({@code rish --lend}, {@link #run}), and the command is started as if by
 * it.
 * <p>
 * A terminal belongs to the session that it was opened for. One that we lead gives it up, and the command has it.
 * Anybody else's stays where it is: a command can still use it, and we pass on the signals that come from it to us. A
 * shell to type in needs one of its own, and we pass on what is typed and shown, as ssh does.
 */
public final class ShellLauncher extends Binder {

    private static final String APP = TermuxConstants.TERMUX_PACKAGE_NAME;
    private static final String ACTIVITIES = "android.app.IActivityManager";
    private static final String PACKAGES = "android.content.pm.IPackageManager";
    /** ActivityManager.INSTR_FLAG_NO_RESTART: Android stops the app first without it, and every session with it. */
    private static final int NO_RESTART = 1 << 3;
    /** A permission that no app of ours can have by itself, to see that Android did as we asked. */
    private static final String SAMPLE = "android.permission.FORCE_STOP_PACKAGES";

    private static final int FAILED = 120;

    private static final FileDescriptor[] STREAMS = {FileDescriptor.in, FileDescriptor.out, FileDescriptor.err};
    private static final int IN = 1;
    private static final int OUT = 1 << 1;

    private static final class Failure extends Exception {
        Failure(String message) {
            super(message);
        }
    }

    private final IBinder mShizuku;
    private boolean mLend;
    /** Whether the command is a shell to type in. */
    private boolean mTalk;
    private String[] mCommand;
    /** Which of our three are a terminal. */
    private int mTerminals;

    private final CountDownLatch mAsked = new CountDownLatch(1);
    private final CountDownLatch mOver = new CountDownLatch(1);
    private int mStatus;
    /** Takes signals for the command, once that runs. */
    private volatile IBinder mControl;
    /** The controlling end of a terminal that the app opened for the command. */
    private volatile ParcelFileDescriptor mTerminal;
    private Thread mScreen;
    /** Whether something is on its way from there to our terminal. */
    private volatile boolean mWriting;

    /** When we had Android start ShellIdentity, and who waits for another start of it. */
    private volatile long mStarted;
    private volatile CountDownLatch mAnother;

    private ShellLauncher(IBinder shizuku) {
        mShizuku = shizuku;
    }

    /** {@code [--lend] [--tty] [COMMAND [ARGUMENT...]]}, and without a command it is a shell. */
    public static void main(String[] arguments) {
        System.exit(run(arguments, null));
    }

    /** @param shizuku makes our calls to Android as the shell user, which is not us then */
    public static int run(String[] arguments, IBinder shizuku) {
        try {
            System.loadLibrary("termux");
            return new ShellLauncher(shizuku).launch(arguments);
        } catch (Throwable e) {
            say(e instanceof Failure ? e.getMessage() : String.valueOf(e));
            return FAILED;
        }
    }

    private static void say(String words) {
        System.err.println("rish: " + words);
    }

    private int launch(String[] arguments) throws Exception {
        int words = 0;
        for (; words < arguments.length; words++) {
            if (arguments[words].equals("--lend")) mLend = true;
            else if (arguments[words].equals("--tty")) mTalk = true;
            else break;
        }
        mCommand = Arrays.copyOfRange(arguments, words, arguments.length);
        if (mCommand.length == 0) mTalk = true;
        for (int i = 0; i < STREAMS.length; i++) {
            if (Os.isatty(STREAMS[i])) mTerminals |= 1 << i;
        }

        quietAppOps();
        catchSignals();
        Thread signals = new Thread(this::passSignals, "signals");
        signals.setDaemon(true);
        signals.start();
        start();
        if (!mAsked.await(10, TimeUnit.SECONDS)) throw new Failure(APP + " does not answer");
        mOver.await();
        if (mScreen != null) showRest();
        restore();
        return mStatus;
    }

    private void start() throws Exception {
        Bundle extras = new Bundle();
        if (!mLend) {
            extras.putBinder(APP + ".EXEC_CALLER", this);
            startService(extras);
            return;
        }
        extras.putBinder(ShellIdentity.ARGUMENT_CALLER, this);
        for (int tries = 0; ; tries++) {
            // Android lends to an instrumentation that came with one of these, and asks nothing else of it.
            Object connection = Class.forName("android.app.UiAutomationConnection").getConstructor().newInstance();
            mStarted = SystemClock.elapsedRealtime();
            try {
                if ((Boolean) call(ACTIVITIES, activities(), "startInstrumentation", new ComponentName(APP, ShellIdentity.class.getName()),
                    null, NO_RESTART, extras, null, connection, Process.myUid() / 100000, null)) return;
                throw new Failure("Android does not start ShellIdentity");
            } catch (NullPointerException notRunning) {
                // Without a restart Android wants the app to run already. Its service has it do so.
                if (tries == 0) startService(new Bundle());
                if (tries == 50) throw new Failure(APP + " does not start");
                Thread.sleep(100);
            }
        }
    }

    private void startService(Bundle extras) throws Exception {
        Intent intent = new Intent(APP + ".EXEC").putExtras(extras)
            .setComponent(new ComponentName(APP, ShellControlService.class.getName()));
        ComponentName service = (ComponentName) call(ACTIVITIES, activities(), "startService", null, intent, null, true,
            mShizuku != null || Process.myUid() == Process.SHELL_UID ? "com.android.shell" : APP, null, Process.myUid() / 100000);
        if (service == null) throw new Failure("Android knows no ShellControlService");
        // Android says no in the place of the name.
        if (!service.getPackageName().equals(APP)) throw new Failure(service.getClassName());
    }

    /** Lends every permission that the shell user has been granted, by name: with "all" the app would lose its own. */
    private void lend(int uid) throws Exception {
        PackageInfo shell = (PackageInfo) call(PACKAGES, service("package", PACKAGES), "getPackageInfo",
            "com.android.shell", PackageManager.GET_PERMISSIONS, Process.myUid() / 100000);
        List<String> granted = new ArrayList<>();
        for (int i = 0; i < shell.requestedPermissions.length; i++) {
            if ((shell.requestedPermissionsFlags[i] & PackageInfo.REQUESTED_PERMISSION_GRANTED) != 0) granted.add(shell.requestedPermissions[i]);
        }
        call(ACTIVITIES, activities(), "startDelegateShellPermissionIdentity", uid, granted.toArray(new String[0]));
        if ((Integer) call(ACTIVITIES, activities(), "checkPermission", SAMPLE, Process.myPid(), uid) != PackageManager.PERMISSION_GRANTED) {
            throw new Failure("Android took the order and lends nothing");
        }
    }

    @Override
    protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
        try {
            switch (code) {
                case ShellCommand.CALLER_GET:
                    IBinder control = data.readStrongBinder();
                    control.linkToDeath(() -> end(129, APP + " is gone, and the command with it"), 0);
                    mAsked.countDown();
                    if (mLend && data.readLong() >= mStarted) {
                        // Somebody else's ended while ours was on its way, and took it along (ShellIdentity). Another,
                        // and this one waits until that is there, so that nothing ends in between.
                        CountDownLatch another = new CountDownLatch(1);
                        mAnother = another;
                        start();
                        another.await(10, TimeUnit.SECONDS);
                        reply.writeNoException();
                        reply.writeStringArray(null);
                        return true;
                    }
                    if (mAnother != null) mAnother.countDown();
                    if (mLend) lend(getCallingUid());
                    reply.writeNoException();
                    answer(reply, getCallingUid() == Process.myUid());
                    mControl = control;
                    return true;
                case ShellCommand.CALLER_STARTED:
                    if (data.readInt() != 0) relay(data.readFileDescriptor());
                    return true;
                case ShellCommand.CALLER_ENDED:
                    int status = data.readInt();
                    String error = data.readString();
                    end(status, error);
                    return true;
                default:
                    return false;
            }
        } catch (Exception e) {
            end(FAILED, e instanceof Failure ? e.getMessage() : String.valueOf(e));
            reply.setDataPosition(0);
            reply.writeException(new IllegalStateException("The caller failed"));
            return true;
        }
    }

    /** The first word about it is the one that counts. */
    private synchronized void end(int status, String error) {
        if (mOver.getCount() == 0) return;
        if (error != null) say(error);
        mStatus = status;
        mOver.countDown();
    }

    /** @param ours whether we are a program of the terminal, whose surroundings the command is to have */
    private void answer(Parcel reply, boolean ours) throws ErrnoException {
        String terminal = System.getenv("TERM");
        reply.writeStringArray(!ours && mCommand.length > 0 && mCommand[0].startsWith("-") ? withShell(mCommand) : mCommand);
        reply.writeStringArray(ours ? environment() : null);
        reply.writeString(ours ? Os.readlink("/proc/self/cwd") : terminal == null ? "dumb" : terminal);
        int umask = Os.umask(077);
        Os.umask(umask);
        reply.writeInt(ours ? umask : -1);
        reply.writeInt(ours ? Process.myPid() : 0);

        boolean foreign = mTerminals != 0 && !leaveTerminal();
        boolean front = foreign && inForeground();
        boolean relay = front && mTalk && (mTerminals & (IN | OUT)) == (IN | OUT);
        int[] size = relay ? size() : new int[2];
        reply.writeInt(size[0]);
        reply.writeInt(size[1]);
        for (int i = 0; i < STREAMS.length; i++) {
            boolean isTerminal = (mTerminals & 1 << i) != 0;
            FileDescriptor stream = relay && isTerminal ? null : STREAMS[i];
            // Whoever is in the foreground reads the terminal, and the kernel sees to that within a session only.
            if (i == 0 && isTerminal && foreign && !front) stream = Os.open("/dev/null", OsConstants.O_RDONLY, 0);
            reply.writeInt(stream == null ? 0 : 1);
            if (stream != null) reply.writeFileDescriptor(stream);
        }
    }

    /** Options are for a shell. */
    private static String[] withShell(String[] options) {
        List<String> command = new ArrayList<>(Arrays.asList(options));
        command.add(0, "bash");
        return command.toArray(new String[0]);
    }

    private static String[] environment() {
        List<String> environment = new ArrayList<>();
        for (Map.Entry<String, String> variable : System.getenv().entrySet()) {
            environment.add(variable.getKey() + "=" + variable.getValue());
        }
        return environment.toArray(new String[0]);
    }

    private void relay(ParcelFileDescriptor terminal) {
        makeRaw();
        mTerminal = terminal;
        mScreen = new Thread(() -> copy(terminal.getFileDescriptor(), FileDescriptor.out), "screen");
        mScreen.setDaemon(true);
        mScreen.start();
        Thread keys = new Thread(() -> copy(FileDescriptor.in, terminal.getFileDescriptor()), "keys");
        keys.setDaemon(true);
        keys.start();
        // It may have changed since we were asked.
        resize(terminal.getFd());
    }

    /** What the command had shown when it ended. Something that it left running can keep its terminal open. */
    private void showRest() throws Exception {
        StructPollfd more = new StructPollfd();
        more.fd = mTerminal.getFileDescriptor();
        more.events = (short) OsConstants.POLLIN;
        do {
            mScreen.join(50);
        } while (mScreen.isAlive() && (mWriting || Os.poll(new StructPollfd[] {more}, 0) > 0));
    }

    private void copy(FileDescriptor from, FileDescriptor to) {
        byte[] bytes = new byte[8192];
        try {
            for (int length; (length = Os.read(from, bytes, 0, bytes.length)) > 0; ) {
                if (to == FileDescriptor.out) mWriting = true;
                for (int done = 0; done < length; ) done += Os.write(to, bytes, done, length - done);
                if (to == FileDescriptor.out) mWriting = false;
            }
        } catch (ErrnoException | InterruptedIOException closed) {
            // The command's end of its terminal, or ours.
        }
    }

    /** What the terminal or somebody else tells us is meant for the command. */
    private void passSignals() {
        while (true) {
            int number = nextSignal();
            if (number == OsConstants.SIGWINCH && mTerminal != null) {
                resize(mTerminal.getFd());
            } else if (mControl != null) {
                signal(number);
                if (number == OsConstants.SIGTSTP) {
                    // From us it means nothing to a command that has no terminal of its own; this it cannot ignore.
                    signal(OsConstants.SIGSTOP);
                    stop();
                    signal(OsConstants.SIGCONT);
                }
            } else if (number != OsConstants.SIGWINCH && number != OsConstants.SIGCONT) {
                System.exit(128 + number);
            }
        }
    }

    private void signal(int number) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInt(number);
            mControl.transact(FIRST_CALL_TRANSACTION, data, reply, 0);
        } catch (RemoteException gone) {
            // And we hear of that.
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private Object activities() throws Exception {
        return service("activity", ACTIVITIES);
    }

    private Object service(String name, String type) throws Exception {
        IBinder service = (IBinder) call("android.os.ServiceManager", null, "getService", name);
        return call(type + "$Stub", null, "asInterface", mShizuku == null ? service : behindShizuku(service));
    }

    /** The service as Shizuku's server sees it, which is the shell user: ShizukuApiConstants.BINDER_TRANSACTION_transact. */
    private IBinder behindShizuku(IBinder service) {
        return (IBinder) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {IBinder.class}, (proxy, method, arguments) -> {
            if (method.getName().equals("queryLocalInterface")) return null;
            if (!method.getName().equals("transact")) return method.invoke(service, arguments);
            Parcel data = (Parcel) arguments[1];
            Parcel wrapped = Parcel.obtain();
            try {
                wrapped.writeInterfaceToken("moe.shizuku.server.IShizukuService");
                wrapped.writeStrongBinder(service);
                wrapped.writeInt((Integer) arguments[0]);
                wrapped.writeInt((Integer) arguments[3]);
                wrapped.appendFrom(data, 0, data.dataSize());
                return mShizuku.transact(FIRST_CALL_TRANSACTION, wrapped, (Parcel) arguments[2], 0);
            } finally {
                wrapped.recycle();
            }
        });
    }

    /** One of Android's own methods, by name and number of arguments; a number is fitted to the parameter it meets. */
    private static Object call(String type, Object target, String name, Object... arguments) throws Exception {
        for (Method method : Class.forName(type).getDeclaredMethods()) {
            Class<?>[] types = method.getParameterTypes();
            if (!method.getName().equals(name) || types.length != arguments.length) continue;
            Object[] fitted = arguments.clone();
            for (int i = 0; i < fitted.length; i++) {
                if (types[i] == long.class && fitted[i] instanceof Integer) fitted[i] = ((Integer) fitted[i]).longValue();
            }
            method.setAccessible(true);
            try {
                return method.invoke(target, fitted);
            } catch (InvocationTargetException e) {
                if (e.getCause() instanceof Exception) throw (Exception) e.getCause();
                throw e;
            }
        }
        throw new NoSuchMethodException(type + "." + name + " with " + arguments.length + " arguments");
    }

    /**
     * A reply that noted an app op makes the client report a stack trace under its package name, which a program without
     * an app has none of: the report fails and takes the reply with it. No sampling, no report.
     */
    @SuppressLint("BlockedPrivateApi") // Blocked for apps, and here is none.
    private static void quietAppOps() {
        try {
            Object none = Class.forName("com.android.internal.app.MessageSamplingConfig")
                .getConstructor(int.class, int.class, long.class).newInstance(-1, 0, Long.MAX_VALUE);
            Field config = Class.forName("android.app.AppOpsManager").getDeclaredField("sConfig");
            config.setAccessible(true);
            config.set(null, none);
        } catch (ReflectiveOperationException | RuntimeException older) {
            // An Android without the sampling has nothing to switch off.
        }
    }

    /** Gives up the terminal of our session, if we lead that. */
    private static native boolean leaveTerminal();

    /** Whether the terminal's keys are for us. */
    private static native boolean inForeground();

    /** Rows and columns of our terminal. */
    private static native int[] size();

    /** Gives another terminal the size of ours. */
    private static native void resize(int terminal);

    /** Has our terminal pass on each key as it is, until {@link #restore}. */
    private static native void makeRaw();

    private static native void restore();

    private static native void catchSignals();

    /** Waits for one. */
    private static native int nextSignal();

    /** Stops this program as its terminal would have, until it is told to go on. */
    private static native void stop();

}
