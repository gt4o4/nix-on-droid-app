package com.termux.app;

import android.annotation.SuppressLint;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.os.PowerManager;

import com.termux.shared.logger.Logger;

/**
 * Keeps the processor on while the device is at a wall charger, so that what runs in the terminal goes on with the
 * screen off. {@link TermuxService} has it for as long as it runs. The lock of {@code termux-wake-lock} is another
 * one: that is held on battery as well, and not every firmware heeds it.
 */
class ChargerWakeLock extends BroadcastReceiver {

    private static final String LOG_TAG = "ChargerWakeLock";

    /**
     * What Android calls the lock of its alarms. With the screen off, the firmware of Bigme's tablets goes by the name
     * of a wake lock alone, and this is the one name that it heeds whatever its settings are
     * ({@code PowerStandbyManager.needBlockSuperStandby}).
     */
    private static final String NAME = "*alarm*";

    private final Context mContext;

    private final PowerManager.WakeLock mWakeLock;

    ChargerWakeLock(Context context) {
        mContext = context;
        PowerManager pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
        mWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, NAME);
        mWakeLock.setReferenceCounted(false);
    }

    /**
     * Android sends the state of the battery at once, and again with every change. {@link Intent#ACTION_POWER_CONNECTED}
     * would not do: it does not come again when what looked like a USB port turns out to be a wall charger.
     */
    void start() {
        mContext.registerReceiver(this, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
    }

    void stop() {
        mContext.unregisterReceiver(this);
        mWakeLock.release();
    }

    @SuppressLint("WakelockTimeout")
    @Override
    public void onReceive(Context context, Intent intent) {
        boolean charger = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) == BatteryManager.BATTERY_PLUGGED_AC;
        if (charger == mWakeLock.isHeld()) return;

        if (charger) mWakeLock.acquire();
        else mWakeLock.release();
        Logger.logDebug(LOG_TAG, "Wake lock " + (charger ? "acquired" : "released"));
    }

}
