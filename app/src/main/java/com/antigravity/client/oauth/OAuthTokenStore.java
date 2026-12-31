package com.antigravity.client.oauth;

import android.content.Context;

import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;

/**
 * Null-safe handle to the persisted OAuth token files written by language_server.
 * Adapted from Yhoanes/antigravity-android.
 */
public final class OAuthTokenStore {

    private static final String TOKEN_DIR = ".gemini";
    private static final String TOKEN_NAME = "jetski-standalone-oauth-token";
    private static final String TOKEN_UNIFIED_NAME = "jetski-standalone-oauth-token-unified";
    private static final String TOKEN_UNIFIED_SESSION_NAME = "jetski-standalone-oauth-token-unified-session";
    private static final int MAX_SCAN = 8192;

    private OAuthTokenStore() {}

    public static File tokenFile(Context context) {
        if (context == null) return null;
        return new File(new File(context.getFilesDir(), TOKEN_DIR), TOKEN_NAME);
    }

    public static File unifiedTokenFile(Context context) {
        if (context == null) return null;
        return new File(new File(context.getFilesDir(), TOKEN_DIR), TOKEN_UNIFIED_NAME);
    }

    public static File unifiedSessionFile(Context context) {
        if (context == null) return null;
        return new File(new File(context.getFilesDir(), TOKEN_DIR), TOKEN_UNIFIED_SESSION_NAME);
    }

    /** True once the core has persisted a non-null exchanged OAuth token. */
    public static boolean hasToken(Context context) {
        File unified = unifiedTokenFile(context);
        File unifiedSession = unifiedSessionFile(context);
        if (unified != null && unified.isFile() && unified.length() > 32
                && (unifiedSession == null || unifiedSession.exists())) {
            return true;
        }
        File file = tokenFile(context);
        if (file == null || !file.isFile() || file.length() == 0) {
            return false;
        }
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] buf = new byte[(int) Math.min(file.length(), MAX_SCAN)];
            int n = in.read(buf);
            if (n <= 0) return false;
            return !isNullOrBlankToken(new String(buf, 0, n, StandardCharsets.UTF_8));
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean isNullOrBlankToken(String text) {
        if (text == null) return true;
        String t = text.trim();
        if (t.isEmpty()) return true;
        int at = t.indexOf("\"token\"");
        if (at < 0) return false;
        int colon = t.indexOf(':', at);
        if (colon < 0) return false;
        int i = colon + 1;
        while (i < t.length() && Character.isWhitespace(t.charAt(i))) i++;
        return t.startsWith("null", i);
    }
}
