package com.termux.app;

import android.annotation.SuppressLint;
import android.content.BroadcastReceiver;
import android.content.ContentProviderClient;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.IBinder;
import android.os.IInterface;
import android.os.Parcel;
import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Opens a content provider for a program of the terminal. Such a program, started with {@code app_process}, has
 * our UID but is no application to Android, and the activity manager hands a provider to applications only. It
 * broadcasts the authority and a binder to this receiver; the provider's own binder goes back through that
 * binder, and the program talks to the provider itself from then on, under our UID.
 *
 * {@code dhz} reaches Dhizuku this way, as this app and without Shizuku. The receiver is not exported: only our
 * own UID gets in, which is every program of the terminal and nothing else.
 */
public class ProviderDoor extends BroadcastReceiver {

    /** The authority of the provider to open. */
    public static final String EXTRA_AUTHORITY = "authority";
    /** The binder that takes the answer: the provider's binder or null, then what went wrong or null. */
    public static final String EXTRA_REPLY = "reply";
    /** The transaction that carries the answer. */
    public static final int REPLY = IBinder.FIRST_CALL_TRANSACTION;

    private static final String LOG_TAG = "ProviderDoor";

    /**
     * The providers we opened. They are never given back: Android keeps the process of a provider that has a
     * client. They are held unstable, so that the death of such a process is not ours too. One that died is
     * opened again: a proxy that nobody has called since does not know it yet, so it is asked.
     */
    private static final Map<String, IInterface> sProviders = new HashMap<>();
    private static final List<ContentProviderClient> sClients = new ArrayList<>();

    @Override
    public void onReceive(Context context, Intent intent) {
        Bundle extras = intent.getExtras();
        final String authority = extras == null ? null : extras.getString(EXTRA_AUTHORITY);
        final IBinder reply = extras == null ? null : extras.getBinder(EXTRA_REPLY);
        if (authority == null || reply == null) return;

        // Opening a provider may have to start its process first.
        final ContentResolver resolver = context.getApplicationContext().getContentResolver();
        final PendingResult pending = goAsync();
        new Thread(() -> {
            IBinder provider = null;
            String error = null;
            try {
                provider = open(resolver, authority);
                if (provider == null) error = "no provider answers to " + authority;
            } catch (Throwable e) {
                Log.e(LOG_TAG, "Failed to open " + authority, e);
                error = (e instanceof InvocationTargetException && e.getCause() != null ? e.getCause() : e).toString();
            }

            Parcel data = Parcel.obtain();
            try {
                data.writeStrongBinder(provider);
                data.writeString(error);
                reply.transact(REPLY, data, null, IBinder.FLAG_ONEWAY);
            } catch (Throwable e) {
                Log.w(LOG_TAG, "The program that asked for " + authority + " is gone", e);
            } finally {
                data.recycle();
                pending.finish();
            }
        }, "provider-door").start();
    }

    private static IBinder open(ContentResolver resolver, String authority) throws ReflectiveOperationException {
        synchronized (sProviders) {
            IInterface provider = sProviders.get(authority);
            if (provider == null || !provider.asBinder().pingBinder()) {
                provider = acquire(resolver, authority);
                if (provider == null) {
                    sProviders.remove(authority);
                    return null;
                }
                sProviders.put(authority, provider);
            }
            return provider.asBinder();
        }
    }

    /** The provider's own interface, which the public API keeps to itself. */
    @SuppressLint({"PrivateApi", "DiscouragedPrivateApi", "SoonBlockedPrivateApi"})
    private static IInterface acquire(ContentResolver resolver, String authority) throws ReflectiveOperationException {
        try {
            return (IInterface) ContentResolver.class.getMethod("acquireUnstableProvider", String.class).invoke(resolver, authority);
        } catch (NoSuchMethodException hidden) {
            // An Android that keeps this from apps. The client of the public API holds the same thing.
            ContentProviderClient client = resolver.acquireUnstableContentProviderClient(authority);
            if (client == null) return null;
            Field provider = ContentProviderClient.class.getDeclaredField("mContentProvider");
            provider.setAccessible(true);
            sClients.add(client); // closing it would give the provider back
            return (IInterface) provider.get(client);
        }
    }

}
