package com.antigravity.client;

import android.content.Context;

/**
 * v41: Settings for Zero-Config automatic region bypass (ag-autotunnel).
 * Enabled by default so users in geo-restricted regions do not need a
 * system-wide VPN or manual proxy keys.
 */
final class AutoTunnelSettings {

    private static final String PREFS = "auto_tunnel";
    private static final String KEY_ENABLED = "enabled";
    private static final String KEY_RELAY_URL = "relay_url";

    /** Local SOCKS5 inbound served by ag-autotunnel. */
    static final int SOCKS_PORT = 45161;
    /** Local HTTP control/status API served by ag-autotunnel. */
    static final int CONTROL_PORT = 45162;

    private AutoTunnelSettings() {}

    static boolean isEnabled(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_ENABLED, true);
    }

    static void setEnabled(Context ctx, boolean on) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_ENABLED, on).apply();
    }

    /** Optional project/personal WSS or HTTPS relay URL (empty = use built-in defaults/auto-pool). */
    static String getRelayUrl(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_RELAY_URL, "").trim();
    }

    static void setRelayUrl(Context ctx, String url) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY_RELAY_URL, url == null ? "" : url.trim()).apply();
    }
}
