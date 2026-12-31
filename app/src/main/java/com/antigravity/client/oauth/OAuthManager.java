package com.antigravity.client.oauth;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.os.Handler;
import android.util.Log;
import android.webkit.WebView;

import com.antigravity.client.MainActivity;

import java.util.List;
import java.util.Locale;

/**
 * External-browser OAuth delegation, deep-link callback verification, and
 * token-persistence UI reloader. Adapted from Yhoanes/antigravity-android.
 */
public final class OAuthManager {

    private static final String TAG = "OAuthManager";
    private static final String CALLBACK_SCHEME = "antigravity";
    private static final String CALLBACK_HOST = "auth-success";
    private static final String CALLBACK_HOST_COMPAT = "auth-callback";
    public static final long AUTH_TOKEN_POLL_MS = 400L;
    public static final int AUTH_TOKEN_MAX_ATTEMPTS = 75;
    public static final long RELOAD_DELAY_MS = 600L;

    public interface TokenCallback {
        void onTokenReady();
        void onTimeout();
    }

    /** True when the URL must leave the WebView and open in the system browser. */
    public boolean isAuthUrl(String url) {
        if (url == null) return false;
        Uri uri;
        try {
            uri = Uri.parse(url);
        } catch (Exception e) {
            return false;
        }
        String scheme = uri.getScheme();
        if (scheme == null || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))) {
            return false;
        }
        String host = uri.getHost();
        if (host == null) return false;
        host = host.toLowerCase(Locale.US);
        if (host.equals("accounts.google.com") || host.endsWith(".accounts.google.com")
                || host.equals("accounts.googleusercontent.com")
                || host.equals("oauth2.googleapis.com")) {
            return true;
        }
        String path = uri.getPath() == null ? "" : uri.getPath();
        if ((host.equals("google.com") || host.endsWith(".google.com")) && path.contains("/o/oauth2")) {
            return true;
        }
        return (host.equals("antigravity.google") || host.endsWith(".antigravity.google"))
                && path.contains("/auth");
    }

    /** Resolves the real external browser package, filtering GMS / disambiguation. */
    public static String resolveDefaultBrowserPackage(Context context) {
        if (context == null) return null;
        PackageManager pm = context.getPackageManager();
        if (pm == null) return null;
        Intent probe = new Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com"));
        probe.addCategory(Intent.CATEGORY_BROWSABLE);
        try {
            ResolveInfo def = pm.resolveActivity(probe, PackageManager.MATCH_DEFAULT_ONLY);
            if (def != null && def.activityInfo != null && isRealBrowserPackage(def.activityInfo.packageName)) {
                return def.activityInfo.packageName;
            }
        } catch (Throwable ignored) {}
        try {
            List<ResolveInfo> list = pm.queryIntentActivities(probe, 0);
            if (list != null) {
                for (ResolveInfo info : list) {
                    if (info != null && info.activityInfo != null
                            && isRealBrowserPackage(info.activityInfo.packageName)) {
                        return info.activityInfo.packageName;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static boolean isRealBrowserPackage(String pkg) {
        return pkg != null && !pkg.isEmpty()
                && !"android".equals(pkg)
                && !"com.google.android.gms".equals(pkg)
                && !"com.google.android.googlequicksearchbox".equals(pkg);
    }

    /** Opens an http(s) URL in the external browser using active foreground Activity when available. */
    public boolean openInBrowser(Context context, String url) {
        if (context == null || url == null || url.trim().isEmpty()) return false;
        final Uri uri;
        try {
            uri = Uri.parse(url.trim());
        } catch (Exception e) {
            return false;
        }
        String scheme = uri.getScheme();
        if (scheme == null || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))) {
            return false;
        }
        if (isAuthUrl(url)) {
            MainActivity.markOAuthInFlight();
        }
        Context active = MainActivity.activeActivity();
        Context target = active != null ? active : context;
        String pkg = resolveDefaultBrowserPackage(target);
        if (pkg != null) {
            Intent view = new Intent(Intent.ACTION_VIEW, uri);
            view.addCategory(Intent.CATEGORY_BROWSABLE);
            if (active == null) view.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            view.setPackage(pkg);
            try {
                target.startActivity(view);
                Log.i(TAG, "opened in default browser pkg=" + pkg);
                return true;
            } catch (Exception e) {
                Log.w(TAG, "default browser launch failed pkg=" + pkg + ": " + e.getMessage());
            }
        }
        Intent fallback = new Intent(Intent.ACTION_VIEW, uri);
        fallback.addCategory(Intent.CATEGORY_BROWSABLE);
        if (active == null) fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            target.startActivity(fallback);
            Log.i(TAG, "opened browser via ACTION_VIEW fallback");
            return true;
        } catch (Exception e) {
            try {
                Intent chooser = Intent.createChooser(fallback, "Открыть в браузере");
                if (active == null) chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                target.startActivity(chooser);
                return true;
            } catch (Exception e2) {
                Log.e(TAG, "failed to launch external browser", e2);
                return false;
            }
        }
    }

    /** Handles antigravity://auth-success or auth-callback deep links on MainActivity. */
    public static boolean handleDeepLink(Activity activity, Intent intent, Runnable onSuccess) {
        if (activity == null || intent == null || intent.getData() == null) return false;
        Uri data = intent.getData();
        String host = data.getHost();
        boolean hostOk = CALLBACK_HOST.equals(host) || CALLBACK_HOST_COMPAT.equals(host);
        if (!CALLBACK_SCHEME.equalsIgnoreCase(data.getScheme()) || !hostOk) {
            return false;
        }
        Log.i(TAG, "OAuth deep link received: " + data.getScheme() + "://" + host
                + " tokenPresent=" + OAuthTokenStore.hasToken(activity));
        if (onSuccess != null) onSuccess.run();
        return true;
    }

    /** Polls until the persisted token file appears (non-null) then runs callback. */
    public static void awaitToken(Context context, Handler handler, TokenCallback callback) {
        pollToken(context.getApplicationContext(), handler, 0, callback);
    }

    private static void pollToken(Context appCtx, Handler handler, int attempt, TokenCallback cb) {
        if (OAuthTokenStore.hasToken(appCtx)) {
            handler.post(cb::onTokenReady);
            return;
        }
        if (attempt >= AUTH_TOKEN_MAX_ATTEMPTS) {
            handler.post(cb::onTimeout);
            return;
        }
        handler.postDelayed(() -> pollToken(appCtx, handler, attempt + 1, cb), AUTH_TOKEN_POLL_MS);
    }

    /** Dispatches auth-success events to the loaded Hub WebView. */
    public static void dispatchAuthSuccess(WebView webView) {
        if (webView == null) return;
        webView.evaluateJavascript(
                "(function(){"
                        + "window.dispatchEvent(new CustomEvent('auth-success'));"
                        + "window.dispatchEvent(new MessageEvent('message', {data: {type: 'AUTH_SUCCESS'}}));"
                        + "})();", null);
    }
}
