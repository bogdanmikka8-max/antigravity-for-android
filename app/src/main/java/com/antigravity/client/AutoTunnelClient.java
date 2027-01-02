package com.antigravity.client;

import android.util.Log;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * v41: Lightweight client for the local ag-autotunnel daemon (127.0.0.1:45162).
 * Caches status briefly so ConnectRelay's hot path incurs zero HTTP overhead.
 */
final class AutoTunnelClient {

    private static final String TAG = "AutoTunnelClient";
    private static final long CACHE_TTL_READY_MS = 6000L;
    private static final long CACHE_TTL_PENDING_MS = 1000L;
    private static final long FAIL_DEBOUNCE_MS = 4000L;

    private static volatile long lastFetchMs;
    private static volatile JSONObject cachedStatus;
    private static volatile boolean bypassActive;
    private static volatile boolean searching;
    private static volatile String cachedMode = "";
    private static volatile String cachedCountry = "";
    private static volatile String cachedStandbyCountry = "";
    private static volatile int cachedLatencyMs = 0;
    private static volatile long lastFailNotifyMs;

    private AutoTunnelClient() {}

    /** Fast cached check: is ag-autotunnel actively tunneling traffic right now? */
    static boolean isBypassActive() {
        refreshIfStale();
        return bypassActive;
    }

    /** True while ag-autotunnel is still probing or searching for a live node. */
    static boolean isSearching() {
        refreshIfStale();
        return searching;
    }

    private static void refreshIfStale() {
        long now = System.currentTimeMillis();
        long ttl = bypassActive ? CACHE_TTL_READY_MS : CACHE_TTL_PENDING_MS;
        if (now - lastFetchMs > ttl) {
            fetchStatus();
        }
    }

    /**
     * Waits for ag-autotunnel to finish cold-start probe / node search
     * so early Google AI requests do not fail directly while a node is being picked.
     */
    static boolean waitUntilReady(long maxWaitMs) {
        long deadline = System.currentTimeMillis() + maxWaitMs;
        while (System.currentTimeMillis() < deadline) {
            JSONObject st = fetchStatus();
            if (st != null) {
                boolean ready = st.optBoolean("ready", false);
                String mode = st.optString("mode", "");
                if (ready) {
                    return "autopool".equals(mode) || "relay".equals(mode);
                }
                if (!"probing".equals(mode) && !"searching".equals(mode)) {
                    return false;
                }
            }
            try { Thread.sleep(350L); } catch (InterruptedException e) { return bypassActive; }
        }
        return bypassActive;
    }

    /** Forces immediate cache invalidation (e.g. after toggle/rotate). */
    static void invalidateCache() {
        lastFetchMs = 0L;
    }

    /**
     * Split-routing predicate: domains that require geo-supported egress
     * (Google AI / Cloud Code / Antigravity / OAuth). Everything else stays
     * direct unless a direct dial fails.
     */
    static boolean isGoogleAiHost(String host) {
        if (host == null) return false;
        String h = host.trim().toLowerCase();
        if (h.startsWith("[") && h.endsWith("]")) h = h.substring(1, h.length() - 1);
        return h.equals("googleapis.com") || h.endsWith(".googleapis.com")
                || h.equals("google.com") || h.endsWith(".google.com")
                || h.equals("gstatic.com") || h.endsWith(".gstatic.com")
                || h.equals("googleusercontent.com") || h.endsWith(".googleusercontent.com")
                || h.equals("antigravity.google") || h.endsWith(".antigravity.google")
                || h.equals("ai.google.dev") || h.endsWith(".ai.google.dev")
                || h.equals("withgoogle.com") || h.endsWith(".withgoogle.com")
                || h.equals("gvt1.com") || h.endsWith(".gvt1.com")
                || h.equals("gvt2.com") || h.endsWith(".gvt2.com")
                || h.equals("goog") || h.endsWith(".goog");
    }

    /** True for loopback and RFC1918 LAN hosts (never tunneled). */
    static boolean isLocalOrLan(String host) {
        if (host == null) return true;
        String h = host.trim().toLowerCase();
        if (h.equals("localhost") || h.equals("127.0.0.1") || h.equals("::1")
                || h.equals("[::1]") || h.startsWith("127.")
                || h.startsWith("10.") || h.startsWith("192.168.")) {
            return true;
        }
        if (h.startsWith("172.")) {
            int dot = h.indexOf('.', 4);
            if (dot > 4) {
                try {
                    int second = Integer.parseInt(h.substring(4, dot));
                    if (second >= 16 && second <= 31) return true;
                } catch (Exception ignore) {}
            }
        }
        return false;
    }

