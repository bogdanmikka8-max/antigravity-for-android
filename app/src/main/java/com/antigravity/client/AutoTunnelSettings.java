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
    private static final String KEY_WEAK_WIFI = "weak_wifi";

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

    /**
     * Returns true if input is a personal VPN URI (vless://, trojan://, ss://, vmess://)
     * or a subscription URL (http/https without an explicit proxy port and not /tunnel).
     */
    static boolean isPersonalTunnelInput(String raw) {
        if (raw == null) return false;
        String low = raw.trim().toLowerCase();
        if (low.startsWith("vless://") || low.startsWith("trojan://")
                || low.startsWith("ss://") || low.startsWith("vmess://")) {
            return true;
        }
        if ((low.startsWith("https://") || low.startsWith("http://")) && !low.contains("/tunnel")) {
            try {
                java.net.URI u = new java.net.URI(raw.trim());
                return u.getPort() <= 0 && u.getHost() != null && !u.getHost().isEmpty();
            } catch (Exception ignore) {
                return false;
            }
        }
        return false;
    }

    /** Optional project/personal WSS, subscription URL, or node URI (empty = auto-pool). */
    static String getRelayUrl(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_RELAY_URL, "").trim();
    }

    static void setRelayUrl(Context ctx, String url) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY_RELAY_URL, url == null ? "" : url.trim()).apply();
    }

    /** Weak Wi-Fi Boost: dual hot-standby tunnel, hedged dial, and stale-while-revalidate DNS cache. */
    static boolean isWeakWifiMode(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_WEAK_WIFI, true);
    }

    static void setWeakWifiMode(Context ctx, boolean on) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_WEAK_WIFI, on).apply();
    }
}
