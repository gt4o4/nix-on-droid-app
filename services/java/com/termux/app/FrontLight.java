package com.termux.app;

import android.accessibilityservice.AccessibilityService;
import android.annotation.SuppressLint;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.PixelFormat;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.PowerManager;
import android.provider.Settings;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.WindowManager.LayoutParams;

import java.lang.reflect.Method;

/**
 * Turns the front light of a Bigme tablet off once nobody has touched it for a while, and on again with the next
 * touch. The screen may stay on for good then: the panel holds its picture without power, the light does not.
 *
 * To the firmware the light is no part of the display. It goes on and off with the screen, no timer looks after
 * it, and any app may set it ({@code android.hwebook.Xrzebook}, which other devices do not have).
 *
 * All of this is on a thread of its own. Android waits five seconds for a window to take a touch and then ends an app
 * that is not in front, with every session in it, so the terminal must not keep this window waiting.
 */
class FrontLight extends BroadcastReceiver implements Runnable {

    /** After how long without a touch, in milliseconds; 0 leaves the light alone. */
    private static final String TIMEOUT = "front_light_timeout";
    private static final int DEFAULT_TIMEOUT = 5 * 60 * 1000;

    /**
     * What Bigme's apps make of {@code ColdValue} and {@code WarmValue}, the brightness that their user has chosen, on a
     * tablet with a colour panel. The firmware has the outcome in settings of its own, which Android shows to no app.
     */
    private static final int[] LEVELS = {
        0, 2, 20, 30, 40, 50, 60, 70, 80, 90, 102, 108, 114, 120, 126, 132, 138, 144, 150, 156, 162, 168, 174, 180, 188,
        192, 198, 204, 206, 208, 210, 212, 214, 216, 218, 220, 222
    };

    private static final String LOG_TAG = "FrontLight";

    private final Context mContext;
    private final PowerManager mPowerManager;
    private final WindowManager mWindowManager;
    private final View mWatcher;
    private final Handler mHandler;

    private final Object mLight;
    private final Method mSetCold;
    private final Method mSetWarm;

    /** Whether the next touch has to turn the light on. */
    private boolean mOff;

    /** @return null if this is no tablet of Bigme's. */
    static FrontLight start(AccessibilityService service) {
        try {
            FrontLight light = new FrontLight(service);
            light.mHandler.post(light::open);
            return light;
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }

    void stop() {
        mHandler.post(this::close);
    }

    @SuppressLint("PrivateApi")
    private FrontLight(AccessibilityService service) throws ReflectiveOperationException {
        Class<?> light = Class.forName("android.hwebook.Xrzebook");
        mLight = light.getConstructor().newInstance();
        mSetCold = light.getMethod("setColdlight", int.class);
        mSetWarm = light.getMethod("setWarmlight", int.class);

        mContext = service.getApplicationContext();
        mPowerManager = (PowerManager) mContext.getSystemService(Context.POWER_SERVICE);
        mWindowManager = (WindowManager) service.getSystemService(Context.WINDOW_SERVICE);
        mWatcher = new View(mContext) {
            @SuppressLint("ClickableViewAccessibility")
            @Override
            public boolean onTouchEvent(MotionEvent event) {
                touched();
                return false;
            }
        };

        HandlerThread thread = new HandlerThread(LOG_TAG);
        thread.start();
        mHandler = new Handler(thread.getLooper());
    }

    private void open() {
        // Android tells a window with this flag of each touch on the windows below it, but not where it was. A window
        // of an accessibility service lies above the keyboard and the status bar too. This one is never seen, and
        // no touch is lost to it.
        LayoutParams params = new LayoutParams(1, 1, LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH | LayoutParams.FLAG_NOT_TOUCHABLE | LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSPARENT);
        params.alpha = 0;
        params.setTitle(LOG_TAG);
        try {
            mWindowManager.addView(mWatcher, params);
        } catch (WindowManager.BadTokenException e) {
            // The service has been switched off again.
            return;
        }

        IntentFilter screen = new IntentFilter(Intent.ACTION_SCREEN_ON);
        screen.addAction(Intent.ACTION_SCREEN_OFF);
        mContext.registerReceiver(this, screen, null, mHandler);
        setOnUserInteraction(() -> mHandler.post(this::touched));
        onScreen();
    }

    private void close() {
        if (mWatcher.getParent() != null) {
            setOnUserInteraction(null);
            mContext.unregisterReceiver(this);
            mWindowManager.removeView(mWatcher);
            mHandler.removeCallbacks(this);
            if (mOff && mPowerManager.isInteractive()) turnOn();
        }
        mHandler.getLooper().quitSafely();
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        onScreen();
    }

    /** With the screen off, the light is the firmware's. With the screen on, it is as after a touch. */
    private void onScreen() {
        mOff = true;
        if (mPowerManager.isInteractive()) touched();
        else mHandler.removeCallbacks(this);
    }

    private void touched() {
        if (mOff) turnOn();
        mHandler.removeCallbacks(this);
        int timeout = setting(TIMEOUT, DEFAULT_TIMEOUT);
        if (timeout > 0) mHandler.postDelayed(this, timeout);
    }

    /** Nobody has touched the tablet for long enough. */
    @Override
    public void run() {
        mOff = true;
        set(0, 0);
    }

    private void turnOn() {
        mOff = false;
        set(level("ColdValue", 30), level("WarmValue", 0));
    }

    private int level(String name, int def) {
        return LEVELS[Math.max(0, Math.min(setting(name, def), LEVELS.length - 1))];
    }

    /** Android refuses an app the hidden settings that it knows. These are none, unless an update makes them so. */
    private int setting(String name, int def) {
        try {
            return Settings.System.getInt(mContext.getContentResolver(), name, def);
        } catch (SecurityException e) {
            return def;
        }
    }

    private void set(int cold, int warm) {
        try {
            mSetCold.invoke(mLight, cold);
            mSetWarm.invoke(mLight, warm);
        } catch (ReflectiveOperationException e) {
            Log.e(LOG_TAG, "Failed to set the front light", e);
        }
    }

    /**
     * No window hears of the keys that go to another one, so the terminal tells us of its own. It is in the app,
     * which this split is built without.
     */
    private static void setOnUserInteraction(Runnable runnable) {
        try {
            Class.forName("com.termux.app.TermuxActivity").getField("sOnUserInteraction").set(null, runnable);
        } catch (ReflectiveOperationException e) {
            Log.w(LOG_TAG, "The terminal does not tell of its keys", e);
        }
    }

}