    static JSONObject fetchStatus() {
        HttpURLConnection c = null;
        try {
            URL u = new URL("http://127.0.0.1:" + AutoTunnelSettings.CONTROL_PORT + "/status");
            c = (HttpURLConnection) u.openConnection(Proxy.NO_PROXY);
            c.setConnectTimeout(1200);
            c.setReadTimeout(1500);
            c.setRequestMethod("GET");
            if (c.getResponseCode() == 200) {
                String body = readAll(c.getInputStream());
                JSONObject obj = new JSONObject(body);
                cachedStatus = obj;
                lastFetchMs = System.currentTimeMillis();
                String mode = obj.optString("mode", "direct");
                boolean ready = obj.optBoolean("ready", false);
                cachedMode = mode;
                cachedCountry = obj.optString("country", "");
                cachedStandbyCountry = obj.optString("standbyCountry", "");
                cachedLatencyMs = obj.optInt("latencyMs", 0);
                bypassActive = ready && ("autopool".equals(mode) || "relay".equals(mode));
                searching = !ready && ("probing".equals(mode) || "searching".equals(mode));
                return obj;
            }
        } catch (Exception ignore) {
            bypassActive = false;
            searching = false;
        } finally {
            if (c != null) c.disconnect();
        }
        lastFetchMs = System.currentTimeMillis();
        return null;
    }

    /** Non-blocking short network badge for notification & settings header. */
    static String shortBadge() {
        if (bypassActive) {
            if (!cachedCountry.isEmpty()) {
                String base = cachedLatencyMs > 0
                        ? "обход " + cachedCountry + " · " + cachedLatencyMs + " мс"
                        : "обход " + cachedCountry;
                return cachedStandbyCountry.isEmpty() ? base : base + " · 2x";
            }
            return "авто-обход";
        }
        if ("direct".equals(cachedMode)) return "напрямую";
        if (searching) return "подбор узла…";
        return "";
    }

    /** Human-readable Russian status line for SettingsActivity. */
    static String summaryLine(boolean enabled) {
        if (!enabled) return "выключен (работа напрямую)";
        JSONObject st = fetchStatus();
        if (st == null) return "запускается…";
        String mode = st.optString("mode", "probing");
        boolean ready = st.optBoolean("ready", false);
        String node = st.optString("activeNode", "");
        String country = st.optString("country", "");
        int latencyMs = st.optInt("latencyMs", 0);
        int poolSize = st.optInt("poolSize", 0);
        String detail = st.optString("detail", "");

        if ("direct".equals(mode)) {
            return "работает напрямую ✓ (регион поддерживается или включён VPN)";
        }
        if ("probing".equals(mode) || "searching".equals(mode)) {
            return detail.isEmpty() ? "подбор быстрого зарубежного канала…" : detail;
        }
        if ("relay".equals(mode) && ready) {
            return "релей проекта"
                    + (latencyMs > 0 ? " · " + latencyMs + " мс" : "")
                    + " ✓";
        }
        if ("autopool".equals(mode) && ready) {
            StringBuilder sb = new StringBuilder("авто-обход активен");
            if (!country.isEmpty()) sb.append(" · ").append(country);
            else if (!node.isEmpty()) sb.append(" · ").append(node);
            if (latencyMs > 0) sb.append(" · ").append(latencyMs).append(" мс");
            String standbyNode = st.optString("standbyNode", "");
            if (!standbyNode.isEmpty()) sb.append(" · горячий резерв: ").append(standbyNode);
            long uptimeSec = st.optLong("uptimeSec", 0L);
            if (uptimeSec >= 60) sb.append(" · ").append(uptimeSec / 60).append(" мин");
            int failovers = st.optInt("failovers", 0);
            if (failovers > 0) sb.append(" · перекл.: ").append(failovers);
            if (poolSize > 1) sb.append(" (пул: ").append(poolSize).append(")");
            sb.append(" ✓");
            return sb.toString();
        }
        if (!detail.isEmpty()) return detail;
        return "ожидание канала…";
    }

