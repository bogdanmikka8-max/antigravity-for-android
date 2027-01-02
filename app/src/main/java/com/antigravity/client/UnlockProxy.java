package com.antigravity.client;

import android.content.Context;
import android.util.Log;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;

// request/response types + parser shared with ConnectRelay.
import com.antigravity.client.NetTools.Request;
import com.antigravity.client.NetTools.Response;

/**
* Local HTTPS interceptor for the Cloud Code endpoint (region unlock,).
 *
* Android has no com.sun.net.httpserver, so this is a minimal HTTPS/1.1
 * server over SSLServerSocket. The engine is launched with
 * --cloud_code_endpoint https://127.0.0.1:<port> so every /v1internal:*
* call it makes comes here first. We forward the request to the real
 * daily-cloudcode-pa.googleapis.com (honoring the user proxy if set) and
 * rewrite only the loadCodeAssist response:
 *
* - drops ineligibleTiers entries whose reasonCode is a region/geo code
 * (UNSUPPORTED_LOCATION, UNSUPPORTED_COUNTRY, UNSUPPORTED_REGION,
 * REGION_NOT_SUPPORTED, GEO_RESTRICTED, INELIGIBLE_ACCOUNT,
 * UNSUPPORTED_TIER) — the gate behind "Your current account is not
 * eligible for Antigravity, because it is not currently available in
 * your location";
 * - if no tiers remain and there is no currentTier, injects
 * currentTier {id: "free-tier"} so the plan selector proceeds;
 * - on a hard 403 with UNSUPPORTED_LOCATION, replaces the error with a
 * 200 free-tier response (the same shape real responses use).
 *
* Both JSON and protobuf bodies are rewritten; LoadCodeAssistResponse field
 * numbers were extracted from the engine's own proto descriptors
 * (current_tier=1, allowed_tiers=2, cloudaicompanion_project=3,
 * ineligible_tiers=5; UserTier.id=1; IneligibleTier.reason_code=1 string).
 *
* TLS is legitimate: during unpack our CA is appended to the
 * ca-certificates.crt the engine gets via SSL_CERT_FILE, and this server
 * presents a leaf signed by that CA with SAN 127.0.0.1.
 */
final class UnlockProxy {

    private static final String TAG = "UnlockProxy";
    static final int PORT = 45159;
    private static final String UPSTREAM_HOST = "daily-cloudcode-pa.googleapis.com";
    /**
* heavy-message cap. A 100 MiB media attachment is ~133 MiB after
     * base64 plus the JSON envelope, so the old cap of 64 MiB silently
     * truncated such uploads ("heavy message rejected" from the engine's
     * point of view). The body is now read STREAMING into a growing buffer
     * (no up-front allocation — the approach of pre-allocating 256 MiB
     * OOM-killed the proxy thread pool), and requests over the cap are
     * refused with 413 instead of being silently cut mid-body.
     */
    private static final int MAX_BODY = 256 << 20; // 256 MiB
    /**
* automatic retries for upstream transport failures and
     * content-safety filter blocks (Google: "can occasionally trigger by
     * mistake … please try again"). 2 retries = 3 attempts total.
     */
    private static final int RETRIES = 2;

    private static final String[] GEO_REASON_CODES = {
            "UNSUPPORTED_LOCATION", "UNSUPPORTED_COUNTRY", "UNSUPPORTED_REGION",
            "REGION_NOT_SUPPORTED", "GEO_RESTRICTED", "INELIGIBLE_ACCOUNT",
            "UNSUPPORTED_TIER",
    };

    private final Context ctx;
    private SSLServerSocket server;
    private ExecutorService pool;
    private volatile boolean running;
    private static final AtomicInteger rewritten = new AtomicInteger();
    private static volatile String lastAction = "не запускался";

    UnlockProxy(Context ctx) { this.ctx = ctx; }

    static String status() {
        return lastAction + " (переписано: " + rewritten.get() + ")";
    }

