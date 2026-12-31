package com.antigravity.client;

import android.content.Context;

/**
 * User-configured optional proxy or Cloudflare Worker relay URL for outbound
 * engine traffic. Without user configuration, ConnectRelay runs automatically
 * with SmartDNS (DoH + IP cooldown) and Anti-DPI TLS splitting.
 *
 * Accepts:
 * - http://[user:pass@]host:port
 * - https://[user:pass@]host:port
 * - socks5://[user:pass@]host:port / socks5h://...
 * - wss://worker.workers.dev/tunnel[?token=...] (Cloudflare Worker relay)
 * - host:port (normalized to http://host:port)
 */
final class ProxySettings {

    private static final String PREFS = "proxy_settings";
    private static final String KEY = "proxy_url";

    private ProxySettings() {}

    static String get(Context ctx) {
        return normalize(ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY, "").trim());
    }

    static void set(Context ctx, String value) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY, value == null ? "" : value.trim()).apply();
    }

    static boolean isWorkerRelay(String proxyUrl) {
        if (proxyUrl == null || proxyUrl.isEmpty()) return false;
        String low = proxyUrl.toLowerCase();
        if (low.startsWith("wss://") || low.startsWith("ws://")) return true;
        return (low.startsWith("https://") || low.startsWith("http://")) && low.contains("/tunnel");
    }

    /** Returns null when valid, or a human-readable error. */
    static String validate(String raw) {
        String v = normalize(raw == null ? "" : raw.trim());
        if (v.isEmpty()) return null;
        java.net.URI uri;
        try {
            uri = new java.net.URI(v);
        } catch (Exception e) {
            return "Не похоже на адрес прокси или релея";
        }
        String scheme = uri.getScheme();
        if (scheme == null) return "Нужен протокол: http://, socks5:// или wss://";
        scheme = scheme.toLowerCase();
        if (!scheme.equals("http") && !scheme.equals("https")
                && !scheme.equals("socks5") && !scheme.equals("socks5h")
                && !scheme.equals("wss") && !scheme.equals("ws")) {
            return "Поддерживаются http://, https://, socks5://, socks5h:// и wss://";
        }
        if (uri.getHost() == null || uri.getHost().isEmpty()) {
            return "Укажите хост, например http://1.2.3.4:8080 или wss://my.workers.dev/tunnel";
        }
        if ((scheme.equals("http") || scheme.equals("https")
                || scheme.equals("socks5") || scheme.equals("socks5h"))
                && !isWorkerRelay(v) && uri.getPort() <= 0) {
            return "Укажите порт прокси, например http://user:pass@1.2.3.4:8080";
        }
        return null;
    }

    static String parseUser(java.net.URI u) {
        if (u == null) return null;
        String raw = u.getRawUserInfo();
        if (raw == null || raw.isEmpty()) return null;
        int colon = raw.indexOf(':');
        String part = colon >= 0 ? raw.substring(0, colon) : raw;
        try { return java.net.URLDecoder.decode(part, "UTF-8"); } catch (Exception e) { return part; }
    }

    static String parsePass(java.net.URI u) {
        if (u == null) return "";
        String raw = u.getRawUserInfo();
        if (raw == null) return "";
        int colon = raw.indexOf(':');
        if (colon < 0) return "";
        String part = raw.substring(colon + 1);
        try { return java.net.URLDecoder.decode(part, "UTF-8"); } catch (Exception e) { return part; }
    }

    private static String normalize(String v) {
        if (v.isEmpty()) return "";
        if (!v.contains("://")) return "http://" + v;
        return v;
    }

    static String normalizeForCompare(String raw) {
        return raw == null ? "" : normalize(raw.trim());
    }
}
