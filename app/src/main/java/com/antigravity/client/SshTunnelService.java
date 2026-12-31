package com.antigravity.client;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
* Leftover from the SSH-tunnel prototype: only the /auth/mint helper is
 * still used (by the standalone mode) to exchange the CSRF token for a
 * one-time UI bootstrap token.
 */
public final class SshTunnelService {

    private SshTunnelService() {}

    /** Mints a one-time UI bootstrap token from POST /auth/mint. */
    static String mintToken(String baseUrl, String csrf) throws Exception {
        URL url = new URL(baseUrl + "/auth/mint");
        HttpURLConnection conn = (HttpURLConnection) url.openConnection(java.net.Proxy.NO_PROXY);
        conn.setRequestMethod("POST");
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setRequestProperty("x-codeium-csrf-token", csrf);
        conn.setDoOutput(true);
        conn.setConnectTimeout(8000);
        conn.setReadTimeout(8000);
        try (OutputStream os = conn.getOutputStream()) {
            os.write("{}".getBytes(StandardCharsets.UTF_8));
        }
        int code = conn.getResponseCode();
        if (code != 200) {
            throw new IllegalStateException("POST /auth/mint: HTTP " + code);
        }
        BufferedReader reader = new BufferedReader(
                new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder();
        String line;
        while ((line = reader.readLine()) != null) sb.append(line);
        JSONObject parsed = new JSONObject(sb.toString());
        String token = parsed.optString("bootstrapToken", null);
        if (token == null || token.isEmpty()) {
            throw new IllegalStateException("Ответ /auth/mint без bootstrapToken");
        }
        return token;
    }
}
