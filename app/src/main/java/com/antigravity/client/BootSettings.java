package com.antigravity.client;

import android.content.Context;
import android.content.SharedPreferences;

/**
* user-facing toggles for boot recovery. Defaults ON (the whole point
 * of — "перезагрузка телефона — стек поднимается сам"), but
 * switchable for people who boot their phone into airplane mode half the
 * day and do not want the stack warming up CPU/radio for nothing.
 */
final class BootSettings {

    private static final String PREFS = "antigravity";
    private static final String KEY = "boot_autostart";

    private BootSettings() {}

    static boolean isEnabled(Context ctx) {
        SharedPreferences p = ctx.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        return p.getBoolean(KEY, true); // default ON
    }

    static void setEnabled(Context ctx, boolean enabled) {
        SharedPreferences p = ctx.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        p.edit().putBoolean(KEY, enabled).apply();
    }
}