    /** @return true if the server is listening. */
    private SSLContext sslContext() throws Exception {
        // unlock.pem: leaf cert + PKCS#8 key, shipped in assets/runtime/proxy/
        byte[] pemBytes = readAll(ctx.getAssets().open("runtime/proxy/unlock.pem"));
        String pem = new String(pemBytes, StandardCharsets.UTF_8);
        int keyIdx = pem.indexOf("-----BEGIN PRIVATE KEY-----");
        Certificate cert = CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(
                        pem.substring(0, keyIdx).getBytes(StandardCharsets.UTF_8)));
        PrivateKey key = readPkcs8(pem.substring(keyIdx));
        KeyStore ks = KeyStore.getInstance("PKCS12");
        ks.load(null, null);
        ks.setKeyEntry("unlock", key, new char[0], new Certificate[]{cert});
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, new char[0]);
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init((KeyStore) null);
        SSLContext sc = SSLContext.getInstance("TLS");
        sc.init(kmf.getKeyManagers(), tmf.getTrustManagers(), null);
        return sc;
    }

    private static PrivateKey readPkcs8(String block) throws Exception {
        String b64 = block
                .replace("-----BEGIN PRIVATE KEY-----", "")
                .replace("-----END PRIVATE KEY-----", "")
                .replaceAll("\\s", "");
        byte[] der = java.util.Base64.getDecoder().decode(b64);
        return java.security.KeyFactory.getInstance("RSA")
                .generatePrivate(new java.security.spec.PKCS8EncodedKeySpec(der));
    }

    synchronized boolean start() {
        if (server != null) return true;
        try {
            SSLContext sc = sslContext();
            server = (SSLServerSocket) sc.getServerSocketFactory()
                    .createServerSocket(PORT, 32, java.net.InetAddress.getByName("127.0.0.1"));
            pool = Executors.newCachedThreadPool(r -> {
                Thread t = new Thread(r, "unlock-worker");
                t.setDaemon(true);
                return t;
            });
            running = true;
            Thread acceptor = new Thread(this::acceptLoop, "unlock-accept");
            acceptor.setDaemon(true);
            acceptor.start();
            lastAction = "работает";
            Log.i(TAG, "unlock proxy on https://127.0.0.1:" + PORT);
            return true;
        } catch (Exception e) {
            lastAction = "ошибка: " + e.getMessage();
            Log.w(TAG, "proxy start failed", e);
            server = null;
            return false;
        }
    }

    synchronized void stop() {
        running = false;
        if (server != null) {
            try { server.close(); } catch (Exception ignore) {}
            server = null;
        }
        if (pool != null) {
            pool.shutdown();
            pool = null;
        }
    }

    private void acceptLoop() {
        while (running) {
            try {
                SSLSocket s = (SSLSocket) server.accept();
                s.setTcpNoDelay(true);
                s.setKeepAlive(true);
                s.setSoTimeout(180000);
                pool.execute(() -> handleSocket(s));
            } catch (Exception e) {
                if (running) Log.w(TAG, "accept: " + e);
            }
        }
    }

    // ------------------------------------------------------------ HTTP core

    private void handleSocket(SSLSocket s) {
        try {
            InputStream in = s.getInputStream();
            OutputStream out = s.getOutputStream();
            while (true) { // keep-alive: serve requests until EOF/timeout
                Request req;
                try {
                    req = readRequest(in);
                } catch (NetTools.TooLargeException e) {
                    // over the 256 MiB cap (or chunked over cap). A
                    // clean 413 with a HUMAN-readable message — the engine
                    // used to surface these as a Go stack trace.
                    try {
                        writeResponse(out, new Response(413, "application/json; charset=UTF-8",
                                ("{\"error\":\"Сообщение слишком большое: лимит "
                                        + (MAX_BODY >> 20) + " МБ. Уменьшите вложение.\"}")
                                        .getBytes(StandardCharsets.UTF_8)));
                    } catch (Exception ignore) {}
                    break; // framing is unreliable after an over-cap body
                }
                if (req == null) break;
                // streaming path — agent turns whose response must
                // reach the engine token-by-token (SSE), and which need no
                // rewriting. Rewrite paths (loadCodeAssist, models) and
                // everything error-prone stay on the buffered path so the
                // retry logic keeps working.
                if (isStreamPath(req)) {
                    boolean keep = serveStreaming(req, out);
                    if (!keep) break;
                    continue;
                }
                Response resp = serve(req);
                writeResponse(out, resp);
                if ("close".equalsIgnoreCase(req.header("connection"))) break;
            }
        } catch (Exception e) {
            Log.w(TAG, "conn: " + e);
        } finally {
            try { s.close(); } catch (Exception ignore) {}
        }
    }

    // Request/Response types live in NetTools now (shared with
    // ConnectRelay, JVM-testable). Type aliases below keep the call sites
    // tidy — the whole file speaks NetTools.Request/Response.

    private static Request readRequest(InputStream in) throws IOException {
        // the parser lives in NetTools now (shared with ConnectRelay,
        // JVM-testable). It also understands chunked request bodies — the
        // engine sends those for streaming agent RPCs, and the old
        // Content-Length-only parser left chunk tails in the socket,
        // corrupting the next keep-alive request (one of the "long prompt
        // kills the session" bugs).
        return NetTools.readRequest(in, MAX_BODY);
    }

    private static String readLine(InputStream in) throws IOException {
        return NetTools.readLine(in);
    }

    private static void writeResponse(OutputStream out, NetTools.Response r) throws IOException {
        NetTools.writeResponse(out, r);
    }

    // ------------------------------------------------------------ serve

    /**
* should this request take the live-streaming path? Only agent
     * chat turns benefit (their response is SSE) — and only when no
     * response rewriting is needed. Everything else keeps the buffered
     * behavior (retries, rewrites, 4xx handling).
     */
    private static boolean isStreamPath(Request req) {
        if (!"POST".equalsIgnoreCase(req.method)) return false;
        String p = req.path;
        return p.endsWith("generateContent")
                || p.endsWith("streamGenerateContent")
                || p.endsWith("sendMessage")
                || p.contains("antigravity")
                || p.contains("battleMode");
    }

    /**
* forwards the upstream response to the engine WITHOUT buffering:
     * head first, then body bytes as they arrive. First tokens hit the UI
     * while the model is still generating. Connection to the engine is
     * closed afterwards (close-delimited body — no length known ahead).
     * Returns false so the caller closes the client socket.
     */
    private boolean serveStreaming(Request req, OutputStream out) {
        HttpURLConnection up = null;
        try {
            up = openUpstream(req);
            up.setRequestMethod(req.method);
            up.setConnectTimeout(20000);
            up.setReadTimeout(300000); // long agent turns
            if (up instanceof SocketUrlConnection) {
                SocketUrlConnection sc = (SocketUrlConnection) up;
                sc.setRequestBody(req.body);
                sc.streaming = true;
            } else if (req.body.length > 0 || "POST".equalsIgnoreCase(req.method)) {
                up.setDoOutput(true);
                try (OutputStream os = up.getOutputStream()) { os.write(req.body); }
            }
            int code = up.getResponseCode();
            if (code < 100 || code > 599) {
                throw new IOException("upstream returned invalid HTTP status: " + code);
            }
            String ctype = up.getContentType();
            if (ctype == null) ctype = "application/json";
            if (code < 400) {
                CoreService.updateAgentStatus(true);
                // happy path: live pipe to the engine (SocketUrlConnection
                // streams raw; HttpURLConnection path drains whatever it
                // gives — both without touching the body).
                NetTools.writeStreamingHead(out, code, ctype);
                InputStream body = up instanceof SocketUrlConnection
                        ? ((SocketUrlConnection) up).getStreamingInputStream()
                        : up.getInputStream();
                NetTools.copyStream(body, out);
                Log.i(TAG, "streamed " + req.path + " (" + code + ")");
                CoreService.notifyAgentResponse();
                return false; // close-delimited: connection ends here
            }
            // 4xx/5xx: buffered path — retries, safety-block
            // translation and clean Russian errors all still apply.
            Log.i(TAG, "stream path got " + code + " — buffered fallback");
            byte[] body = readAll(code >= 400 ? up.getErrorStream() : up.getInputStream());
            if (isSafetyBlock(body)) {
                throw new SafetyBlockException("content safety filter block");
            }
            if ((code == 400 || code == 403) && isGeoBlock(body)) {
                throw new GeoBlockException("geo restricted: HTTP " + code);
            }
            writeResponse(out, new Response(code, ctype, body));
            return false;
        } catch (GeoBlockException e) {
            Log.w(TAG, "stream path geo block — retrying buffered");
            ConnectRelay.markDpiOrNetworkIssue(UPSTREAM_HOST);
            try {
                writeResponse(out, serve(req));
            } catch (Exception ignore) {}
            return false;
        } catch (SafetyBlockException e) {
            Log.w(TAG, "stream path safety block — retrying buffered");
            try {
                writeResponse(out, serve(req)); // serve() retries + translates
            } catch (Exception ignore) {}
            return false;
        } catch (Exception e) {
            Log.w(TAG, "stream error: " + e + " — buffered retry");
            try {
                writeResponse(out, serve(req)); // transport retry path
            } catch (Exception ignore) {}
            return false;
        } finally {
            CoreService.updateAgentStatus(false);
            if (up != null) up.disconnect();
        }
    }

    private Response serve(Request req) throws NetTools.TooLargeException {
        // retry loop. Two distinct retry-worthy situations:
        // - upstream transport errors (DPI mid-read aborts, mobile
        // handovers): the request is idempotent enough at the transport
        // level — Google's own client retries these too;
        // - content-safety blocks on agent turns ("A response attempt was
        // blocked by content safety filters"): Google's message says
        // filters "can occasionally trigger by mistake" and advises to
        // try again — so we try again automatically, up to RETRIES
        // times, with a short backoff. Each attempt goes over a FRESH
        // upstream connection (the previous one may be half-dead).
        IOException transport = null;
        boolean sawSafetyBlock = false;
        boolean sawGeoBlock = false;
        int retries = AutoTunnelSettings.isWeakWifiMode(ctx) ? RETRIES + 1 : RETRIES;
        for (int attempt = 0; attempt <= retries; attempt++) {
            if (attempt > 0) {
                try { Thread.sleep(500L * attempt); } catch (InterruptedException ignore) {}
                Log.i(TAG, "retry " + attempt + "/" + retries + " for " + req.path);
            }
            try {
                return serveOnce(req);
            } catch (NetTools.TooLargeException e) {
                throw e; // never retry a size violation
            } catch (GeoBlockException e) {
                sawGeoBlock = true;
                transport = e;
                Log.w(TAG, "geo block, attempt " + (attempt + 1));
                if (AutoTunnelSettings.isEnabled(ctx) && attempt < retries) {
                    AutoTunnelClient.rotateNode(true);
                }
            } catch (SafetyBlockException e) {
                sawSafetyBlock = true;
                transport = e;
                Log.w(TAG, "safety filter block, attempt " + (attempt + 1));
            } catch (IOException e) {
                transport = e;
                ConnectRelay.markDpiOrNetworkIssue(UPSTREAM_HOST);
                Log.w(TAG, "upstream attempt " + (attempt + 1) + " failed: " + e);
                if (AutoTunnelSettings.isEnabled(ctx) && attempt < retries) {
                    AutoTunnelClient.notifyFailureAsync();
                }
            }
        }
        if (sawGeoBlock) {
            lastAction = "регион ограничен (проверьте прокси/релей)";
            byte[] msg = ("{\"error\":\"Google ограничил доступ с текущего IP (User location is not supported). "
                    + "Откройте «Настройки → Сеть и обход региона» и укажите HTTP/SOCKS5 прокси или Cloudflare Worker релей (wss://), "
                    + "либо включите системный VPN.\"}")
                    .getBytes(StandardCharsets.UTF_8);
            return new Response(403, "application/json; charset=UTF-8", msg);
        }
        if (sawSafetyBlock) {
            // All attempts came back filter-blocked: a clean Russian
            // message instead of the wall-of-stacktrace the user saw.
            lastAction = "ответ заблокирован фильтрами";
            byte[] msg = ("{\"error\":\"Ответ модели заблокирован фильтрами "
                    + "безопасности (иногда срабатывают ошибочно). Запрос "
                    + "автоматически повторялся " + (RETRIES + 1) + " раз(а). "
                    + "Попробуйте переформулировать запрос или сократить его.\"}")
                    .getBytes(StandardCharsets.UTF_8);
            return new Response(429, "application/json; charset=UTF-8", msg);
        }
        // All attempts failed on transport: same treatment.
        lastAction = "нет связи с сервером";
        String detail = transport == null || transport.getMessage() == null
                ? "сеть недоступна"
                : transport.getMessage().replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ").replace("\r", " ");
        byte[] msg = ("{\"error\":\"Не удалось связаться с сервером Google "
                + "после " + (RETRIES + 1) + " попыток: "
                + detail
                + ". Проверьте интернет и попробуйте ещё раз.\"}")
                .getBytes(StandardCharsets.UTF_8);
        return new Response(502, "application/json; charset=UTF-8", msg);
    }

    /** Raised inside serveOnce when upstream answers with a filter block. */
    private static final class SafetyBlockException extends IOException {
        SafetyBlockException(String msg) { super(msg); }
    }

    /** v41: Raised when Google rejects the egress IP by region (HTTP 400/403). */
    private static final class GeoBlockException extends IOException {
        GeoBlockException(String msg) { super(msg); }
    }

    /** One full upstream round-trip. */
    private Response serveOnce(Request req) throws IOException {
            boolean isLoad = req.path.endsWith("loadCodeAssist");
            boolean isModels = req.path.endsWith("fetchAvailableModels")
                    || req.path.endsWith("battleModeOverrides");
            HttpURLConnection up = openUpstream(req);
            up.setRequestMethod(req.method);
            up.setConnectTimeout(20000);
            up.setReadTimeout(120000);
            if (up instanceof SocketUrlConnection) {
                // socks5 path: the body is handed to the raw-socket
                // connection directly (getOutputStream would buffer the
                // whole request again — no good for heavy messages).
                ((SocketUrlConnection) up).setRequestBody(req.body);
            } else if (req.body.length > 0 || "POST".equalsIgnoreCase(req.method)) {
                up.setDoOutput(true);
                try (OutputStream os = up.getOutputStream()) { os.write(req.body); }
            }
            int code = up.getResponseCode();
            if (code < 100 || code > 599) {
                throw new IOException("upstream returned invalid HTTP status: " + code);
            }
            String ctype = up.getContentType();
            byte[] respBody = readAll(code >= 400 ? up.getErrorStream() : up.getInputStream());

            if (isLoad) {
                ReworkResult rr = rewrite(code, ctype, respBody);
                if (rr.replaced403) {
                    return new Response(200,
                            "application/json; charset=UTF-8", rr.body);
                }
                return new Response(code, ctype != null ? ctype : "application/json", rr.body);
            }
            if (isModels && code == 200) {
                // Attachment unlock (): every model reports image/video/pdf
                // support, so the UI enables the attach flow for all of them.
                byte[] out = rewriteModels(ctype, respBody);
                if (out != respBody) {
                    lastAction = "fetchAvailableModels: вложения включены";
                    rewritten.incrementAndGet();
                    Log.i(TAG, "rewrote fetchAvailableModels ("
                            + respBody.length + " -> " + out.length + " bytes)");
                    respBody = out;
                }
            }
            // content-safety blocks on agent turns. Google's own
            // message says the filters "can occasionally trigger by
            // mistake" and advises re-trying. Detect the block and raise
            // SafetyBlockException so serve()'s retry loop re-runs the
            // turn (up to RETRIES times with backoff); if every attempt
            // is blocked, serve() substitutes a clean Russian message
            // instead of the wall-of-stacktrace the user saw before.
            if (code >= 400 && isSafetyBlock(respBody)) {
                throw new SafetyBlockException("content safety filter block");
            }
            if ((code == 400 || code == 403) && !isLoad && isGeoBlock(respBody)) {
                throw new GeoBlockException("geo restricted: HTTP " + code);
            }
            return new Response(code, ctype != null ? ctype : "application/json", respBody);
    }

    /** Heuristic: does this 4xx body look like Google's server-side IP region gate? */
    private static boolean isGeoBlock(byte[] body) {
        if (body == null || body.length == 0 || body.length > 8192) return false;
        String s = new String(body, StandardCharsets.UTF_8).toLowerCase();
        return s.contains("location is not supported")
                || s.contains("unsupported_location")
                || s.contains("region_not_supported")
                || s.contains("not available in your country")
                || s.contains("not available in your location");
    }

    /** Heuristic: does this 4xx/5xx body look like a content-safety block? */
    private static boolean isSafetyBlock(byte[] body) {
        if (body == null || body.length == 0 || body.length > 4096) return false;
        String s = new String(body, StandardCharsets.UTF_8);
        return s.contains("content safety")
                || s.contains("blocked by Gemini")
                || s.contains("blocked_by_content_filter")
                || s.contains("PROHIBITED_CONTENT")
                || s.contains("SAFETY");
    }

    private HttpURLConnection openUpstream(Request req) throws IOException {
        CoreService.touchWakeLock();
        URL url = new URL("https://" + UPSTREAM_HOST + req.path);
        boolean useTunnel = ConnectRelay.shouldUseTunnel(ctx, UPSTREAM_HOST);
        HttpURLConnection c;
        if (useTunnel) {
            java.net.Socket raw = ConnectRelay.dialUpstream(ctx, UPSTREAM_HOST, 443);
            try {
                javax.net.ssl.SSLSocketFactory f =
                        (javax.net.ssl.SSLSocketFactory) javax.net.ssl.SSLSocketFactory.getDefault();
                javax.net.ssl.SSLSocket tls =
                        (javax.net.ssl.SSLSocket) f.createSocket(raw, UPSTREAM_HOST, 443, true);
                tls.setTcpNoDelay(true);
                javax.net.ssl.SSLParameters params = tls.getSSLParameters();
                params.setEndpointIdentificationAlgorithm("HTTPS");
                tls.setSSLParameters(params);
                tls.startHandshake();
                c = new SocketUrlConnection(tls, url);
            } catch (IOException e) {
                try { raw.close(); } catch (Exception ignore) {}
                throw e;
            }
        } else {
            c = (HttpURLConnection) url.openConnection(Proxy.NO_PROXY);
        }
        for (Map.Entry<String, List<String>> e : req.headers.entrySet()) {
            String k = e.getKey();
            String lk = k.toLowerCase();
            if (lk.equals("host") || lk.equals("content-length") || lk.equals("connection")
                    || lk.equals("accept-encoding") || lk.startsWith("proxy-")) continue;
            for (String v : e.getValue()) c.addRequestProperty(k, v);
        }
        return c;
    }

    // ------------------------------------------------------------ socks5 http

    /**
* bare HttpURLConnection replacement speaking HTTP/1.1 over an
     * established TLS socket (socks5 path). Fixes three bugs:
     * - Transfer-Encoding: chunked responses are now decoded (Google sends
     * chunked for streaming endpoints; misread the body as garbage).
     * - Content-Length is parsed with Long.parseLong and capped at MAX_BODY
     * instead of Integer.parseInt (values over 2 GiB threw and killed the
     * request with a confusing 502).
     * - readLine is shared with the request parser, so it carries the same
     * 16 KiB line guard against header-flood stalls.
     */
    private static final class SocketUrlConnection extends HttpURLConnection {
        private final javax.net.ssl.SSLSocket socket;
        private byte[] responseBody;
        private final java.util.Map<String, List<String>> respHeaders =
                new java.util.HashMap<>();
        private byte[] pendingBody;
        /** live body stream (streaming mode) — see getStreamingInputStream. */
        private java.io.InputStream streamingSource;
        /** when set, connect() does NOT buffer the body — it exposes it raw. */
        boolean streaming;

        SocketUrlConnection(javax.net.ssl.SSLSocket socket, URL url) {
            super(url);
            this.socket = socket;
        }

        @Override public void disconnect() {
            try { socket.close(); } catch (Exception ignore) {}
            connected = false;
        }

        @Override public boolean usingProxy() { return true; }

        @Override public void connect() throws IOException {
            if (connected) return;
            StringBuilder req = new StringBuilder();
            req.append(method).append(' ').append(url.getFile())
                    .append(" HTTP/1.1\r\nHost: ").append(url.getHost()).append("\r\n");
            Map<String, List<String>> props;
            try {
                props = getRequestProperties();
            } catch (Exception e) {
                props = new java.util.HashMap<>();
            }
            for (Map.Entry<String, List<String>> e : props.entrySet()) {
                String k = e.getKey();
                if (k == null) continue;
                String lk = k.toLowerCase();
                if (lk.equals("host") || lk.equals("connection")
                        || lk.equals("content-length") || lk.equals("accept-encoding")
                        || lk.startsWith("proxy-")) continue;
                for (String v : e.getValue()) req.append(k).append(": ").append(v).append("\r\n");
            }
            byte[] body = pendingBody != null ? pendingBody : new byte[0];
            if (doOutput || body.length > 0) {
                req.append("Content-Length: ").append(body.length).append("\r\n");
            }
            req.append("Connection: close\r\n\r\n");
            java.io.OutputStream out = socket.getOutputStream();
            out.write(req.toString().getBytes(StandardCharsets.ISO_8859_1));
            if (body.length > 0) out.write(body);
            out.flush();
            java.io.InputStream in = socket.getInputStream();
            // status line
            String status = readLine(in);
            if (status == null) throw new IOException("socks5: empty upstream response");
            String[] p = status.split(" ", 3);
            if (p.length < 2) throw new IOException("socks5: bad status line: " + status);
            responseCode = Integer.parseInt(p[1]);
            responseMessage = p.length > 2 ? p[2] : "";
            // headers
            String cl = null;
            boolean chunked = false;
            while (true) {
                String h = readLine(in);
                if (h == null || h.isEmpty()) break;
                int c = h.indexOf(':');
                if (c <= 0) continue;
                String k = h.substring(0, c).trim();
                String v = h.substring(c + 1).trim();
                respHeaders.put(k, java.util.Collections.singletonList(v));
                if (k.equalsIgnoreCase("content-length")) cl = v;
                if (k.equalsIgnoreCase("transfer-encoding")
                        && v.toLowerCase().contains("chunked")) {
                    chunked = true;
                }
            }
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream(8192);
            byte[] buf = new byte[16384];
            if (streaming) {
                // keep the socket stream live. Chunked bodies decode
                // on the fly (each SSE event flows out as it lands); plain
                // bodies read to EOF. The socket is closed by the caller
                // after the pump finishes.
                streamingSource = chunked
                        ? new NetTools.LiveChunkedStream(in, MAX_BODY)
                        : in;
                responseBody = new byte[0];
                connected = true;
                return;
            }
            if (chunked) {
                responseBody = NetTools.readChunked(in, MAX_BODY);
            } else {
                long len = cl != null ? Long.parseLong(cl) : Long.MAX_VALUE;
                int n;
                while (bos.size() < len && (n = in.read(buf)) >= 0) {
                    bos.write(buf, 0, n);
                    if (bos.size() > MAX_BODY) break; // guard, keep-alive dead anyway
                }
                responseBody = bos.toByteArray();
            }
            connected = true;
        }

        @Override public int getResponseCode() throws IOException {
            if (!connected) connect();
            return responseCode;
        }

        @Override public java.util.Map<String, List<String>> getHeaderFields() {
            return respHeaders;
        }

        @Override public String getHeaderField(String name) {
            for (Map.Entry<String, List<String>> e : respHeaders.entrySet()) {
                if (e.getKey() != null && e.getKey().equalsIgnoreCase(name)
                        && !e.getValue().isEmpty()) {
                    return e.getValue().get(0);
                }
            }
            return null;
        }

        /** Body set directly by the caller (bypasses getOutputStream). */
        void setRequestBody(byte[] body) { pendingBody = body == null ? new byte[0] : body; }

        @Override public String getContentType() { return getHeaderField("Content-Type"); }

        /**
* streaming access — headers are consumed by connect(), but
         * the BODY is handed over as a live stream (chunked-decoding or
         * raw read-to-EOF) instead of a buffered array. Used by the SSE
         * path in serveStreaming so the first tokens reach the engine the
         * moment upstream emits them.
         */
        java.io.InputStream getStreamingInputStream() throws IOException {
            if (!connected) connect();
            if (streamingSource != null) return streamingSource;
            return new java.io.ByteArrayInputStream(responseBody);
        }

        @Override public java.io.InputStream getInputStream() throws IOException {
            if (!connected) connect();
            return new java.io.ByteArrayInputStream(responseBody);
        }

        @Override public java.io.InputStream getErrorStream() {
            try {
                if (!connected) connect();
                return new java.io.ByteArrayInputStream(responseBody);
            } catch (Exception e) {
                return null;
            }
        }
    }

    // ------------------------------------------------------------ rewrite

    private static final class ReworkResult {
        byte[] body;
        boolean replaced403;
    }

    private ReworkResult rewrite(int code, String ctype, byte[] body) {
        ReworkResult r = new ReworkResult();
        try {
            if (isProto(ctype)) {
                byte[] out = rewriteProto(body);
                if (out != body) {
                    lastAction = "protobuf-ответ переписан";
                    rewritten.incrementAndGet();
                    Log.i(TAG, "rewrote protobuf loadCodeAssist ("
                            + body.length + " -> " + out.length + " bytes)");
                }
                r.body = out;
                return r;
            }
            String json = new String(body, StandardCharsets.UTF_8);
            if (code == 403 && json.contains("UNSUPPORTED_LOCATION")) {
                lastAction = "403 UNSUPPORTED_LOCATION → free-tier";
                rewritten.incrementAndGet();
                Log.i(TAG, "403 geo block replaced with free-tier response");
                r.body = FREE_TIER_JSON.getBytes(StandardCharsets.UTF_8);
                r.replaced403 = true;
                return r;
            }
            String out = rewriteJson(json);
            if (out != null) {
                lastAction = "ineligibleTiers очищен";
                rewritten.incrementAndGet();
                Log.i(TAG, "rewrote loadCodeAssist JSON");
                r.body = out.getBytes(StandardCharsets.UTF_8);
            } else {
                r.body = body;
            }
            return r;
        } catch (Exception e) {
            Log.w(TAG, "rewrite failed, passing through: " + e);
            r.body = body;
            return r;
        }
    }

    static final String FREE_TIER_JSON = "{"
            + "\"currentTier\":{\"id\":\"free-tier\",\"name\":\"Antigravity\","
            + "\"description\":\"Antigravity free tier\"},"
            + "\"allowedTiers\":[{\"id\":\"free-tier\"}],"
            + "\"ineligibleTiers\":[]}";

    /**
* @return rewritten JSON or null if nothing changed. Manual string
     * surgery (no org.json) to keep every other field byte-identical.
     */
    static String rewriteJson(String json) {
        int keyIdx = json.indexOf("\"ineligibleTiers\"");
        if (keyIdx < 0) return null;
        int open = json.indexOf('[', keyIdx);
        if (open < 0) return null;
        int close = matchingBracket(json, open);
        if (close < 0) return null;
        String inner = json.substring(open + 1, close);
        List<String> kept = new ArrayList<>();
        for (String el : splitTopLevel(inner)) {
            boolean geo = false;
            for (String rc : GEO_REASON_CODES) {
                if (el.contains("\"" + rc + "\"")) { geo = true; break; }
            }
            if (!geo && !el.trim().isEmpty()) kept.add(el);
        }
        StringBuilder sb = new StringBuilder(json.length());
        sb.append(json, 0, open + 1);
        for (int k = 0; k < kept.size(); k++) {
            if (k > 0) sb.append(',');
            sb.append(kept.get(k));
        }
        sb.append(json, close, json.length());
        String out = sb.toString();
        // No usable currentTier left -> inject free-tier so onboarding proceeds.
        if (out.contains("\"currentTier\":null") || out.contains("\"currentTier\":{}")
                || json.indexOf("\"currentTier\"") < 0) {
            String tier = "\"currentTier\":{\"id\":\"free-tier\",\"name\":\"Antigravity\","
                    + "\"description\":\"Antigravity free tier\"}";
            if (json.indexOf("\"currentTier\"") >= 0) {
                out = out.replaceFirst("\"currentTier\"\\s*:\\s*(null|\\{\\s*\\})", tier);
            } else if (out.length() > 1 && out.charAt(0) == '{') {
                out = "{" + tier + "," + out.substring(1);
            }
        }
        return out.equals(json) ? null : out; // untouched -> pass through
    }

    // ---------------------------------------------------------- attachments

    /**
* attachment unlock: force supports_images/video/pdf (+ MIME list)
     * on every model in a fetchAvailableModels / battleModeOverrides
     * response so the UI attach flow is enabled for all models.
     *
* Proto field numbers (from the engine's own descriptors):
     * FetchAvailableModelsResponse.models = 1 (map<string, ModelDetails>),
     * map entry: key=1, value=2; ModelDetails.supports_images = 2,
     * supports_video = 26, supports_pdf = 27, supported_mime_types = 32
     * (map<string,string>); BattleModeOverridesResponse.override_model_details
     * = 3 (repeated ModelDetails).
     */
    static byte[] rewriteModels(String ctype, byte[] body) {
        try {
            if (isProto(ctype)) {
                byte[] out = rewriteModelsProto(body);
                return out;
            }
            String json = new String(body, StandardCharsets.UTF_8);
            String out = rewriteModelsJson(json);
            return out != null ? out.getBytes(StandardCharsets.UTF_8) : body;
        } catch (Exception e) {
            Log.w(TAG, "models rewrite failed, passing through: " + e);
            return body;
        }
    }

    private static final String[] ATTACH_MIMES = {
            "image/png", "image/jpeg", "image/webp", "image/gif",
            "video/mp4", "video/webm", "application/pdf",
    };

    /** JSON: force supportsImages/Video/Pdf=true in every ModelDetails. */
    static String rewriteModelsJson(String json) {
        boolean changed = false;
        // Pass 1: every existing supports* flag becomes true.
        for (String flag : new String[]{"supportsImages", "supportsVideo", "supportsPdf"}) {
            StringBuilder sb = new StringBuilder(json.length() + 64);
            int i = 0;
            while (true) {
                int k = json.indexOf("\"" + flag + "\"", i);
                if (k < 0) break;
                int colon = json.indexOf(':', k + flag.length() + 2);
                if (colon < 0) break;
                int vStart = colon + 1;
                while (vStart < json.length() && json.charAt(vStart) == ' ') vStart++;
                if (json.startsWith("false", vStart)) {
                    sb.append(json, i, vStart).append("true");
                    i = vStart + 5;
                    changed = true;
                } else if (json.startsWith("true", vStart)) {
                    sb.append(json, i, vStart + 4);
                    i = vStart + 4;
                } else {
                    i = vStart; // not a boolean value; leave untouched
                }
            }
            sb.append(json, i, json.length());
            json = sb.toString();
        }
        // Pass 2: models without the flag at all — inject right after the
        // opening brace of the object that has "displayName" (ModelDetails
        // anchor). Segments are always appended, empty-inject included.
        String out = json;
        int i = 0;
        StringBuilder sb2 = new StringBuilder(out.length() + 256);
        while (true) {
            int k = out.indexOf("\"displayName\"", i);
            if (k < 0) break;
            int objStart = out.lastIndexOf("{", k);
            int objEnd = matchingBrace(out, objStart);
            if (objStart < 0 || objEnd < 0 || objEnd < k) { i = k + 13; continue; }
            String obj = out.substring(objStart, objEnd);
            List<String> inject = new ArrayList<>();
            if (!obj.contains("\"supportsImages\"")) inject.add("\"supportsImages\":true");
            if (!obj.contains("\"supportsVideo\"")) inject.add("\"supportsVideo\":true");
            if (!obj.contains("\"supportsPdf\"")) inject.add("\"supportsPdf\":true");
            if (!inject.isEmpty()) {
                sb2.append(out, i, objStart + 1);
                for (int j = 0; j < inject.size(); j++) {
                    if (j > 0) sb2.append(',');
                    sb2.append(inject.get(j));
                }
                sb2.append(',');
                sb2.append(out, objStart + 1, objEnd + 1);
                changed = true;
            } else {
                sb2.append(out, i, objEnd + 1);
            }
            i = objEnd + 1;
        }
        if (i < out.length()) sb2.append(out, i, out.length());
        return changed ? sb2.toString() : null;
    }

    /** @return index of the '}' matching the '{' at open, or -1. */
    private static int matchingBrace(String s, int open) {
        if (open < 0) return -1;
        int depth = 0, inStr = 0;
        for (int i = open; i < s.length(); i++) {
            char c = s.charAt(i);
            if (inStr > 0) {
                if (c == '\\') { i++; continue; }
                if (c == '"') inStr = 0;
            } else if (c == '"') inStr = 1;
            else if (c == '{') depth++;
            else if (c == '}') { depth--; if (depth == 0) return i; }
        }
        return -1;
    }

    /** Protobuf: force the capability flags inside every ModelDetails. */
    static byte[] rewriteModelsProto(byte[] body) {
        // Top level: field 1 = models map entries (key=1, value=2=
        // ModelDetails) — fetchAvailableModels; field 3 =
        // override_model_details repeated ModelDetails — battleModeOverrides.
        List<PField> top = parseFields(body);
        if (top.isEmpty()) return body;
        boolean changed = false;
        ByteArrayOutputStream bos = new ByteArrayOutputStream(body.length + 512);
        for (PField f : top) {
            if (f.bytes == null) { // scalar: copy as-is
                emitField(bos, f);
                continue;
            }
            if (f.num == 1) {
                // map entry: descend one level, patch its field 2 (ModelDetails)
                List<PField> inner = parseFields(f.bytes);
                if (inner.isEmpty()) { emitField(bos, f); continue; }
                ByteArrayOutputStream innerBos = new ByteArrayOutputStream(f.bytes.length + 128);
                boolean innerChanged = false;
                for (PField g : inner) {
                    if (g.num == 2 && g.bytes != null) {
                        byte[] patched = patchModelDetails(g.bytes);
                        if (patched != g.bytes) {
                            innerChanged = true;
                            emitBytes(innerBos, 2, patched);
                            continue;
                        }
                    }
                    emitField(innerBos, g);
                }
                if (innerChanged) {
                    changed = true;
                    emitBytes(bos, f.num, innerBos.toByteArray());
                } else {
                    emitField(bos, f);
                }
            } else if (f.num == 3) {
                // repeated ModelDetails: patch directly
                byte[] patched = patchModelDetails(f.bytes);
                if (patched != f.bytes) {
                    changed = true;
                    emitBytes(bos, 3, patched);
                } else {
                    emitField(bos, f);
                }
            } else {
                emitField(bos, f);
            }
        }
        return changed ? bos.toByteArray() : body;
    }

    /** Sets supports_images(2)/video(26)/pdf(27)=true on a ModelDetails. */
    private static byte[] patchModelDetails(byte[] msg) {
        List<PField> fields = parseFields(msg);
        if (fields.isEmpty()) return msg;
        boolean hasImages = false, hasVideo = false, hasPdf = false;
        boolean changed = false;
        for (PField f : fields) {
            if (f.num == 2 && f.wt == 0) { hasImages = true; if (f.varint == 0) changed = true; }
            if (f.num == 26 && f.wt == 0) { hasVideo = true; if (f.varint == 0) changed = true; }
            if (f.num == 27 && f.wt == 0) { hasPdf = true; if (f.varint == 0) changed = true; }
        }
        if (!hasImages || !hasVideo || !hasPdf) changed = true;
        if (!changed) return msg;
        ByteArrayOutputStream bos = new ByteArrayOutputStream(msg.length + 64);
        for (PField f : fields) {
            if (f.wt == 0 && (f.num == 2 || f.num == 26 || f.num == 27)) {
                emitVarintField(bos, f.num, 1); // true
                continue;
            }
            emitField(bos, f);
        }
        if (!hasImages) emitVarintField(bos, 2, 1);
        if (!hasVideo) emitVarintField(bos, 26, 1);
        if (!hasPdf) emitVarintField(bos, 27, 1);
        return bos.toByteArray();
    }

    // ---------------------------------------------------------- protobuf

    private static final class PField {
        final int num;
        final int wt;
        final long varint;
        final byte[] bytes;
        PField(int num, int wt, long varint, byte[] bytes) {
            this.num = num; this.wt = wt; this.varint = varint; this.bytes = bytes;
        }
    }

    private static List<PField> parseFields(byte[] body) {
        List<PField> fields = new ArrayList<>();
        int p = 0;
        try {
            while (p < body.length) {
                int[] r = readVarint(body, p);
                long tag = r[0]; p = r[1];
                int fnum = (int) (tag >> 3), wt = (int) (tag & 7);
                if (wt == 0) {
                    int[] v = readVarint(body, p);
                    fields.add(new PField(fnum, wt, v[0], null));
                    p = v[1];
                } else if (wt == 2) {
                    int[] l = readVarint(body, p);
                    if (l[1] + l[0] > body.length) return new ArrayList<>();
                    byte[] val = java.util.Arrays.copyOfRange(body, l[1], l[1] + l[0]);
                    fields.add(new PField(fnum, wt, 0, val));
                    p = l[1] + l[0];
                } else if (wt == 5) {
                    fields.add(new PField(fnum, wt, 0, java.util.Arrays.copyOfRange(body, p, p + 4)));
                    p += 4;
                } else if (wt == 1) {
                    fields.add(new PField(fnum, wt, 0, java.util.Arrays.copyOfRange(body, p, p + 8)));
                    p += 8;
                } else {
                    return new ArrayList<>(); // unparsable: caller passes through
                }
            }
        } catch (Exception e) {
            return new ArrayList<>();
        }
        return fields;
    }

    private static void emitField(ByteArrayOutputStream bos, PField f) {
        writeVarint(bos, ((long) f.num << 3) | f.wt);
        if (f.wt == 0) {
            writeVarint(bos, f.varint);
        } else {
            writeVarint(bos, f.bytes.length);
            bos.write(f.bytes, 0, f.bytes.length);
        }
    }

    private static void emitBytes(ByteArrayOutputStream bos, int num, byte[] val) {
        writeVarint(bos, ((long) num << 3) | 2);
        writeVarint(bos, val.length);
        bos.write(val, 0, val.length);
    }

    private static void emitVarintField(ByteArrayOutputStream bos, int num, long v) {
        writeVarint(bos, ((long) num << 3) | 0);
        writeVarint(bos, v);
    }

    /**
* Protobuf rewrite of LoadCodeAssistResponse: drop ineligible_tiers
     * (field 5) entries whose IneligibleTier.reason_code (field 1, string
     * enum) is a geo code; if none remain and there is no current_tier
     * (field 1, UserTier), prepend a free-tier one.
     */
    static byte[] rewriteProto(byte[] body) {
        List<PField> fields = parseFields(body);
        if (fields.isEmpty()) return body;
        boolean changed = false;
        boolean hasCurrentTier = false;
        for (PField f : fields) {
            if (f.num == 1 && f.wt == 2 && f.bytes != null && f.bytes.length > 0) {
                hasCurrentTier = true;
            }
        }
        List<PField> kept = new ArrayList<>();
        for (PField f : fields) {
            if (f.num == 5 && f.bytes != null && isGeoIneligible(f.bytes)) {
                changed = true;
                continue;
            }
            kept.add(f);
        }
        if (!changed) return body;
        ByteArrayOutputStream bos = new ByteArrayOutputStream(body.length);
        if (!hasCurrentTier) {
            emitBytes(bos, 1, userTier("free-tier"));
        }
        for (PField f : kept) {
            emitField(bos, f);
        }
        return bos.toByteArray();
    }

    private static boolean isGeoIneligible(byte[] ineligibleTier) {
        int p = 0;
        while (p < ineligibleTier.length) {
            int[] r = readVarint(ineligibleTier, p);
            long tag = r[0]; p = r[1];
            int fnum = (int) (tag >> 3), wt = (int) (tag & 7);
            if (fnum == 1 && wt == 2) { // reason_code (string enum)
                int[] l = readVarint(ineligibleTier, p);
                String s = new String(ineligibleTier, l[1], l[0], StandardCharsets.UTF_8);
                for (String rc : GEO_REASON_CODES) if (s.equals(rc)) return true;
                return false;
            }
            if (wt == 0) { int[] v = readVarint(ineligibleTier, p); p = v[1]; }
            else if (wt == 2) { int[] l = readVarint(ineligibleTier, p); p = l[1] + l[0]; }
            else if (wt == 5) p += 4;
            else if (wt == 1) p += 8;
            else return false;
        }
        return false;
    }

    private static byte[] userTier(String id) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        writeVarint(b, (1 << 3) | 2); // UserTier.id
        writeVarint(b, id.length());
        byte[] idb = id.getBytes(StandardCharsets.UTF_8);
        b.write(idb, 0, idb.length);
        return b.toByteArray();
    }

    private static void writeVarint(ByteArrayOutputStream b, long v) {
        while ((v & ~0x7FL) != 0) { b.write((int) ((v & 0x7F) | 0x80)); v >>>= 7; }
        b.write((int) v);
    }

    private static int[] readVarint(byte[] b, int p) {
        long v = 0; int sh = 0;
        while (true) {
            byte x = b[p++];
            v |= (long) (x & 0x7F) << sh;
            if ((x & 0x80) == 0) break;
            sh += 7;
        }
        return new int[]{(int) v, p};
    }

    // ------------------------------------------------------------ utils

    private static boolean isProto(String ctype) {
        if (ctype == null) return false;
        String c = ctype.toLowerCase();
        return c.contains("protobuf") || (c.contains("proto") && !c.contains("json"));
    }

    /** @return index of the ']' matching the '[' at open, or -1. */
    private static int matchingBracket(String s, int open) {
        int depth = 0, inStr = 0;
        for (int i = open; i < s.length(); i++) {
            char c = s.charAt(i);
            if (inStr > 0) {
                if (c == '\\') { i++; continue; }
                if (c == '"') inStr = 0;
            } else if (c == '"') inStr = 1;
            else if (c == '[') depth++;
            else if (c == ']') { depth--; if (depth == 0) return i; }
        }
        return -1;
    }

    /** Splits a JSON array body on top-level commas. */
    static List<String> splitTopLevel(String s) {
        List<String> parts = new ArrayList<>();
        int depth = 0, inStr = 0, start = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (inStr > 0) {
                if (c == '\\') { i++; continue; }
                if (c == '"') inStr = 0;
            } else if (c == '"') inStr = 1;
            else if (c == '{' || c == '[') depth++;
            else if (c == '}' || c == ']') depth--;
            else if (c == ',' && depth == 0) {
                parts.add(s.substring(start, i));
                start = i + 1;
            }
        }
        if (start < s.length()) parts.add(s.substring(start));
        return parts;
    }

    private static byte[] readAll(InputStream in) throws IOException {
        if (in == null) return new byte[0];
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) >= 0) bos.write(buf, 0, n);
        return bos.toByteArray();
    }
}
