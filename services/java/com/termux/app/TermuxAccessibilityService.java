package com.termux.app;

import android.accessibilityservice.AccessibilityService;
import android.view.accessibility.AccessibilityEvent;

/**
 * An accessibility service that does nothing by itself. Android binds a service of this kind once it is switched
 * on in the settings, which keeps the app from being a cached one that may be killed and lets it start
 * activities from the background. It asks for no events, so nothing wakes it. What the settings can grant it
 * (res/xml/accessibility_service.xml here) is declared for the programs of the terminal and not used yet.
 */
public class TermuxAccessibilityService extends AccessibilityService {

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
    }

    @Override
    public void onInterrupt() {
    }

}
