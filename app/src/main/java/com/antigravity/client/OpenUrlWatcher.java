package com.antigravity.client;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.Uri;
import android.os.Build;
import android.os.FileObserver;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import com.antigravity.client.oauth.OAuthManager;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Watches all channels by which language_server or its child shells request
 * opening a URL (OAuth login / external links):
 * 1) stdout prefixes (AGY_OPEN_URL=, ANTIGRAVITY_OPEN_URL:) & safe OAuth regex,
 * 2) $FILES_DIR/.open_url_queue written by xdg-open / browser shims,
 * 3) dev open-url socket bridge calls,
 * 4) ACTION_OPEN_URL internal broadcasts.
 *
 * Adapted from Yhoanes/antigravity-android.
 */
final class OpenUrlWatcher {

    private static final String TAG = "OpenUrlWatcher";
    static final String QUEUE_FILE_NAME = ".open_url_queue";
    private static final String ACTION_OPEN_URL = "com.antigravity.client.ACTION_OPEN_URL";
    private static final String ACTION_OPEN_URL_COMPAT = "com.agy.ACTION_OPEN_URL";
    private static final Pattern URL_PATTERN =
            Pattern.compile("https?://[\\w\\-\\.\\~:\\?\\#\\[\\]\\@\\!\\$\\&\\'\\(\\)\\*\\+,;=%/]+");

    private final Context appContext;
    private final OAuthManager oauth = new OAuthManager();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Object queueLock = new Object();
    private final File queueFile;

    private volatile String lastDispatchedUrl = "";
    private volatile long lastDispatchedTime = 0L;
    private FileObserver queueObserver;
    private ScheduledExecutorService queuePoller;

