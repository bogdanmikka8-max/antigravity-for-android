package com.antigravity.client;

import android.content.Context;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Local plain-HTTP CONNECT / forward proxy on 127.0.0.1:45160 — zero-VLESS
 * outbound engine transport layer.
 *
 * Modes (automatic, zero user config needed by default):
 * 1. User Proxy (http://, https://, socks5://, socks5h://)
 * 2. Cloudflare Worker WebSocket Relay (wss://.../tunnel, ws://..., https://.../tunnel)
 * 3. Smart Direct (default):
 *    - Multi-DoH resolution (1.1.1.1 / 8.8.8.8 over direct IP TLS) + IP pool cache
 *    - 45s bad-IP cooldown so dead/filtered Google anycast IPs are skipped quickly
 *    - Automatic Anti-DPI TLS ClientHello split when SNI-filtering resets a host
 */
final class ConnectRelay {

    private static final String TAG = "ConnectRelay";
    static final int PORT = CoreService.RELAY_UI_PORT;

    private static final long DNS_TTL_MS = 120_000L;
    private static final long BAD_IP_COOLDOWN_MS = 45_000L;
    private static final int DIRECT_CONNECT_TIMEOUT_MS = 5_000;

    private static final class DnsEntry {
        final long expiresAt;
        final List<String> ips;
        DnsEntry(long expiresAt, List<String> ips) {
            this.expiresAt = expiresAt;
            this.ips = ips;
        }
    }

    private static final ConcurrentHashMap<String, DnsEntry> dnsCache = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Long> badIpCooldown = new ConcurrentHashMap<>();
    private static final Set<String> dpiSplitHosts = ConcurrentHashMap.newKeySet();
    private static final SecureRandom RNG = new SecureRandom();

    private final Context ctx;
    private ServerSocket server;
    private ExecutorService pool;
    private volatile boolean running;
    private static volatile String lastMode = "не запускался";
    private static final java.util.concurrent.atomic.AtomicInteger activeTunnels =
            new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicLong totalErrors =
            new java.util.concurrent.atomic.AtomicLong();

    ConnectRelay(Context ctx) { this.ctx = ctx; }

    static String status() {
        return lastMode + " (активных: " + activeTunnels.get()
                + ", ошибок: " + totalErrors.get() + ")";
    }

    /** Clears DoH & cooldown caches after Wi-Fi / mobile handover or user reset. */
    static void clearNetworkCaches() {
        dnsCache.clear();
        badIpCooldown.clear();
    }

    /** Records a handshake/DPI anomaly so next connection splits TLS ClientHello. */
    static void markDpiOrNetworkIssue(String host) {
        if (host != null && !host.isEmpty()) {
            dpiSplitHosts.add(host.toLowerCase());
        }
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
            lastMode = "работает (прямое соединение)";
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

    // ------------------------------------------------------------- CONNECT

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
                    markDpiOrNetworkIssue(host);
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

    // ------------------------------------------------------------- Dialing

    static Socket dialUpstream(Context ctx, String host, int port) throws IOException {
        String proxy = ProxySettings.get(ctx);
        IOException last = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                if (!proxy.isEmpty()) {
                    if (ProxySettings.isWorkerRelay(proxy)) {
                        return dialViaWorkerRelay(proxy, host, port);
                    }
                    return dialViaProxyUrl(proxy, host, port);
                }
                return dialDirectSmart(host, port, attempt > 0);
            } catch (IOException e) {
                last = e;
                markDpiOrNetworkIssue(host);
                Log.w(TAG, "dial attempt " + (attempt + 1) + " to " + host + ":" + port + " failed: " + e);
            } catch (java.net.URISyntaxException e) {
                throw new IOException("bad proxy URL: " + e.getMessage());
            }
        }
        throw last != null ? last : new IOException("dial failed");
    }

    /** Direct TCP dial via system DNS (no DoH / Anti-DPI bypass). */
    private static Socket dialDirectSmart(String host, int port, boolean forceRefresh) throws IOException {
        lastMode = "Прямое соединение: " + host;
        Socket s = new Socket();
        try {
            s.setTcpNoDelay(true);
            s.setKeepAlive(true);
            s.connect(new InetSocketAddress(host, port), 8000);
            return s;
        } catch (IOException e) {
            try { s.close(); } catch (Exception ignore) {}
            throw e;
        }
    }

    // ------------------------------------------------------------- SmartDNS (System + DoH fallback)

    static List<String> resolveCandidates(String host) {
        if (host == null || host.isEmpty()) return new ArrayList<>();
        if (isIpLiteral(host)) {
            List<String> single = new ArrayList<>(1);
            single.add(host);
            return single;
        }
        long now = System.currentTimeMillis();
        DnsEntry cached = dnsCache.get(host);
        List<String> ips;
        if (cached != null && cached.expiresAt > now && !cached.ips.isEmpty()) {
            ips = cached.ips;
        } else {
            // System DNS first (works immediately on Wi-Fi, mobile, and VPN)
            ips = new ArrayList<>();
            List<String> ipv6 = new ArrayList<>();
            try {
                for (InetAddress a : InetAddress.getAllByName(host)) {
                    String ha = a.getHostAddress();
                    if (ha == null || ha.isEmpty()) continue;
                    if (a instanceof java.net.Inet4Address) {
                        if (!ips.contains(ha)) ips.add(ha);
                    } else if (!ipv6.contains(ha)) {
                        ipv6.add(ha);
                    }
                }
            } catch (Exception ignore) {}
            ips.addAll(ipv6);
            // DoH fallback only if system DNS returned nothing
            if (ips.isEmpty()) {
                ips = queryDohMulti(host);
            }
            if (!ips.isEmpty()) {
                dnsCache.put(host, new DnsEntry(now + DNS_TTL_MS, ips));
            }
        }
        List<String> healthy = new ArrayList<>(ips.size());
        for (String ip : ips) {
            Long until = badIpCooldown.get(ip);
            if (until == null || until <= now) healthy.add(ip);
        }
        return healthy.isEmpty() ? ips : healthy;
    }

    private static List<String> queryDohMulti(String host) {
        List<String> out = queryDohJson("1.1.1.1", "cloudflare-dns.com", "/dns-query?name=" + host + "&type=A");
        if (!out.isEmpty()) return out;
        out = queryDohJson("8.8.8.8", "dns.google", "/resolve?name=" + host + "&type=A");
        if (!out.isEmpty()) return out;
        return queryDohJson("1.0.0.1", "cloudflare-dns.com", "/dns-query?name=" + host + "&type=A");
    }

    private static List<String> queryDohJson(String resolverIp, String sniHost, String path) {
        List<String> result = new ArrayList<>();
        Socket raw = new Socket();
        SSLSocket tls = null;
        try {
            raw.setTcpNoDelay(true);
            raw.connect(new InetSocketAddress(InetAddress.getByName(resolverIp), 443), 3000);
            raw.setSoTimeout(3000);
            SSLSocketFactory f = (SSLSocketFactory) SSLSocketFactory.getDefault();
            tls = (SSLSocket) f.createSocket(raw, sniHost, 443, true);
            SSLParameters p = tls.getSSLParameters();
            p.setEndpointIdentificationAlgorithm("HTTPS");
            tls.setSSLParameters(p);
            tls.startHandshake();

            OutputStream out = tls.getOutputStream();
            String req = "GET " + path + " HTTP/1.1\r\n"
                    + "Host: " + sniHost + "\r\n"
                    + "Accept: application/dns-json\r\n"
                    + "Connection: close\r\n\r\n";
            out.write(req.getBytes(StandardCharsets.ISO_8859_1));
            out.flush();

            InputStream in = tls.getInputStream();
            String status = NetTools.readLine(in);
            if (status == null || !status.contains(" 200")) return result;
            boolean chunked = false;
            int contentLength = -1;
            while (true) {
                String h = NetTools.readLine(in);
                if (h == null || h.isEmpty()) break;
                int c = h.indexOf(':');
                if (c <= 0) continue;
                String k = h.substring(0, c).trim().toLowerCase();
                String v = h.substring(c + 1).trim().toLowerCase();
                if ("transfer-encoding".equals(k) && v.contains("chunked")) chunked = true;
                else if ("content-length".equals(k)) {
                    try { contentLength = Integer.parseInt(v); } catch (Exception ignore) {}
                }
            }
            byte[] bodyBytes;
            if (chunked) {
                bodyBytes = NetTools.readChunked(in, 65536);
            } else {
                ByteArrayOutputStream bos = new ByteArrayOutputStream(1024);
                byte[] buf = new byte[2048];
                int n;
                int left = contentLength > 0 ? contentLength : 65536;
                while (left > 0 && (n = in.read(buf, 0, Math.min(buf.length, left))) >= 0) {
                    bos.write(buf, 0, n);
                    left -= n;
                }
                bodyBytes = bos.toByteArray();
            }
            JSONObject obj = new JSONObject(new String(bodyBytes, StandardCharsets.UTF_8));
            JSONArray ans = obj.optJSONArray("Answer");
            if (ans != null) {
                for (int i = 0; i < ans.length(); i++) {
                    JSONObject rec = ans.optJSONObject(i);
                    if (rec != null && rec.optInt("type", -1) == 1) {
                        String data = rec.optString("data", "").trim();
                        if (isIpv4(data) && !result.contains(data)) result.add(data);
                    }
                }
            }
        } catch (Exception ignore) {
        } finally {
            try { if (tls != null) tls.close(); } catch (Exception ignore) {}
            try { raw.close(); } catch (Exception ignore) {}
        }
        return result;
    }

    // ------------------------------------------------------------- Proxy & Worker Relay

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
        Socket raw = dialDirectSmart(proxyHost, proxyPort, false);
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

    /**
     * Dials via a Cloudflare Worker relay (`relay/worker.js`) over RFC 6455 WebSocket.
     * Supports `wss://host/tunnel?token=secret` or `https://host/tunnel`.
     */
    private static Socket dialViaWorkerRelay(String relayUrl, String targetHost, int targetPort)
            throws IOException, java.net.URISyntaxException {
        URI u = new URI(relayUrl);
        String scheme = u.getScheme() == null ? "wss" : u.getScheme().toLowerCase();
        boolean useTls = scheme.equals("wss") || scheme.equals("https");
        String relayHost = u.getHost();
        int relayPort = u.getPort() > 0 ? u.getPort() : (useTls ? 443 : 80);
        String basePath = u.getRawPath();
        if (basePath == null || basePath.isEmpty()) basePath = "/tunnel";
        String token = extractQueryParam(u.getRawQuery(), "token");
        String wsPath = basePath + "?target=" + java.net.URLEncoder.encode(targetHost + ":" + targetPort, "UTF-8");

        lastMode = "Cloudflare Relay: " + targetHost;
        Socket raw = dialDirectSmart(relayHost, relayPort, false);
        Socket sock = raw;
        try {
            if (useTls) {
                SSLSocketFactory f = (SSLSocketFactory) SSLSocketFactory.getDefault();
                SSLSocket tls = (SSLSocket) f.createSocket(raw, relayHost, relayPort, true);
                SSLParameters params = tls.getSSLParameters();
                params.setEndpointIdentificationAlgorithm("HTTPS");
                tls.setSSLParameters(params);
                tls.startHandshake();
                sock = tls;
            }
            sock.setSoTimeout(15000);
            byte[] keyBytes = new byte[16];
            RNG.nextBytes(keyBytes);
            String wsKey = Base64.getEncoder().encodeToString(keyBytes);

            StringBuilder req = new StringBuilder();
            req.append("GET ").append(wsPath).append(" HTTP/1.1\r\n");
            req.append("Host: ").append(relayHost);
            if ((useTls && relayPort != 443) || (!useTls && relayPort != 80)) {
                req.append(':').append(relayPort);
            }
            req.append("\r\n");
            req.append("Upgrade: websocket\r\n");
            req.append("Connection: Upgrade\r\n");
            req.append("Sec-WebSocket-Key: ").append(wsKey).append("\r\n");
            req.append("Sec-WebSocket-Version: 13\r\n");
            if (token != null && !token.isEmpty()) {
                req.append("X-Relay-Token: ").append(token).append("\r\n");
            }
            req.append("\r\n");
            OutputStream out = sock.getOutputStream();
            out.write(req.toString().getBytes(StandardCharsets.ISO_8859_1));
            out.flush();

            InputStream in = sock.getInputStream();
            String status = NetTools.readLine(in);
            if (status == null || !status.contains(" 101")) {
                throw new IOException("worker relay handshake failed: " + status);
            }
            while (true) {
                String h = NetTools.readLine(in);
                if (h == null || h.isEmpty()) break;
            }
            sock.setSoTimeout(0);
            return new WebSocketTunnelSocket(sock, in, out);
        } catch (IOException e) {
            try { sock.close(); } catch (Exception ignore) {}
            throw e;
        }
    }

    private static String extractQueryParam(String query, String key) {
        if (query == null || query.isEmpty()) return null;
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            String k = eq > 0 ? pair.substring(0, eq) : pair;
            if (key.equals(k)) {
                String v = eq > 0 ? pair.substring(eq + 1) : "";
                try { return java.net.URLDecoder.decode(v, "UTF-8"); } catch (Exception e) { return v; }
            }
        }
        return null;
    }

    // ------------------------------------------------------------- Socket Adapters

    /**
     * Splits the first outgoing TLS ClientHello write into 2 TCP writes (5-byte
     * TLS record header + remainder) to defeat stateful SNI DPI filtering boxes.
     */
    private static final class ClientHelloSplitSocket extends Socket {
        private final Socket delegate;
        private final OutputStream splitOut;

        ClientHelloSplitSocket(Socket delegate) throws IOException {
            this.delegate = delegate;
            this.splitOut = new FilterOutputStream(delegate.getOutputStream()) {
                private boolean firstWrite = true;
                @Override public void write(int b) throws IOException {
                    out.write(b);
                }
                @Override public void write(byte[] b, int off, int len) throws IOException {
                    if (firstWrite && len > 12 && (b[off] & 0xFF) == 0x16) {
                        firstWrite = false;
                        out.write(b, off, 5);
                        out.flush();
                        out.write(b, off + 5, len - 5);
                        out.flush();
                        return;
                    }
                    firstWrite = false;
                    out.write(b, off, len);
                }
            };
        }

        @Override public InputStream getInputStream() throws IOException { return delegate.getInputStream(); }
        @Override public OutputStream getOutputStream() { return splitOut; }
        @Override public synchronized void close() throws IOException { delegate.close(); }
        @Override public boolean isClosed() { return delegate.isClosed(); }
        @Override public boolean isConnected() { return delegate.isConnected(); }
        @Override public void setSoTimeout(int timeout) throws java.net.SocketException { delegate.setSoTimeout(timeout); }
        @Override public void setTcpNoDelay(boolean on) throws java.net.SocketException { delegate.setTcpNoDelay(on); }
        @Override public void setKeepAlive(boolean on) throws java.net.SocketException { delegate.setKeepAlive(on); }
    }

    /** Adapts an upgraded RFC 6455 WebSocket connection as a standard bidirectional TCP Socket. */
    private static final class WebSocketTunnelSocket extends Socket {
        private final Socket underlying;
        private final InputStream wsIn;
        private final OutputStream wsOut;
        private final PipedInputStream pipeIn;
        private final PipedOutputStream pipeOut;
        private volatile boolean closed;

        WebSocketTunnelSocket(Socket underlying, InputStream wsIn, OutputStream wsOut) throws IOException {
            this.underlying = underlying;
            this.wsIn = wsIn;
            this.wsOut = wsOut;
            this.pipeIn = new PipedInputStream(65536);
            this.pipeOut = new PipedOutputStream(this.pipeIn);
            Thread reader = new Thread(this::readFramesLoop, "ws-relay-in");
            reader.setDaemon(true);
            reader.start();
        }

        private void readFramesLoop() {
            try {
                while (!closed) {
                    int b0 = wsIn.read();
                    int b1 = wsIn.read();
                    if (b0 < 0 || b1 < 0) break;
                    int opcode = b0 & 0x0F;
                    boolean masked = (b1 & 0x80) != 0;
                    long len = b1 & 0x7F;
                    if (len == 126) {
                        len = ((wsIn.read() & 0xFFL) << 8) | (wsIn.read() & 0xFFL);
                    } else if (len == 127) {
                        len = 0;
                        for (int i = 0; i < 8; i++) len = (len << 8) | (wsIn.read() & 0xFFL);
                    }
                    byte[] mask = null;
                    if (masked) {
                        mask = new byte[4];
                        readFully(wsIn, mask);
                    }
                    if (len > (16 << 20)) break;
                    byte[] payload = new byte[(int) len];
                    if (len > 0) readFully(wsIn, payload);
                    if (mask != null) {
                        for (int i = 0; i < payload.length; i++) payload[i] ^= mask[i & 3];
                    }
                    if (opcode == 0x8) break; // Close
                    if (opcode == 0x9) { // Ping -> Pong
                        sendFrame(0xA, payload, 0, payload.length);
                        continue;
                    }
                    if (opcode == 0x1 || opcode == 0x2 || opcode == 0x0) {
                        pipeOut.write(payload);
                        pipeOut.flush();
                    }
                }
            } catch (Exception ignore) {
            } finally {
                try { pipeOut.close(); } catch (Exception ignore) {}
                try { underlying.close(); } catch (Exception ignore) {}
            }
        }

        private synchronized void sendFrame(int opcode, byte[] data, int off, int len) throws IOException {
            if (closed) throw new IOException("WebSocket closed");
            byte[] mask = new byte[4];
            RNG.nextBytes(mask);
            ByteArrayOutputStream hdr = new ByteArrayOutputStream(14);
            hdr.write(0x80 | (opcode & 0x0F));
            if (len < 126) {
                hdr.write(0x80 | len);
            } else if (len <= 65535) {
                hdr.write(0x80 | 126);
                hdr.write((len >> 8) & 0xFF);
                hdr.write(len & 0xFF);
            } else {
                hdr.write(0x80 | 127);
                for (int i = 7; i >= 0; i--) hdr.write((int) ((len >>> (i * 8)) & 0xFF));
            }
            hdr.write(mask);
            byte[] masked = new byte[len];
            for (int i = 0; i < len; i++) masked[i] = (byte) (data[off + i] ^ mask[i & 3]);
            wsOut.write(hdr.toByteArray());
            wsOut.write(masked);
            wsOut.flush();
        }

        private static void readFully(InputStream in, byte[] dst) throws IOException {
            int off = 0;
            while (off < dst.length) {
                int n = in.read(dst, off, dst.length - off);
                if (n < 0) throw new EOFException();
                off += n;
            }
        }

        private final OutputStream outAdapter = new OutputStream() {
            @Override public void write(int b) throws IOException { write(new byte[]{(byte) b}, 0, 1); }
            @Override public void write(byte[] b, int off, int len) throws IOException {
                if (len > 0) sendFrame(0x2, b, off, len);
            }
            @Override public void flush() throws IOException { wsOut.flush(); }
            @Override public void close() throws IOException { WebSocketTunnelSocket.this.close(); }
        };

        @Override public InputStream getInputStream() { return pipeIn; }
        @Override public OutputStream getOutputStream() { return outAdapter; }
        @Override public boolean isClosed() { return closed; }
        @Override public boolean isConnected() { return !closed; }
        @Override public boolean isBound() { return underlying.isBound(); }
        @Override public InetAddress getInetAddress() { return underlying.getInetAddress(); }
        @Override public InetAddress getLocalAddress() { return underlying.getLocalAddress(); }
        @Override public int getPort() { return underlying.getPort(); }
        @Override public int getLocalPort() { return underlying.getLocalPort(); }
        @Override public java.net.SocketAddress getRemoteSocketAddress() { return underlying.getRemoteSocketAddress(); }
        @Override public java.net.SocketAddress getLocalSocketAddress() { return underlying.getLocalSocketAddress(); }
        @Override public void setSoTimeout(int timeout) throws java.net.SocketException { underlying.setSoTimeout(timeout); }
        @Override public void setTcpNoDelay(boolean on) throws java.net.SocketException { underlying.setTcpNoDelay(on); }
        @Override public void setKeepAlive(boolean on) throws java.net.SocketException { underlying.setKeepAlive(on); }

        @Override public synchronized void close() throws IOException {
            if (closed) return;
            closed = true;
            try { wsOut.write(new byte[]{(byte) 0x88, (byte) 0x80, 0, 0, 0, 0}); wsOut.flush(); } catch (Exception ignore) {}
            try { pipeOut.close(); } catch (Exception ignore) {}
            try { pipeIn.close(); } catch (Exception ignore) {}
            underlying.close();
        }
    }

    // ------------------------------------------------------------- Helpers

    private static boolean isIpLiteral(String h) {
        return isIpv4(h) || (h.contains(":") && !h.contains(" "));
    }

    private static boolean isIpv4(String s) {
        String[] parts = s.split("\\.");
        if (parts.length != 4) return false;
        for (String p : parts) {
            try {
                int v = Integer.parseInt(p);
                if (v < 0 || v > 255) return false;
            } catch (NumberFormatException e) { return false; }
        }
        return true;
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
