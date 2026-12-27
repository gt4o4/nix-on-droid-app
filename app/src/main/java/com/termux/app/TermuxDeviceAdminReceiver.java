package com.termux.app;

import android.app.admin.DeviceAdminReceiver;

/**
 * Lets the app be made a device administrator, or the owner of a device or of a profile
 * ({@code dpm set-device-owner}, {@code dpm set-profile-owner}). It does nothing with that itself: the programs
 * of the terminal run under the same UID, and the device policy manager takes the owner by its UID.
 */
public class TermuxDeviceAdminReceiver extends DeviceAdminReceiver {
}
