package com.antigravity.client;

import android.content.Context;

/** Lightweight UI, notification & power preferences. */
final class UiPrefs {

    private static final String PREFS = "ui_prefs";
    private static final String KEY_RAM_SAVER = "ram_saver";
    private static final String KEY_HOST_MODE = "host_mode";
    private static final String KEY_SMART_WAKELOCK = "smart_wakelock";
    private static final String KEY_AGENT_NOTIFY = "agent_notify";

    private UiPrefs() {}

    static boolean isRamSaver(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_RAM_SAVER, true);
    }

    static void setRamSaver(Context ctx, boolean value) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_RAM_SAVER, value).apply();
    }

    static boolean isHostMode(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_HOST_MODE, false);
    }

    static void setHostMode(Context ctx, boolean value) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_HOST_MODE, value).apply();
    }

    static boolean isSmartWakeLock(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_SMART_WAKELOCK, true);
    }

    static void setSmartWakeLock(Context ctx, boolean value) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_SMART_WAKELOCK, value).apply();
    }

    static boolean isAgentNotify(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_AGENT_NOTIFY, true);
    }

    static void setAgentNotify(Context ctx, boolean value) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_AGENT_NOTIFY, value).apply();
    }
}
