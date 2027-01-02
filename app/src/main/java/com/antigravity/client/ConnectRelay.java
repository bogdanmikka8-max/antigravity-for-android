package com.antigravity.client;

import android.content.Context;
import android.util.Log;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Local plain-HTTP CONNECT / forward proxy on 127.0.0.1:45160 (Direct-First).
 *
 * Routing priority:
 * 1. Manual user proxy (http://, https://, socks5://, socks5h://)
 * 2. Built-in Zero-Config Auto-Bypass (ag-autotunnel on 127.0.0.1:45161) ONLY
 *    for Google AI hosts when direct access is geo-blocked (Direct-First)
 * 3. Direct TCP socket via system DNS
 */
final class ConnectRelay {

    private static final String TAG = "ConnectRelay";
    static final int PORT = CoreService.RELAY_UI_PORT;

    private final Context ctx;
    private ServerSocket server;
    private ExecutorService pool;
    private volatile boolean running;
    private static volatile String lastMode = "не запускался";
    private static final AtomicInteger activeTunnels = new AtomicInteger();
    private static final AtomicLong totalErrors = new AtomicLong();

    ConnectRelay(Context ctx) { this.ctx = ctx; }

    static String status() {
        return lastMode + " (активных: " + activeTunnels.get()
                + ", ошибок: " + totalErrors.get() + ")";
    }

    static void clearNetworkCaches() {
        AutoTunnelClient.invalidateCache();
    }

    static void markDpiOrNetworkIssue(String host) {
        if (host != null && AutoTunnelClient.isGoogleAiHost(host)) {
            AutoTunnelClient.notifyFailureAsync();
        }
    }

    /** True when outbound traffic for this host should go through proxy or active autotunnel. */
    static boolean shouldUseTunnel(Context ctx, String host) {
        if (!ProxySettings.get(ctx).isEmpty()) return true;
        return AutoTunnelSettings.isEnabled(ctx)
                && !AutoTunnelClient.isLocalOrLan(host)
                && AutoTunnelClient.isGoogleAiHost(host)
                && (AutoTunnelClient.isBypassActive() || AutoTunnelClient.isSearching());
    }

    synchronized boolean start() {
        if (server != null) return true;
        try {
            server = new ServerSocket();
            server.setReuseAddress(true);
            server.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), PORT), 64);
            pool = Executors.newCachedThreadPool(r -> {
                Thread t = new Thread(r, "relay-worker");
                t.setDaemon(true);
                return t;
            });
            running = true;
            Thread acceptor = new Thread(this::acceptLoop, "relay-accept");
            acceptor.setDaemon(true);
            acceptor.start();
            lastMode = "работает (Direct-First)";
            Log.i(TAG, "connect relay on 127.0.0.1:" + PORT);
            return true;
        } catch (Exception e) {
            Log.w(TAG, "relay start failed: " + e);
            server = null;
            return false;
        }
    }

    synchronized void stop() {
        running = false;
        try { if (server != null) server.close(); } catch (Exception ignore) {}
        server = null;
        if (pool != null) { pool.shutdownNow(); pool = null; }
        lastMode = "остановлен";
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket s = server.accept();
                pool.execute(() -> handleSocket(s));
            } catch (Exception e) {
                if (running) Log.w(TAG, "accept: " + e);
            }
        }
    }

    private void handleSocket(Socket client) {
        try {
            client.setTcpNoDelay(true);
            client.setKeepAlive(true);
            client.setSoTimeout(30000);
            InputStream in = client.getInputStream();
            OutputStream out = client.getOutputStream();
            while (true) {
                NetTools.Request req = NetTools.readRequest(in, 1 << 20);
                if (req == null) break;
                if (!"CONNECT".equalsIgnoreCase(req.method)) {
                    if (req.path != null && (req.path.startsWith("http://") || req.path.startsWith("HTTP://"))) {
                        forwardPlainHttp(req, client, out);
                    } else {
                        NetTools.writeResponse(out, new NetTools.Response(400,
                                "text/plain; charset=UTF-8",
                                "Expected CONNECT or http:// URL".getBytes(StandardCharsets.UTF_8)));
                    }
                    break;
                }
                String target = req.path;
                String host = target;
                int port = 443;
                if (target.startsWith("[")) {
                    int rb = target.indexOf(']');
                    if (rb > 0) {
                        host = target.substring(1, rb);
                        if (rb + 2 <= target.length() && target.charAt(rb + 1) == ':') {
                            try { port = Integer.parseInt(target.substring(rb + 2)); } catch (Exception ignore) {}
                        }
                    }
                } else {
                    int c = target.lastIndexOf(':');
                    if (c > 0) {
                        host = target.substring(0, c);
                        try { port = Integer.parseInt(target.substring(c + 1)); } catch (Exception ignore) {}
                    }
                }
                if (isLoopback(host)) {
                    NetTools.writeResponse(out, new NetTools.Response(403,
                            "text/plain; charset=UTF-8",
                            "loopback refused".getBytes(StandardCharsets.UTF_8)));
                    break;
                }
                Socket up;
                try {
                    up = dialUpstream(ctx, host, port);
                } catch (IOException tunnelErr) {
                    totalErrors.incrementAndGet();
                    Log.w(TAG, "tunnel to " + host + ":" + port + " failed: " + tunnelErr);
                    String msg = "tunnel failed: " + tunnelErr.getMessage();
                    NetTools.writeResponse(out, new NetTools.Response(502,
                            "text/plain; charset=UTF-8",
                            msg.getBytes(StandardCharsets.UTF_8)));
                    break;
                }
                out.write(("HTTP/1.1 200 Connection established\r\n"
                        + "Connection: keep-alive\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
                out.flush();
                client.setSoTimeout(0);
                activeTunnels.incrementAndGet();
                try {
                    pump(client, up);
                } finally {
                    activeTunnels.decrementAndGet();
                }
                return;
            }
        } catch (Exception e) {
            Log.w(TAG, "conn: " + e);
        } finally {
            try { client.close(); } catch (Exception ignore) {}
        }
    }

    private void forwardPlainHttp(NetTools.Request req, Socket client, OutputStream clientOut)
            throws IOException {
        URI u;
        try {
            u = new URI(req.path);
        } catch (Exception e) {
            NetTools.writeResponse(clientOut, new NetTools.Response(400,
                    "text/plain; charset=UTF-8", "Bad URL".getBytes(StandardCharsets.UTF_8)));
            return;
        }
        String host = u.getHost();
        int port = u.getPort() > 0 ? u.getPort() : 80;
        if (isLoopback(host)) {
            NetTools.writeResponse(clientOut, new NetTools.Response(403,
                    "text/plain; charset=UTF-8", "loopback refused".getBytes(StandardCharsets.UTF_8)));
            return;
        }
        Socket up;
        try {
            up = dialUpstream(ctx, host, port);
        } catch (IOException tunnelErr) {
            String msg = "http forward failed: " + tunnelErr.getMessage();
            NetTools.writeResponse(clientOut, new NetTools.Response(502,
                    "text/plain; charset=UTF-8", msg.getBytes(StandardCharsets.UTF_8)));
            return;
        }
        try {
            String path = u.getRawPath();
            if (path == null || path.isEmpty()) path = "/";
            if (u.getRawQuery() != null) path += "?" + u.getRawQuery();
            StringBuilder sb = new StringBuilder();
            sb.append(req.method).append(' ').append(path).append(" HTTP/1.1\r\n");
            boolean hasHost = false;
            for (Map.Entry<String, List<String>> e : req.headers.entrySet()) {
                String k = e.getKey();
                if (k.equalsIgnoreCase("Proxy-Connection") || k.equalsIgnoreCase("Connection")) continue;
                if (k.equalsIgnoreCase("Host")) hasHost = true;
                for (String v : e.getValue()) sb.append(k).append(": ").append(v).append("\r\n");
            }
            if (!hasHost) {
                sb.append("Host: ").append(host);
                if (port != 80) sb.append(':').append(port);
                sb.append("\r\n");
            }
            sb.append("Connection: close\r\n\r\n");
            OutputStream upOut = up.getOutputStream();
            upOut.write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
            if (req.body != null && req.body.length > 0) upOut.write(req.body);
            upOut.flush();
            client.setSoTimeout(0);
            InputStream upIn = up.getInputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = upIn.read(buf)) >= 0) {
                clientOut.write(buf, 0, n);
                clientOut.flush();
            }
        } finally {
            try { up.close(); } catch (Exception ignore) {}
        }
    }

    static Socket dialUpstream(Context ctx, String host, int port) throws IOException {
        String proxy = ProxySettings.get(ctx);
        boolean autoEnabled = AutoTunnelSettings.isEnabled(ctx);
        boolean weakWifi = AutoTunnelSettings.isWeakWifiMode(ctx);
        int maxAttempts = weakWifi ? 3 : 2;
        int socksTimeoutMs = weakWifi ? 20000 : 15000;
        IOException last = null;
        for (int attempt = 0; attempt < maxAttempts; attempt++) {
            try {
                if (!proxy.isEmpty()) {
                    return dialViaProxyUrl(proxy, host, port);
                }
                boolean isAiHost = autoEnabled
                        && !AutoTunnelClient.isLocalOrLan(host)
                        && AutoTunnelClient.isGoogleAiHost(host);
                boolean useAuto = false;
                if (isAiHost) {
                    if (AutoTunnelClient.isBypassActive()) {
                        useAuto = true;
                    } else if (AutoTunnelClient.isSearching()) {
                        useAuto = AutoTunnelClient.waitUntilReady(15000L);
                    }
                }
                if (useAuto) {
                    lastMode = "авто-обход: " + host;
                    try {
                        return NetTools.socks5Connect(
                                "127.0.0.1", AutoTunnelSettings.SOCKS_PORT,
                                null, null, host, port, socksTimeoutMs);
                    } catch (IOException tunnelErr) {
                        AutoTunnelClient.notifyFailureAsync();
                        if (attempt + 1 < maxAttempts) {
                            try { Thread.sleep(250L * (attempt + 1)); } catch (InterruptedException ignore) {}
                            AutoTunnelClient.invalidateCache();
                        }
                        throw tunnelErr;
                    }
                }
                lastMode = "напрямую: " + host;
                Socket s = new Socket();
                try {
                    s.setTcpNoDelay(true);
                    s.setKeepAlive(true);
                    s.connect(new InetSocketAddress(host, port), 10000);
                    s.setSoTimeout(0);
                    return s;
                } catch (IOException directErr) {
                    try { s.close(); } catch (Exception ignore) {}
                    if (autoEnabled && !AutoTunnelClient.isLocalOrLan(host)) {
                        if (!AutoTunnelClient.isBypassActive() && AutoTunnelClient.isSearching()) {
                            AutoTunnelClient.waitUntilReady(6000L);
                        }
                        if (AutoTunnelClient.isBypassActive()) {
                            try {
                                Socket viaAuto = NetTools.socks5Connect(
                                        "127.0.0.1", AutoTunnelSettings.SOCKS_PORT,
                                        null, null, host, port, 12000);
                                lastMode = "авто-обход (резерв): " + host;
                                return viaAuto;
                            } catch (IOException ignore) {}
                        } else {
                            AutoTunnelClient.reprobeAsync();
                        }
                    }
                    throw directErr;
                }
            } catch (IOException e) {
                last = e;
                Log.w(TAG, "dial attempt " + (attempt + 1) + " to " + host + ":" + port + " failed: " + e);
            } catch (java.net.URISyntaxException e) {
                throw new IOException("bad proxy URL: " + e.getMessage());
            }
        }
        throw last != null ? last : new IOException("dial failed");
    }

    private static Socket dialViaProxyUrl(String proxy, String host, int port)
            throws IOException, java.net.URISyntaxException {
        URI u = new URI(proxy);
        String scheme = u.getScheme() == null ? "http" : u.getScheme().toLowerCase();
        String user = ProxySettings.parseUser(u);
        String pass = ProxySettings.parsePass(u);
        if (scheme.equals("socks5") || scheme.equals("socks5h")) {
            lastMode = "SOCKS5 прокси: " + host;
            return NetTools.socks5Connect(u.getHost(), u.getPort(), user, pass, host, port, 15000);
        }
        if (scheme.equals("http") || scheme.equals("https")) {
            boolean useTls = scheme.equals("https");
            lastMode = scheme.toUpperCase() + " прокси: " + host;
            return httpConnect(u.getHost(), u.getPort(), user, pass, host, port, useTls);
        }
        throw new IOException("unsupported proxy scheme: " + scheme);
    }

    private static Socket httpConnect(String proxyHost, int proxyPort,
            String user, String pass, String host, int port, boolean useTls) throws IOException {
        Socket raw = new Socket();
        raw.setTcpNoDelay(true);
        raw.setKeepAlive(true);
        raw.connect(new InetSocketAddress(proxyHost, proxyPort), 15000);
        Socket s = raw;
        try {
            if (useTls) {
                SSLSocketFactory f = (SSLSocketFactory) SSLSocketFactory.getDefault();
                SSLSocket tls = (SSLSocket) f.createSocket(raw, proxyHost, proxyPort, true);
                SSLParameters params = tls.getSSLParameters();
                params.setEndpointIdentificationAlgorithm("HTTPS");
                tls.setSSLParameters(params);
                tls.startHandshake();
                s = tls;
            }
            s.setSoTimeout(30000);
            OutputStream out = s.getOutputStream();
            InputStream in = s.getInputStream();
            StringBuilder req = new StringBuilder();
            req.append("CONNECT ").append(host).append(':').append(port).append(" HTTP/1.1\r\n");
            req.append("Host: ").append(host).append(':').append(port).append("\r\n");
            if (user != null && !user.isEmpty()) {
                String cred = user + ":" + (pass == null ? "" : pass);
                String b64 = Base64.getEncoder().encodeToString(cred.getBytes(StandardCharsets.UTF_8));
                req.append("Proxy-Authorization: Basic ").append(b64).append("\r\n");
            }
            req.append("Connection: keep-alive\r\n\r\n");
            out.write(req.toString().getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            String status = NetTools.readLine(in);
            if (status == null || !status.contains(" 200")) {
                s.close();
                throw new IOException("http proxy CONNECT failed: " + status);
            }
            while (true) {
                String h = NetTools.readLine(in);
                if (h == null || h.isEmpty()) break;
            }
            s.setSoTimeout(0);
            return s;
        } catch (IOException e) {
            try { s.close(); } catch (Exception ignore) {}
            throw e;
        }
    }

    private static boolean isLoopback(String host) {
        if (host == null) return true;
        String h = host.trim().toLowerCase();
        if (h.equals("localhost") || h.equals("127.0.0.1") || h.equals("::1") || h.equals("[::1]")) {
            return true;
        }
        try { return InetAddress.getByName(h).isLoopbackAddress(); } catch (Exception e) { return false; }
    }

    private static void pump(Socket a, Socket b) {
        final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        Thread t1 = new Thread(() -> { copy(a, b); done.countDown(); }, "relay-up");
        Thread t2 = new Thread(() -> { copy(b, a); done.countDown(); }, "relay-down");
        t1.setDaemon(true);
        t2.setDaemon(true);
        t1.start();
        t2.start();
        try { done.await(); } catch (InterruptedException ignore) {}
        try { t1.join(1000); } catch (InterruptedException ignore) {}
        try { t2.join(1000); } catch (InterruptedException ignore) {}
        try { a.close(); } catch (Exception ignore) {}
        try { b.close(); } catch (Exception ignore) {}
    }

    private static void copy(Socket from, Socket to) {
        byte[] buf = new byte[16384];
        try {
            InputStream in = from.getInputStream();
            OutputStream out = to.getOutputStream();
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (n > 0) { out.write(buf, 0, n); out.flush(); }
            }
        } catch (Exception ignore) {}
    }
}
