package com.fiveg.bandpilot;

import android.app.Application;
import android.content.Context;
import rikka.shizuku.ShizukuProvider;

/**
 * Disables Shizuku's automatic Sui bootstrap before any ContentProvider starts.
 * Sui is not installed on this phone, and Shizuku's Sui probe uses hidden ServiceManager
 * reflection that newer Android releases can reject; Shizuku itself does not need it.
 */
public class PilotApp extends Application {
    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(base);
        DebugLog.init(base);
        DebugLog.step("PilotApp.attachBaseContext");
        try {
            ShizukuProvider.disableAutomaticSuiInitialization();
            DebugLog.step("Sui auto-init disabled");
        } catch (Throwable t) {
            DebugLog.log("disableAutomaticSuiInitialization failed", t);
        }
        final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, throwable) -> {
            DebugLog.log("UNCAUGHT on " + thread.getName(), throwable);
            if (previous != null) previous.uncaughtException(thread, throwable);
        });
    }

    @Override
    public void onCreate() {
        super.onCreate();
        DebugLog.init(this);
        DebugLog.step("PilotApp.onCreate");
    }
}