    /** Requests an immediate node rotation (blocking up to 35s). */
    static boolean rotateNode(boolean forceBypass) {
        HttpURLConnection c = null;
        try {
            String path = forceBypass ? "/rotate?force=1" : "/rotate";
            URL u = new URL("http://127.0.0.1:" + AutoTunnelSettings.CONTROL_PORT + path);
            c = (HttpURLConnection) u.openConnection(Proxy.NO_PROXY);
            c.setConnectTimeout(1500);
            c.setReadTimeout(35_000);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.getOutputStream().close();
            int code = c.getResponseCode();
            boolean ok = false;
            if (code == 200) {
                try {
                    String body = readAll(c.getInputStream());
                    JSONObject obj = new JSONObject(body);
                    ok = obj.optBoolean("ok", true);
                } catch (Exception ignore) {
                    ok = true;
                }
            }
            invalidateCache();
            fetchStatus();
            return ok;
        } catch (Exception e) {
            Log.w(TAG, "rotateNode failed: " + e);
            return false;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** Notifies ag-autotunnel of a transport failure so it fails over fast. */
    static void notifyFailureAsync() {
        long now = System.currentTimeMillis();
        if (now - lastFailNotifyMs < FAIL_DEBOUNCE_MS) return;
        lastFailNotifyMs = now;
        new Thread(() -> postQuiet("/fail"), "autotunnel-fail").start();
    }

    /** Fetches the discovered server pool for manual selection. */
    static org.json.JSONArray fetchNodes() {
        HttpURLConnection c = null;
        try {
            URL u = new URL("http://127.0.0.1:" + AutoTunnelSettings.CONTROL_PORT + "/nodes");
            c = (HttpURLConnection) u.openConnection(Proxy.NO_PROXY);
            c.setConnectTimeout(1500);
            c.setReadTimeout(2000);
            c.setRequestMethod("GET");
            if (c.getResponseCode() == 200) {
                JSONObject obj = new JSONObject(readAll(c.getInputStream()));
                org.json.JSONArray arr = obj.optJSONArray("nodes");
                if (arr != null) return arr;
            }
        } catch (Exception ignore) {
        } finally {
            if (c != null) c.disconnect();
        }
        return new org.json.JSONArray();
    }

    /** Switches ag-autotunnel to the selected pool index. */
    static boolean selectNode(int idx) {
        HttpURLConnection c = null;
        try {
            URL u = new URL("http://127.0.0.1:" + AutoTunnelSettings.CONTROL_PORT + "/select?idx=" + idx);
            c = (HttpURLConnection) u.openConnection(Proxy.NO_PROXY);
            c.setConnectTimeout(1500);
            c.setReadTimeout(12_000);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.getOutputStream().close();
            boolean ok = false;
            if (c.getResponseCode() == 200) {
                JSONObject obj = new JSONObject(readAll(c.getInputStream()));
                ok = obj.optBoolean("ok", false);
            }
            invalidateCache();
            fetchStatus();
            return ok;
        } catch (Exception ignore) {
            return false;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** Runs full end-to-end Google AI + Cloud Code + GitHub + IP diagnostics via /diag. */
    static JSONObject fetchDiag() {
        HttpURLConnection c = null;
        try {
            URL u = new URL("http://127.0.0.1:" + AutoTunnelSettings.CONTROL_PORT + "/diag");
            c = (HttpURLConnection) u.openConnection(Proxy.NO_PROXY);
            c.setConnectTimeout(1500);
            c.setReadTimeout(12_000);
            c.setRequestMethod("GET");
            if (c.getResponseCode() == 200) {
                return new JSONObject(readAll(c.getInputStream()));
            }
        } catch (Exception ignore) {
        } finally {
            if (c != null) c.disconnect();
        }
        return null;
    }

    /** Toggles Weak Wi-Fi Boost live inside the running ag-autotunnel daemon. */
    static void setWeakWifiModeAsync(boolean on) {
        invalidateCache();
        new Thread(() -> postQuiet("/weakwifi?on=" + (on ? "1" : "0")), "autotunnel-weakwifi").start();
    }

    /** Triggers a direct-vs-bypass re-probe (e.g. Wi-Fi <-> 4G or VPN toggled). */
    static void reprobeAsync() {
        invalidateCache();
        new Thread(() -> postQuiet("/reprobe"), "autotunnel-reprobe").start();
    }

    private static void postQuiet(String path) {
        HttpURLConnection c = null;
        try {
            URL u = new URL("http://127.0.0.1:" + AutoTunnelSettings.CONTROL_PORT + path);
            c = (HttpURLConnection) u.openConnection(Proxy.NO_PROXY);
            c.setConnectTimeout(1500);
            c.setReadTimeout(4000);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.getOutputStream().close();
            c.getResponseCode();
            invalidateCache();
        } catch (Exception ignore) {
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private static String readAll(InputStream in) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(1024);
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        return bos.toString(StandardCharsets.UTF_8.name());
    }
}
