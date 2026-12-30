package com.termux.app;

import android.accessibilityservice.AccessibilityService;
import android.content.Intent;
import android.view.accessibility.AccessibilityEvent;

/**
 * An accessibility service that asks for no events. Android binds a service of this kind once it is switched on in
 * the settings, which keeps the app from being a cached one that may be killed and lets it start activities from
 * the background. On a tablet of Bigme's it also has the {@link FrontLight}. What the settings can grant it
 * (res/xml/accessibility_service.xml here) is declared for the programs of the terminal and not used yet.
 */
public class TermuxAccessibilityService extends AccessibilityService {

    /** Null on any other device. */
    private FrontLight mFrontLight;

    @Override
    protected void onServiceConnected() {
        mFrontLight = FrontLight.start(this);
    }

    @Override
    public boolean onUnbind(Intent intent) {
        if (mFrontLight != null) mFrontLight.stop();
        mFrontLight = null;
        return super.onUnbind(intent);
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
    }

    @Override
    public void onInterrupt() {
    }

}
