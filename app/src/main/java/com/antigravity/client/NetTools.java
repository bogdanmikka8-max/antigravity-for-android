package com.antigravity.client;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
* android-free HTTP/1.1 primitives shared by UnlockProxy (TLS
 * interceptor) and ConnectRelay (plain CONNECT proxy). Zero android.*
* imports so the parsing layer can be unit-tested on a desktop JVM.
 *
* Everything here is deliberately allocation-light: the proxy handles
 * bodies up to 256 MiB, so we stream into growing buffers instead of
 * pre-allocating (the pre-allocation OOMed the pool thread).
 */
final class NetTools {

    private NetTools() {}

    /** Parsed inbound HTTP request (method, path, headers, body). */
    static final class Request {
        String method;
        String path;
        Map<String, List<String>> headers = new HashMap<>();
        byte[] body = new byte[0];
        /** set when the request carried Transfer-Encoding: chunked. */
        boolean chunkedRequest;

        String header(String k) {
            for (Map.Entry<String, List<String>> e : headers.entrySet()) {
                if (e.getKey().equalsIgnoreCase(k)) return e.getValue().get(0);
            }
            return null;
        }
    }

    /** Outbound HTTP response (code, type, body). */
    static final class Response {
        int code;
        String contentType;
        byte[] body;
        Response(int code, String contentType, byte[] body) {
            this.code = code; this.contentType = contentType; this.body = body;
        }
    }

    /** Body over cap / malformed request framing. */
    static final class TooLargeException extends IOException {
        TooLargeException(String msg) { super(msg); }
    }

    /**
* Reads one HTTP/1.1 request from a blocking stream. Supports both
     * Content-Length and chunked request bodies (the engine sends
     * chunked for streaming agent RPCs; the original parser assumed
     * Content-Length and left chunk tails in the socket buffer, corrupting
     * the NEXT keep-alive request on the same connection — one of the
     * "long prompt breaks the session" failure modes).
     *
* @param maxBody hard cap in bytes; larger bodies throw TooLargeException
     * @return the request, or null on clean EOF before any bytes
     */
    static Request readRequest(InputStream in, int maxBody) throws IOException {
        String line = readLine(in);
        if (line == null || line.isEmpty()) return null;
        String[] parts = line.split(" ");
        if (parts.length < 2) return null;
        Request r = new Request();
        r.method = parts[0];
        r.path = parts[1];
        long contentLength = -1;
        boolean chunked = false;
        while (true) {
            String h = readLine(in);
            if (h == null || h.isEmpty()) break;
            int c = h.indexOf(':');
            if (c <= 0) continue;
            String k = h.substring(0, c).trim();
            String v = h.substring(c + 1).trim();
            List<String> list = r.headers.get(k);
            if (list == null) { list = new ArrayList<>(); r.headers.put(k, list); }
            list.add(v);
            if (k.equalsIgnoreCase("content-length")) {
                try { contentLength = Long.parseLong(v); } catch (Exception ignore) {}
            }
            if (k.equalsIgnoreCase("transfer-encoding")
                    && v.toLowerCase().contains("chunked")) {
                chunked = true;
            }
        }
        r.chunkedRequest = chunked;
        if (chunked) {
            r.body = readChunked(in, maxBody);
            return r;
        }
        if (contentLength < 0) contentLength = 0; // GET/DELETE without body
        if (contentLength > maxBody) {
            throw new TooLargeException("request body " + contentLength + " over " + maxBody);
        }
        r.body = readBody(in, contentLength, maxBody);
        return r;
    }

