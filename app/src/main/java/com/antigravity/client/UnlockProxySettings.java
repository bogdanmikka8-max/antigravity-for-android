package com.antigravity.client;

import android.content.Context;
import android.content.SharedPreferences;

/**
* Toggle for the local loadCodeAssist interceptor (UnlockProxy). When on,
 * CoreService launches the engine with
 * --cloud_code_endpoint https://127.0.0.1:45159 and geo-ineligible tiers
 * are stripped from loadCodeAssist responses (JSON and protobuf), with a
 * free-tier fallback when the server hard-blocks with 403
 * UNSUPPORTED_LOCATION.
 */
final class UnlockProxySettings {

    private static final String PREFS = "unlock_proxy";

    private UnlockProxySettings() {}

    static boolean isEnabled(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean("enabled", true);
    }

    static void setEnabled(Context ctx, boolean on) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean("enabled", on).apply();
    }
}