    private final BroadcastReceiver openUrlReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null) return;
            String url = intent.getStringExtra("url");
            if (url != null && !url.trim().isEmpty()) {
                Log.i(TAG, "broadcast ACTION_OPEN_URL: " + redactUrl(url));
                dispatchIfValid(url);
            }
        }
    };

    OpenUrlWatcher(Context context) {
        this.appContext = context.getApplicationContext();
        this.queueFile = new File(this.appContext.getFilesDir(), QUEUE_FILE_NAME);
    }

    @SuppressWarnings("deprecation")
    void start() {
        try {
            if (queueFile.isFile()) {
                //noinspection ResultOfMethodCallIgnored
                queueFile.delete();
            }
        } catch (Throwable ignored) {}
        try {
            IntentFilter filter = new IntentFilter(ACTION_OPEN_URL);
            filter.addAction(ACTION_OPEN_URL_COMPAT);
            if (Build.VERSION.SDK_INT >= 33) {
                appContext.registerReceiver(openUrlReceiver, filter, Context.RECEIVER_EXPORTED);
            } else {
                appContext.registerReceiver(openUrlReceiver, filter);
            }
        } catch (Throwable t) {
            Log.w(TAG, "receiver registration failed: " + t.getMessage());
        }
        try {
            final int mask = FileObserver.CLOSE_WRITE | FileObserver.MODIFY
                    | FileObserver.MOVED_TO | FileObserver.CREATE;
            queueObserver = new FileObserver(appContext.getFilesDir().getAbsolutePath(), mask) {
                @Override
                public void onEvent(int event, String path) {
                    if (QUEUE_FILE_NAME.equals(path)) {
                        drainQueueFile();
                    }
                }
            };
            queueObserver.startWatching();
        } catch (Throwable t) {
            Log.w(TAG, "FileObserver setup notice: " + t.getMessage());
        }
        try {
            queuePoller = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "OpenUrlQueueWatcher");
                t.setDaemon(true);
                return t;
            });
            queuePoller.scheduleWithFixedDelay(this::drainQueueFile, 600, 600, TimeUnit.MILLISECONDS);
        } catch (Throwable t) {
            Log.w(TAG, "queuePoller setup notice: " + t.getMessage());
        }
    }

    void stop() {
        try { appContext.unregisterReceiver(openUrlReceiver); } catch (Throwable ignored) {}
        try {
            if (queueObserver != null) { queueObserver.stopWatching(); queueObserver = null; }
        } catch (Throwable ignored) {}
        try {
            if (queuePoller != null) { queuePoller.shutdownNow(); queuePoller = null; }
        } catch (Throwable ignored) {}
    }

    private void drainQueueFile() {
        if (!queueFile.isFile() || queueFile.length() == 0) return;
        List<String> urls = new ArrayList<>();
        synchronized (queueLock) {
            if (!queueFile.isFile() || queueFile.length() == 0) return;
            File snap = new File(queueFile.getParentFile(), QUEUE_FILE_NAME + ".drain");
            //noinspection ResultOfMethodCallIgnored
            snap.delete();
            File readTarget = queueFile.renameTo(snap) ? snap : queueFile;
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(new FileInputStream(readTarget), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    String trimmed = line.trim();
                    if (!trimmed.isEmpty()) urls.add(trimmed);
                }
            } catch (Throwable ignored) {
            } finally {
                //noinspection ResultOfMethodCallIgnored
                readTarget.delete();
            }
        }
        for (String u : urls) {
            dispatchIfValid(u);
        }
    }

    /** Parses engine stdout/stderr lines for OPEN_URL markers or OAuth URLs. */
    void handleStreamLine(String line) {
        if (line == null || line.isEmpty()) return;
        for (String prefix : new String[]{"AGY_OPEN_URL=", "ANTIGRAVITY_OPEN_URL:", "ANTIGRAVITY_OPEN_URL="}) {
            int at = line.indexOf(prefix);
            if (at >= 0) {
                dispatchIfValid(line.substring(at + prefix.length()).trim());
                return;
            }
        }
        if (isGoHttpLogLine(line)) return;
        if (line.contains("accounts.google.com/o/oauth2/") || line.contains("antigravity.google/")) {
            Matcher m = URL_PATTERN.matcher(line);
            while (m.find()) {
                String candidate = m.group();
                if (isInteractiveAuthFallbackUrl(candidate)) {
                    Log.i(TAG, "stream regex detected auth URL: " + redactUrl(candidate));
                    dispatchIfValid(candidate);
                }
            }
        }
    }

    boolean dispatchIfValid(String url) {
        if (url == null) return false;
        url = url.trim();
        if (url.isEmpty() || (!url.startsWith("http://") && !url.startsWith("https://"))) {
            return false;
        }
        long now = System.currentTimeMillis();
        if (url.equals(lastDispatchedUrl) && (now - lastDispatchedTime) < 1500L) {
            return true;
        }
        lastDispatchedUrl = url;
        lastDispatchedTime = now;
        final String targetUrl = url;
        Log.i(TAG, "dispatching external URL: " + redactUrl(targetUrl));
        Supervisor.event("info", "oauth", "open-url: " + redactUrl(targetUrl));
        mainHandler.post(() -> {
            if (!oauth.openInBrowser(appContext, targetUrl)) {
                Log.w(TAG, "no browser accepted url: " + redactUrl(targetUrl));
            }
        });
        return true;
    }

    private static boolean isGoHttpLogLine(String line) {
        return line.contains("Get \"http")
                || line.contains("Post \"http")
                || line.contains("Head \"http")
                || line.contains("http_helpers.go:")
                || line.contains("cache.go:")
                || line.contains("errorreport.go:")
                || line.contains("error_parsing.go:")
                || line.contains("rpcs_plugin_auth.go:");
    }

    private static boolean isInteractiveAuthFallbackUrl(String url) {
        if (url == null || url.contains("client_id=mock-client")) return false;
        try {
            Uri uri = Uri.parse(url);
            String scheme = uri.getScheme();
            String host = uri.getHost();
            String path = uri.getPath() == null ? "" : uri.getPath();
            if (scheme == null || host == null) return false;
            if (!"https".equalsIgnoreCase(scheme) && !"http".equalsIgnoreCase(scheme)) return false;
            host = host.toLowerCase(Locale.US);
            if (host.equals("googleapis.com") || host.endsWith(".googleapis.com")) return false;
            if ((host.equals("accounts.google.com") || host.endsWith(".accounts.google.com"))
                    && path.startsWith("/o/oauth2/")) {
                return true;
            }
            return (host.equals("antigravity.google") || host.endsWith(".antigravity.google"))
                    && path.contains("/auth");
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static String redactUrl(String url) {
        if (url == null || url.isEmpty()) return "";
        int q = url.indexOf('?');
        int h = url.indexOf('#');
        int cut = (q >= 0 && h >= 0) ? Math.min(q, h) : (q >= 0 ? q : h);
        return cut >= 0 ? url.substring(0, cut) : url;
    }
}