    /** Reads exactly len bytes (EOF-tolerant) into a fresh array. */
    static byte[] readBody(InputStream in, long len, int maxBody) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(8192);
        byte[] buf = new byte[16384];
        while (bos.size() < len) {
            int n = in.read(buf, 0, (int) Math.min(buf.length, len - bos.size()));
            if (n < 0) break;
            bos.write(buf, 0, n);
            if (bos.size() > maxBody) {
                throw new TooLargeException("body over " + maxBody);
            }
        }
        return bos.toByteArray();
    }

    /**
* RFC 2616 chunked transfer decoding. Shared by the request parser and
     * SocketUrlConnection's response reader.
     */
    static byte[] readChunked(InputStream in, int maxBody) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(8192);
        while (true) {
            String sizeLine = readLine(in);
            if (sizeLine == null) break;
            int semi = sizeLine.indexOf(';');
            if (semi >= 0) sizeLine = sizeLine.substring(0, semi);
            long size;
            try {
                size = Long.parseLong(sizeLine.trim(), 16);
            } catch (NumberFormatException e) {
                throw new IOException("bad chunk size: " + sizeLine);
            }
            if (size == 0) break; // final chunk
            byte[] chunk = new byte[(int) Math.min(size, 1 << 20)];
            long left = size;
            while (left > 0) {
                int n = in.read(chunk, 0, (int) Math.min(chunk.length, left));
                if (n < 0) throw new IOException("EOF inside chunk");
                bos.write(chunk, 0, n);
                left -= n;
                if (bos.size() > maxBody) {
                    throw new TooLargeException("chunked body over " + maxBody);
                }
            }
            readLine(in); // trailing CRLF after each chunk
        }
        // swallow optional trailers up to the final CRLF
        while (true) {
            String t = readLine(in);
            if (t == null || t.isEmpty()) break;
        }
        return bos.toByteArray();
    }

    /**
* Reads a CRLF-terminated line as ISO-8859-1 bytes (header-safe).
     * Guarded at 16 KiB so a hostile/broken peer cannot stall us forever.
     */
    static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(96);
        int prev = -1;
        while (true) {
            int b = in.read();
            if (b < 0) return bos.size() == 0 ? null : bos.toString("ISO-8859-1");
            if (b == '\n') {
                if (prev == '\r') break;
                return bos.toString("ISO-8859-1");
            }
            prev = b;
            if (b != '\r') bos.write(b);
            if (bos.size() > 16384) return bos.toString("ISO-8859-1");
        }
        return bos.toString("ISO-8859-1");
    }

    /** Serializes a response with Content-Length + keep-alive. */
    static void writeResponse(OutputStream out, Response r) throws IOException {
        byte[] body = r.body == null ? new byte[0] : r.body;
        StringBuilder h = new StringBuilder();
        h.append("HTTP/1.1 ").append(r.code).append(' ')
                .append(reason(r.code)).append("\r\n");
        h.append("Content-Type: ").append(r.contentType).append("\r\n");
        h.append("Content-Length: ").append(body.length).append("\r\n");
        h.append("Connection: keep-alive\r\n\r\n");
        out.write(h.toString().getBytes(StandardCharsets.ISO_8859_1));
        out.write(body);
        out.flush();
    }

    static String reason(int code) {
        switch (code) {
            case 200: return "OK";
            case 400: return "Bad Request";
            case 401: return "Unauthorized";
            case 403: return "Forbidden";
            case 404: return "Not Found";
            case 413: return "Payload Too Large";
            case 429: return "Too Many Requests";
            case 500: return "Internal Server Error";
            case 502: return "Bad Gateway";
            case 503: return "Service Unavailable";
            default: return "Status";
        }
    }

    /**
* writes a response header announcing a close-delimited body
     * (Connection: close, no Content-Length) and streams the body through
     * as it arrives — used for SSE / streaming agent turns so the first
     * tokens reach the engine UI immediately instead of after the whole
     * response is buffered. The connection is closed afterwards: without
     * a length the client could not know where the body ends otherwise.
     */
    static void writeStreamingHead(OutputStream out, int code, String contentType)
            throws IOException {
        StringBuilder h = new StringBuilder();
        h.append("HTTP/1.1 ").append(code).append(' ')
                .append(reason(code)).append("\r\n");
        h.append("Content-Type: ").append(contentType).append("\r\n");
        h.append("Cache-Control: no-cache\r\n");
        h.append("Connection: close\r\n\r\n");
        out.write(h.toString().getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
    }

    /** Streams in -> out in low-latency 4 KiB slices until EOF. Returns bytes copied. */
    static long copyStream(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[4096];
        long total = 0;
        int n;
        while ((n = in.read(buf)) >= 0) {
            if (n > 0) {
                out.write(buf, 0, n);
                out.flush(); // SSE: every token chunk flushes immediately
                total += n;
            }
        }
        return total;
    }

    /**
* live chunked-transfer decoder — reads one chunk at a time from
     * the wire instead of accumulating the whole body. close() stops
     * mid-stream cleanly (client went away). Used by the SSE path so the
     * first tokens are delivered while upstream is still generating.
     */
    static final class LiveChunkedStream extends InputStream {
        private final InputStream in;
        private long remaining; // bytes left in the current chunk
        private boolean done;
        private final int maxBody;
        private long total;

        LiveChunkedStream(InputStream in, int maxBody) {
            this.in = in;
            this.maxBody = maxBody;
        }

        private void startChunk() throws IOException {
            while (remaining == 0 && !done) {
                String sizeLine = NetTools.readLine(in);
                if (sizeLine == null) { done = true; return; }
                int semi = sizeLine.indexOf(';');
                if (semi >= 0) sizeLine = sizeLine.substring(0, semi);
                long size;
                try {
                    size = Long.parseLong(sizeLine.trim(), 16);
                } catch (NumberFormatException e) {
                    throw new IOException("bad chunk size: " + sizeLine);
                }
                if (size == 0) {
                    // final chunk — swallow trailers up to the blank line
                    while (true) {
                        String t = NetTools.readLine(in);
                        if (t == null || t.isEmpty()) break;
                    }
                    done = true;
                    return;
                }
                remaining = size;
                return;
            }
        }

        @Override public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n < 0 ? -1 : (one[0] & 0xFF);
        }

        @Override public int read(byte[] b, int off, int len) throws IOException {
            if (done) return -1;
            startChunk();
            if (done) return -1;
            int n = in.read(b, off, (int) Math.min(len, remaining));
            if (n < 0) { done = true; return -1; }
            remaining -= n;
            total += n;
            if (total > maxBody) throw new TooLargeException("streaming body over " + maxBody);
            if (remaining == 0) readLine(in); // trailing CRLF
            return n;
        }
    }

    /**
     * Minimal socks5 CONNECT (RFC 1928) without auth — compatibility wrapper.
     */
    static Socket socks5Connect(String proxyHost, int proxyPort,
            String dstHost, int dstPort, int connectTimeoutMs) throws IOException {
        return socks5Connect(proxyHost, proxyPort, null, null, dstHost, dstPort, connectTimeoutMs);
    }

    /**
     * v41: SOCKS5 CONNECT (RFC 1928 + RFC 1929 username/password auth).
     * Always sends ATYP=3 (domain name) so DNS resolves remotely (socks5h semantics).
     */
    static Socket socks5Connect(String proxyHost, int proxyPort,
            String user, String pass,
            String dstHost, int dstPort, int connectTimeoutMs) throws IOException {
        Socket s = new Socket();
        s.setTcpNoDelay(true);
        s.setKeepAlive(true);
        s.connect(new InetSocketAddress(proxyHost, proxyPort), connectTimeoutMs);
        s.setSoTimeout(120000);
        OutputStream out = s.getOutputStream();
        InputStream in = s.getInputStream();
        boolean hasAuth = user != null && !user.isEmpty();
        if (hasAuth) {
            // greeting: VER=5, 2 methods: NO AUTH (0x00), USER/PASS (0x02)
            out.write(new byte[]{0x05, 0x02, 0x00, 0x02});
        } else {
            // greeting: VER=5, 1 method: NO AUTH (0x00)
            out.write(new byte[]{0x05, 0x01, 0x00});
        }
        out.flush();
        int ver = in.read();
        int method = in.read();
        if (ver != 5 || (method != 0 && method != 2)) {
            s.close();
            throw new IOException("socks5: proxy rejected auth greeting (ver=" + ver + ", method=" + method + ")");
        }
        if (method == 2) {
            if (!hasAuth) {
                s.close();
                throw new IOException("socks5: proxy requires username/password");
            }
            byte[] uBytes = user.getBytes(StandardCharsets.UTF_8);
            byte[] pBytes = (pass == null ? "" : pass).getBytes(StandardCharsets.UTF_8);
            if (uBytes.length > 255 || pBytes.length > 255) {
                s.close();
                throw new IOException("socks5: credentials too long");
            }
            byte[] auth = new byte[3 + uBytes.length + pBytes.length];
            auth[0] = 0x01; // RFC 1929 subnegotiation version
            auth[1] = (byte) uBytes.length;
            System.arraycopy(uBytes, 0, auth, 2, uBytes.length);
            auth[2 + uBytes.length] = (byte) pBytes.length;
            System.arraycopy(pBytes, 0, auth, 3 + uBytes.length, pBytes.length);
            out.write(auth);
            out.flush();
            int authVer = in.read();
            int authStatus = in.read();
            if (authVer != 1 || authStatus != 0) {
                s.close();
                throw new IOException("socks5: authentication failed (status=" + authStatus + ")");
            }
        }
        // CONNECT: VER=5 CMD=1 RSV=0 ATYP=3 len host port
        byte[] h = dstHost.getBytes(StandardCharsets.US_ASCII);
        byte[] req = new byte[7 + h.length];
        req[0] = 5; req[1] = 1; req[2] = 0; req[3] = 3; req[4] = (byte) h.length;
        System.arraycopy(h, 0, req, 5, h.length);
        req[5 + h.length] = (byte) (dstPort >> 8);
        req[6 + h.length] = (byte) dstPort;
        out.write(req);
        out.flush();
        if (in.read() != 5) { s.close(); throw new IOException("socks5: bad reply VER"); }
        int rep = in.read(); in.read(); // REP, RSV
        int atyp = in.read();
        int skip = atyp == 1 ? 4 : atyp == 4 ? 16 : atyp == 3 ? in.read() : 0;
        for (int i = 0; i < skip + 2; i++) if (in.read() < 0) break;
        if (rep != 0) {
            s.close();
            throw new IOException("socks5: CONNECT failed, REP=" + rep);
        }
        s.setSoTimeout(0);
        return s;
    }
}
