package com.antigravity.client;

import android.annotation.SuppressLint;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;
import android.view.View;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.progressindicator.LinearProgressIndicator;

/**
* Single-activity standalone Antigravity client. First launch unpacks the
 * bundled glibc runtime + Google language_server from assets and starts it
 * (CoreService); the WebView then opens the Hub UI it serves on
 * http://127.0.0.1:45157 with a one-time bootstrap token (#t=...).
 *
* Google sign-in pages are redirected to the default browser/Custom Tab
 * because Google blocks auth inside embedded WebViews.
 *
* file flows:
 * - <input type=file> in the Hub UI (attach photo/file to a chat) opens
 * the system picker via onShowFileChooser;
 * - downloads from the UI land in the system Downloads folder
 * (DownloadListener -> FileBridge.exportToDownloads).
 *
 * The activity is a pure host: splash screen with the engine controls
 * (proxy, region patch, scratch redirect, boot autostart) while the
 * engine boots, then the full Antigravity Hub UI — nothing else on top.
 */
public class MainActivity extends AppCompatActivity implements CoreService.Listener {

    private static final String TAG = "MainActivity";
    private static volatile MainActivity activeInstance;
    private final com.antigravity.client.oauth.OAuthManager oauth =
            new com.antigravity.client.oauth.OAuthManager();
    private final android.os.Handler mainHandler =
            new android.os.Handler(android.os.Looper.getMainLooper());
    private volatile boolean oauthInFlight = false;

    public static MainActivity activeActivity() { return activeInstance; }
    public static boolean isForeground() { return activeInstance != null; }
    public static void markOAuthInFlight() {
        MainActivity act = activeInstance;
        if (act != null) act.oauthInFlight = true;
    }

    private View screenSplash;
    private View screenHost;
    private android.widget.FrameLayout webViewContainer;
    private View screenWeb;
    private View progress;
    private android.widget.TextView statusText;
    private android.widget.TextView hostStatusText;
    private WebView webView;
    private MaterialButton startButton;
    private ValueCallback<Uri[]> fileChooserCallback;
    private ActivityResultLauncher<Intent> fileChooserLauncher;
    private ActivityResultLauncher<String[]> mediaPermLauncher;

    /** persistent JS bridge for blob: downloads; registered once in
     * setupWebView() BEFORE the first loadUrl and kept in a field for the
     * WebView lifetime. */
    private AndroidBlobBridge blobBridge;
    /** Current blob download job; guarded by blobLock. */
    private BlobJob activeBlobJob;
    private final Object blobLock = new Object();
    private final java.util.concurrent.atomic.AtomicInteger blobToken =
            new java.util.concurrent.atomic.AtomicInteger();
    /** mic runtime grant for WebView getUserMedia (voice input). */
    private ActivityResultLauncher<String[]> micPermLauncher;
    /** Page permission request awaiting the runtime dialog. */
    private PermissionRequest pendingWebPermission;
    /** v40: prevents redundant WebView reloads when returning to an already-open chat. */
    private volatile boolean uiLoaded = false;
    private volatile String loadedCsrf = null;
    private int webRecoveryCount = 0;
    private long webRecoveryWindowStart = 0L;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        activeInstance = this;
        setContentView(R.layout.activity_main);

        screenSplash = findViewById(R.id.screen_splash);
        screenHost = findViewById(R.id.screen_host);
        webViewContainer = findViewById(R.id.webview_container);
        screenWeb = webViewContainer;
        progress = findViewById(R.id.splash_orbit);
        statusText = findViewById(R.id.status_text);
        hostStatusText = findViewById(R.id.host_status_text);
        startButton = findViewById(R.id.button_start);

        startButton.setOnClickListener(v -> startCore());
        View openSettingsBtn = findViewById(R.id.button_open_settings);
        if (openSettingsBtn != null) {
            openSettingsBtn.setOnClickListener(v ->
                    startActivity(new Intent(MainActivity.this, SettingsActivity.class)));
        }
        View hostOpenBtn = findViewById(R.id.btn_host_open_ui);
        if (hostOpenBtn != null) {
            hostOpenBtn.setOnClickListener(v -> exitHostMode());
        }
        View hostSettingsBtn = findViewById(R.id.btn_host_settings);
        if (hostSettingsBtn != null) {
            hostSettingsBtn.setOnClickListener(v ->
                    startActivity(new Intent(MainActivity.this, SettingsActivity.class)));
        }
        setupFileFlows();
        applyWebViewProxy(); // WebView traffic follows the user proxy (no-VPN mode)
        requestNotificationPermissionIfNeeded();
        requestStoragePermissionsIfNeeded();

        if (UiPrefs.isHostMode(this)) {
            enterHostMode();
        }

        // Auto-start the engine on every launch: install-and-it-works.
        startCore();
    }

    // ------------------------------------------------------------- files

    /** Web chat attachments + runtime permissions. */
    private void setupFileFlows() {
        // <input type=file> in the Hub UI: system picker (gallery, files,
        // camera). Result URIs go straight to the page.
        fileChooserLauncher = registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(), result -> {
                    if (fileChooserCallback == null) return;
                    Uri[] uris = null;
                    if (result.getResultCode() == RESULT_OK && result.getData() != null) {
                        uris = toUriArray(result.getData());
                    }
                    fileChooserCallback.onReceiveValue(uris);
                    fileChooserCallback = null;
                });

        // Runtime media permissions (photos/videos for the picker on 33+).
        mediaPermLauncher = registerForActivityResult(
                new ActivityResultContracts.RequestMultiplePermissions(),
                granted -> { /* picker works via SAF even if denied */ });

        // mic for the WebView's getUserMedia (voice input in the Hub
        // UI). Answers the pending page permission request on result.
        micPermLauncher = registerForActivityResult(
                new ActivityResultContracts.RequestMultiplePermissions(),
                granted -> {
                    PermissionRequest pending = pendingWebPermission;
                    pendingWebPermission = null;
                    if (pending == null) return;
                    java.util.List<String> ok = new java.util.ArrayList<>();
                    if (granted.getOrDefault(android.Manifest.permission.RECORD_AUDIO, false)
                            && java.util.Arrays.asList(pending.getResources())
                                    .contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE)) {
                        ok.add(PermissionRequest.RESOURCE_AUDIO_CAPTURE);
                    }
                    if (ok.isEmpty()) {
                        runOnUiThread(pending::deny);
                    } else {
                        String[] grant = ok.toArray(new String[0]);
                        runOnUiThread(() -> pending.grant(grant));
                    }
                });

    }

    /** Runtime notification permission on Android 13+ (media picker uses SAF without permissions). */
    private void requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < 33) return;
        if (ContextCompat.checkSelfPermission(this, android.Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            mediaPermLauncher.launch(new String[]{android.Manifest.permission.POST_NOTIFICATIONS});
        }
    }

    /**
     * Legacy storage access (API <= 29): runtime grant so the agent's
     * shell can cd into /storage/emulated/0 without "Permission denied".
     */
    private void requestStoragePermissionsIfNeeded() {
        java.util.List<String> want = new java.util.ArrayList<>();
        if (Build.VERSION.SDK_INT <= 32
                && checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE)
                        != PackageManager.PERMISSION_GRANTED) {
            want.add(android.Manifest.permission.READ_EXTERNAL_STORAGE);
        }
        if (Build.VERSION.SDK_INT <= 29
                && checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                        != PackageManager.PERMISSION_GRANTED) {
            want.add(android.Manifest.permission.WRITE_EXTERNAL_STORAGE);
        }
        if (!want.isEmpty()) {
            mediaPermLauncher.launch(want.toArray(new String[0]));
        }
    }

    /**
* route the WebView's own traffic (Google fonts, Hub UI static
     * assets) through the LOCAL ConnectRelay (127.0.0.1:45160) by default —
     * the same no-VPN funnel the engine uses. When the user configured a
     * proxy, the relay forwards through it; when not, the relay dials out
     * directly. Either way the user configures NOTHING. The engine UI on
     * 127.0.0.1 must bypass the proxy (localhost rule first). Uses
     * androidx.webkit ProxyController; falls back silently when the WebView
     * provider does not support it.
     */
    private void applyWebViewProxy() {
        try {
            if (!androidx.webkit.WebViewFeature.isFeatureSupported(
                    androidx.webkit.WebViewFeature.PROXY_OVERRIDE)) {
                Log.w(TAG, "PROXY_OVERRIDE unsupported — WebView stays direct");
                return;
            }
            androidx.webkit.ProxyController proxyController =
                    androidx.webkit.ProxyController.getInstance();
            java.util.concurrent.Executor direct = new java.util.concurrent.Executor() {
                @Override public void execute(java.lang.Runnable r) { r.run(); }
            };
            // Everything exits via the local relay; loopback stays direct
            // (the engine UI itself lives on 127.0.0.1).
            androidx.webkit.ProxyConfig cfg =
                    new androidx.webkit.ProxyConfig.Builder()
                            .addProxyRule("127.0.0.1:" + CoreService.RELAY_UI_PORT)
                            .addBypassRule("127.0.0.1")
                            .addBypassRule("localhost")
                            .addBypassRule("::1")
                            .addDirect() // relay down -> direct fallback
                            .build();
            proxyController.setProxyOverride(cfg, direct, () -> {});
            Log.i(TAG, "WebView proxy -> local relay 127.0.0.1:" + CoreService.RELAY_UI_PORT);
        } catch (Exception e) {
            Log.w(TAG, "applyWebViewProxy failed: " + e);
        }
    }

    private static Uri[] toUriArray(Intent data) {
        java.util.ArrayList<Uri> out = new java.util.ArrayList<>();
        if (data.getClipData() != null) {
            for (int i = 0; i < data.getClipData().getItemCount(); i++) {
                out.add(data.getClipData().getItemAt(i).getUri());
            }
        } else if (data.getData() != null) {
            out.add(data.getData());
        }
        return out.toArray(new Uri[0]);
    }

    /**
* Saves a download from the engine UI into system Downloads.
     *
* blob: URLs (files the Hub UI generated in memory via
     * URL.createObjectURL) cannot be fetched over HTTP — the bytes live
     * inside the WebView. Instead of a per-download JS interface ( was
     * broken: addJavascriptInterface after the page had loaded never
     * reached the page, and a dotted name "Android.BlobSaver" is not
     * addressable from JS), the page gets a persistent AndroidBlob bridge
     * at setup time; a token ties the JS callbacks to this download, and a
     * watchdog surfaces anything that never starts. http(s) downloads keep
     * the direct fetch path.
     */
    private void saveDownload(final String url, final String mime, final String suggestedName) {
        final String name = cleanDownloadName(
                suggestedName != null && !suggestedName.isEmpty() ? suggestedName : fileNameFromUrl(url));
        if (url != null && url.startsWith("blob:")) {
            final int token = blobToken.incrementAndGet();
            final BlobJob job = new BlobJob(name, mime);
            synchronized (blobLock) { activeBlobJob = job; }
            // Watchdog: if the script never reports back (bridge missing,
            // page JS killed it, blob revoked before fetch), tell the user
            // instead of failing silently.
            webView.postDelayed(() -> {
                boolean dead;
                synchronized (blobLock) {
                    dead = activeBlobJob == job && !job.started.get();
                }
                if (dead) {
                    Log.e(TAG, "blob download watchdog: no JS response for " + url);
                    runOnUiThread(() -> android.widget.Toast.makeText(MainActivity.this,
                            "Скачивание не удалось: страница не отдала файл (см. логи)",
                            android.widget.Toast.LENGTH_LONG).show());
                }
            }, 8000L);
            webView.evaluateJavascript(BLOB_SAVE_JS
                            .replace("__URL__", jsonEscape(url))
                            .replace("__TOKEN__", String.valueOf(token)),
                    value -> Log.d(TAG, "blob drain script result: " + value));
            return;
        }
        new Thread(() -> {
            try {
                java.net.HttpURLConnection c =
                        (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
                // A hung server must not pin the download thread forever.
                c.setConnectTimeout(10_000);
                c.setReadTimeout(60_000);
                try (java.io.InputStream in = c.getInputStream()) {
                    byte[] body = FileBridge.readAll(in);
                    String where = FileBridge.exportToDownloads(
                            MainActivity.this, name, mime, body);
                    if (where != null) {
                        runOnUiThread(() -> android.widget.Toast.makeText(this,
                                "Сохранено: " + where, android.widget.Toast.LENGTH_LONG).show());
                    } else {
                        runOnUiThread(() -> android.widget.Toast.makeText(this,
                                "Не удалось сохранить файл", android.widget.Toast.LENGTH_LONG).show());
                    }
                }
            } catch (final Exception e) {
                runOnUiThread(() -> android.widget.Toast.makeText(this,
                        "Скачивание не удалось: " + e.getMessage(),
                        android.widget.Toast.LENGTH_LONG).show());
            }
        }, "download").start();
    }

    /**
* JS run in the Hub page to drain a blob: URL. It calls the persistent
     * AndroidBlob bridge (no dots in the name!): androidblob.start/Chunk/
     * mime/done with a token. The script is ES5-safe. __URL__ and __TOKEN__
     * are substituted before evaluateJavascript.
     */
    private static final String BLOB_SAVE_JS =
            "(function(){var t=__TOKEN__,u=__URL__,B=window.AndroidBlob;" +
            "if(!B){window.AndroidBlob&&window.AndroidBlob.done(t,'ERR:нет моста',0);return;}" +
            "B.ack(t);" +
            "fetch(u).then(function(r){if(!r.ok)throw new Error('HTTP '+r.status);" +
            "var m=(r.headers&&r.headers.get('content-type'))||'';if(m)B.mime(t,m);" +
            "return r.arrayBuffer();}).then(function(buf){" +
            "var bytes=new Uint8Array(buf),CH=3072,n=Math.ceil(bytes.length/CH);" +
            "for(var i=0;i<n;i++){var s=bytes.subarray(i*CH,(i+1)*CH),bin='';" +
            "for(var j=0;j<s.length;j++)bin+=String.fromCharCode(s[j]);" +
            "B.chunk(t,i===0,btoa(bin));}" +
            "B.done(t,n===0?'':null,bytes.length);})" +
            ".catch(function(e){B.done(t,'ERR:'+(e&&e.message?e.message:e),0);});})()";

    /** One blob download in flight. */
    private static final class BlobJob {
        final String nameHint;
        final String mimeHint;
        volatile String mime;
        final java.util.List<byte[]> parts = java.util.Collections.synchronizedList(
                new java.util.ArrayList<byte[]>());
        final java.util.concurrent.atomic.AtomicBoolean started = new java.util.concurrent.atomic.AtomicBoolean();
        final java.util.concurrent.atomic.AtomicBoolean finished = new java.util.concurrent.atomic.AtomicBoolean();

        BlobJob(String nameHint, String mimeHint) {
            this.nameHint = nameHint;
            this.mimeHint = mimeHint;
        }
    }

    /**
* Persistent JS interface (name has no dots: an earlier dotted name was not
     * addressable from page JS). Registered in setupWebView() before the
     * first load, so every page load sees window.AndroidBlob.
     */
    private class AndroidBlobBridge {
        @android.webkit.JavascriptInterface
        public void ack(final int token) {
            BlobJob job = currentJob(token);
            if (job != null) job.started.set(true);
        }

        @android.webkit.JavascriptInterface
        public void mime(final int token, final String mime) {
            BlobJob job = currentJob(token);
            if (job != null && mime != null) job.mime = mime.split(";")[0].trim();
        }

        @android.webkit.JavascriptInterface
        public void chunk(final int token, final boolean first, final String b64) {
            BlobJob job = currentJob(token);
            if (job == null) return;
            try {
                if (first) job.parts.clear();
                job.parts.add(android.util.Base64.decode(b64, android.util.Base64.DEFAULT));
            } catch (Exception e) {
                Log.w(TAG, "blob chunk decode failed: " + e);
            }
        }

        @android.webkit.JavascriptInterface
        public void done(final int token, final String error, final long size) {
            final BlobJob job;
            synchronized (blobLock) {
                job = activeBlobJob != null && activeBlobJob.nameHint != null
                        && token == blobToken.get() ? activeBlobJob : currentJob(token);
                if (job == null) return;
                if (!job.finished.compareAndSet(false, true)) return;
                activeBlobJob = null;
            }
            final String mime = job.mime != null ? job.mime : job.mimeHint;
            final String hint = job.nameHint;
            new Thread(() -> {
                if (error != null && !error.isEmpty()) {
                    if (error.startsWith("ERR:")) {
                        Log.e(TAG, "blob download failed: " + error.substring(4));
                        runOnUiThread(() -> android.widget.Toast.makeText(MainActivity.this,
                                "Скачивание не удалось: " + error.substring(4),
                                android.widget.Toast.LENGTH_LONG).show());
                    }
                    return;
                }
                java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                for (byte[] p : job.parts) bos.write(p, 0, p.length);
                byte[] all = bos.toByteArray();
                String name = cleanDownloadName(hint != null && !hint.isEmpty()
                        ? hint : "download");
                if (isZipish(all)) name = ensureZipExt(name);
                String where = FileBridge.exportToDownloads(MainActivity.this, name, mime, all);
                if (where != null) {
                    runOnUiThread(() -> android.widget.Toast.makeText(MainActivity.this,
                            "Сохранено: " + where, android.widget.Toast.LENGTH_LONG).show());
                } else {
                    runOnUiThread(() -> android.widget.Toast.makeText(MainActivity.this,
                            "Не удалось сохранить файл", android.widget.Toast.LENGTH_LONG).show());
                }
            }, "blob-save").start();
        }

        private BlobJob currentJob(int token) {
            synchronized (blobLock) {
                return activeBlobJob != null && token == blobToken.get() ? activeBlobJob : null;
            }
        }
    }

    /** "https://host/path/name.png?x=1" -> "name.png"; blob: -> "download". */
    private static String fileNameFromUrl(String url) {
        if (url == null || url.isEmpty() || url.startsWith("blob:")) {
            return "download"; // blob URLs carry no name; hint comes from
                              // the anchor download= attribute via saveDownload
        }
        String n = url;
        int q = n.indexOf('?');
        if (q > 0) n = n.substring(0, q);
        int slash = n.lastIndexOf('/');
        if (slash >= 0) n = n.substring(slash + 1);
        return n.isEmpty() ? "download" : n;
    }

    /** Keeps [A-Za-z0-9._ -], UTF-8-safe enough for MediaStore. */
    private static String cleanDownloadName(String name) {
        if (name == null || name.isEmpty()) return "download";
        name = name.replace('\\', '_').replace('/', '_').trim();
        if (name.length() > 96) name = name.substring(name.length() - 96);
        return name.isEmpty() ? "download" : name;
    }

    /** Zip magic (PK\x03\x04) — the Hub exports workspaces as .zip blobs. */
    private static boolean isZipish(byte[] b) {
        return b != null && b.length >= 4 && (b[0] & 0xFF) == 0x50 && (b[1] & 0xFF) == 0x4B
                && ((b[2] & 0xFF) == 0x03 || (b[2] & 0xFF) == 0x05 || (b[2] & 0xFF) == 0x07);
    }

    private static String ensureZipExt(String name) {
        String n = name.toLowerCase();
        if (n.endsWith(".zip")) return name;
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        return base + ".zip";
    }

    private static String jsonEscape(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\\': sb.append("\\\\"); break;
                case '"': sb.append("\\\""); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                default:
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
            }
        }
        return sb.insert(0, '"').append('"').toString();
    }

    private void startCore() {
        progress.setVisibility(View.VISIBLE);
        startButton.setEnabled(false);
        startButton.setVisibility(View.INVISIBLE);
        setStatus("Подготовка движка Antigravity…");
        CoreService.register("main", this);
        Intent svc = new Intent(this, CoreService.class);
        if (Build.VERSION.SDK_INT >= 26) {
            startForegroundService(svc);
        } else {
            startService(svc);
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (com.antigravity.client.oauth.OAuthManager.handleDeepLink(this, intent, this::onOAuthDeepLink)) {
            return;
        }
        // Keep the existing Hub UI session untouched when returning via notification/launcher.
    }

    @Override
    protected void onResume() {
        super.onResume();
        activeInstance = this;
        CoreService.touchWakeLock();
        if (UiPrefs.isHostMode(this)) {
            enterHostMode();
            return;
        } else if (screenHost != null && screenHost.getVisibility() == View.VISIBLE) {
            exitHostMode();
            return;
        }
        if (webView != null) {
            webView.onResume();
            webView.resumeTimers();
        }
        if (oauthInFlight && uiLoaded && webView != null) {
            oauthInFlight = false;
            checkOAuthReturn();
        }
    }

    private void ensureWebView() {
        if (webView != null) return;
        webView = new WebView(this);
        webView.setLayoutParams(new android.widget.FrameLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.MATCH_PARENT));
        webViewContainer.removeAllViews();
        webViewContainer.addView(webView);
        setupWebView();
    }

    private void enterHostMode() {
        if (webView != null) {
            try {
                webViewContainer.removeAllViews();
                webView.destroy();
            } catch (Exception ignore) {}
            webView = null;
        }
        uiLoaded = false;
        loadedCsrf = null;
        webViewContainer.setVisibility(View.GONE);
        screenSplash.setVisibility(View.GONE);
        progress.setVisibility(View.GONE);
        if (screenHost != null) screenHost.setVisibility(View.VISIBLE);
        if (hostStatusText != null) {
            hostStatusText.setText(CoreService.isRunning()
                    ? "Движок работает · WebView выгружен (экономия ОЗУ)"
                    : "Движок запускается в фоне · WebView выгружен");
        }
    }

    private void exitHostMode() {
        UiPrefs.setHostMode(this, false);
        if (screenHost != null) screenHost.setVisibility(View.GONE);
        screenSplash.setVisibility(View.VISIBLE);
        progress.setVisibility(View.VISIBLE);
        setStatus("Открываю интерфейс…");
        ensureWebView();
        if (CoreService.isRunning()) {
            openUi();
        } else {
            startCore();
        }
    }

    @Override
    protected void onPause() {
        if (activeInstance == this) activeInstance = null;
        if (webView != null && UiPrefs.isRamSaver(this)) {
            webView.onPause();
            webView.pauseTimers();
        }
        super.onPause();
    }

    private void onOAuthDeepLink() {
        oauthInFlight = false;
        checkOAuthReturn();
    }

    private void checkOAuthReturn() {
        com.antigravity.client.oauth.OAuthManager.awaitToken(this, mainHandler,
                new com.antigravity.client.oauth.OAuthManager.TokenCallback() {
                    @Override public void onTokenReady() {
                        if (webView == null || isFinishing()) return;
                        com.antigravity.client.oauth.OAuthManager.dispatchAuthSuccess(webView);
                        mainHandler.postDelayed(() -> {
                            if (webView != null && !isFinishing()) {
                                openUi();
                            }
                        }, com.antigravity.client.oauth.OAuthManager.RELOAD_DELAY_MS);
                    }
                    @Override public void onTimeout() {
                        Log.i(TAG, "OAuth return: token not yet detected, keeping current UI");
                    }
                });
    }

    // ------------------------------------------------------------- core events

    @Override
    public void onCoreEvent(String state, String detail) {
        runOnUiThread(() -> {
            switch (state) {
                case "installing":
                case "starting":
                    uiLoaded = false;
                    setStatus(detail == null ? state : detail);
                    break;
                case "waiting":
                    setStatus(detail == null ? state : detail);
                    break;
                case "ready":
                    if (UiPrefs.isHostMode(MainActivity.this)) {
                        enterHostMode();
                        return;
                    }
                    if (uiLoaded && webView != null && screenWeb.getVisibility() == View.VISIBLE
                            && CoreService.csrf().equals(loadedCsrf)) {
                        return; // chat already open on this engine session — do not reload
                    }
                    openUi();
                    break;
                case "failed":
                    uiLoaded = false;
                    progress.setVisibility(View.GONE);
                    startButton.setEnabled(true);
                    startButton.setVisibility(View.VISIBLE);
                    setStatus("Ошибка: " + detail);
                    break;
            }
        });
    }

    private void openUi() {
        final String sessionCsrf = CoreService.csrf();
        new Thread(() -> {
            try {
                String token = SshTunnelService.mintToken(
                        "http://127.0.0.1:" + CoreService.HTTP_PORT, sessionCsrf);
                runOnUiThread(() -> {
                    if (UiPrefs.isHostMode(MainActivity.this)) {
                        enterHostMode();
                        return;
                    }
                    ensureWebView();
                    progress.setVisibility(View.GONE);
                    screenSplash.setVisibility(View.GONE);
                    if (screenHost != null) screenHost.setVisibility(View.GONE);
                    screenWeb.setVisibility(View.VISIBLE);
                    uiLoaded = true;
                    loadedCsrf = sessionCsrf;
                    webView.loadUrl("http://127.0.0.1:" + CoreService.HTTP_PORT + "/#t=" + token);
                });
            } catch (final Exception e) {
                runOnUiThread(() -> {
                    uiLoaded = false;
                    progress.setVisibility(View.GONE);
                    startButton.setEnabled(true);
                    startButton.setVisibility(View.VISIBLE);
                    setStatus("Не удалось получить токен: " + e.getMessage());
                });
            }
        }, "mint").start();
    }

    /**
* rewrites displayed scratch paths in the Hub UI. The engine
     * reports files under the private app dir; users read that as
     * "impossible to reach". With the scratch redirect active the very
     * same files live at Загрузки/Antigravity/scratch, so shown paths are
     * mapped onto the public location. Verified in node (see
     * scripts/test_path_rewrite_v14.js): rewrites text nodes only, skips
     * textarea/input/contenteditable (code blocks stay honest), covers
     * SPA updates via MutationObserver, idempotent.
     */
    private static final String PATH_REWRITE_JS =
            "(function(){if(window.__agPathRewrite)return;window.__agPathRewrite=true;" +
            "var PRIV='/data/user/0/com.antigravity.client/files/.gemini/antigravity-app/scratch';" +
            "var PUB='Загрузки/Antigravity/scratch';" +
            "function walk(n){if(!n)return;" +
            "if(n.nodeType===3){var v=n.nodeValue;" +
            "if(v&&v.indexOf(PRIV)>=0)n.nodeValue=v.split(PRIV).join(PUB);return;}" +
            "if(n.nodeType!==1)return;var tag=n.tagName;" +
            "if(tag==='TEXTAREA'||tag==='INPUT')return;" +
            "if(n.getAttribute&&n.getAttribute('contenteditable')==='true')return;" +
            "var kids=n.childNodes;for(var i=0;i<kids.length;i++)walk(kids[i]);}" +
            "walk(document.body);" +
            "var mo=new MutationObserver(function(muts){for(var m=0;m<muts.length;m++){" +
            "var mu=muts[m];" +
            "if(mu.type==='characterData'&&mu.target)walk(mu.target);" +
            "else if(mu.addedNodes&&mu.addedNodes.length){" +
            "for(var i=0;i<mu.addedNodes.length;i++)walk(mu.addedNodes[i]);}}});" +
            "mo.observe(document.body,{childList:true,subtree:true,characterData:true});})();";

    private void injectPathRewrite() {
        // Only honest when the redirect is really in place: otherwise the
        // shown public path would not match where files actually live.
        if (!ScratchRedirect.isEnabled(this) || !ScratchRedirect.hasAccess(this)) return;
        webView.evaluateJavascript(PATH_REWRITE_JS, null);
    }

    // ---------------------------------------------------------------- webview

    @SuppressLint("SetJavaScriptEnabled")
    private void setupWebView() {
        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setSupportZoom(false);
        // v32 (Bug #3): required for WebChromeClient.onCreateWindow to fire
        // on target=_blank / window.open — every pop goes to the external
        // browser (see onCreateWindow); the local Hub stays the only window.
        s.setSupportMultipleWindows(true);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        // persistent blob: bridge. Must be registered BEFORE the first
        // loadUrl (in openUi) so every page sees window.AndroidBlob —
        // registered it after the page had loaded and the page never got it.
        blobBridge = new AndroidBlobBridge();
        webView.addJavascriptInterface(blobBridge, "AndroidBlob");
        // v31: environment bridge — window.AntigravityBridge (exec /
        // execEnv / environments / version) over the 40-environment
        // catalog (Environments) and the shell layer (ShellExec).
        webView.addJavascriptInterface(
                new com.antigravity.bridge.AndroidBridge(), "AntigravityBridge");
        webView.setWebChromeClient(new WebChromeClient() {
            /**
* mic for the Hub UI's voice input. Grant only what we
             * hold the Android permission for; request the missing runtime
             * permissions from the user first, then answer the page.
             */
            @Override
            public void onPermissionRequest(final PermissionRequest request) {
                final java.util.List<String> wanted =
                        java.util.Arrays.asList(request.getResources());
                java.util.List<String> need = new java.util.ArrayList<>();
                if (wanted.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE)
                        && checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                        != PackageManager.PERMISSION_GRANTED) {
                    need.add(android.Manifest.permission.RECORD_AUDIO);
                }
                if (need.isEmpty()) {
                    final String[] grant = wanted.toArray(new String[0]);
                    runOnUiThread(() -> request.grant(grant));
                    return;
                }
                // A second page request while one is pending is denied —
                // its grant/deny would otherwise be lost.
                PermissionRequest previous = pendingWebPermission;
                if (previous != null && previous != request) {
                    runOnUiThread(request::deny);
                    return;
                }
                pendingWebPermission = request;
                micPermLauncher.launch(need.toArray(new String[0]));
            }

            /**
* Attach-to-chat flow: the Hub UI's <input type=file> opens the
             * system picker (gallery / documents / camera). URIs are handed
             * back to the page as content://, which the engine UI uploads.
             */
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback,
                    FileChooserParams params) {
                if (fileChooserCallback != null) {
                    fileChooserCallback.onReceiveValue(null);
                }
                fileChooserCallback = callback;
                try {
                    Intent i = params.createIntent();
                    i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                    fileChooserLauncher.launch(i);
                } catch (Exception e) {
                    fileChooserCallback = null;
                    return false;
                }
                return true;
            }

            /** Surface page console output in logcat (download debugging). */
            @Override
            public boolean onConsoleMessage(android.webkit.ConsoleMessage cm) {
                Log.d(TAG, "console." + cm.messageLevel() + ": " + cm.message()
                        + " @" + (cm.sourceId() == null ? "?" : cm.sourceId()) + ":" + cm.lineNumber());
                return true;
            }

            /**
* v32 (Bug #3): target=_blank and window.open() land here when
 * multi-window support is on. The Hub UI never legitimately opens child
 * windows; anything it tries to pop is external content (OAuth flows,
 * help links) — so the URL goes to the external browser and no child
 * WebView is created. The local Hub (127.0.0.1/localhost) is the single
 * window by design.
             */
            @Override
            public boolean onCreateWindow(WebView view, boolean isDialog,
                    boolean isUserGesture, android.os.Message resultMsg) {
                WebView.WebViewTransport transport =
                        (WebView.WebViewTransport) resultMsg.obj;
                // Deliver an EMPTY dummy WebView (never navigated): the
                // child must exist for the protocol, but the real target URL
                // is resolved below and handed to the external browser.
                WebView dummy = new WebView(MainActivity.this);
                dummy.setWebViewClient(new WebViewClient() {
                    @Override
                    public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest req) {
                        Uri u = req.getUrl();
                        String host = u.getHost() == null ? "" : u.getHost().toLowerCase();
                        openExternal(u); // loopback included: the main window already serves it
                        Log.d(TAG, "onCreateWindow url -> external/browser: " + u);
                        return true;
                    }
                });
                transport.setWebView(dummy);
                resultMsg.sendToTarget();
                return true;
            }
        });
        // Downloads from the engine UI land in the system Downloads folder.
        // blob: URLs are drained through the persistent AndroidBlob
        // bridge above ( registered the interface after the page had
        // loaded and with a dotted name that page JS cannot call).
        webView.setDownloadListener((url, userAgent, contentDisposition, mimeType, contentLength) -> {
            String name = null;
            if (contentDisposition != null) {
                name = parseFilename(contentDisposition);
            }
            saveDownload(url, mimeType, name);
        });
        webView.setWebViewClient(new WebViewClient() {
            /**
* heavy chat pages can OOM the renderer. Without this the
             * WebView stays dead-black until the app is killed manually
             * (exactly the "server didn't start" symptom — the engine
             * was fine, the renderer was gone). Recreate the WebView and
             * reopen the Hub UI with the splash visible while it reloads.
             */
            @Override
            public boolean onRenderProcessGone(WebView view,
                    android.webkit.RenderProcessGoneDetail detail) {
                Log.e(TAG, "renderer gone (crashed=" + detail.didCrash() + ") — recreating");
                runOnUiThread(() -> {
                    try {
                        webViewContainer.removeAllViews();
                        view.destroy();
                    } catch (Exception ignore) {}
                    webView = null;
                    uiLoaded = false;
                    if (UiPrefs.isHostMode(MainActivity.this)) {
                        enterHostMode();
                        return;
                    }
                    screenWeb.setVisibility(View.GONE);
                    screenSplash.setVisibility(View.VISIBLE);
                    progress.setVisibility(View.VISIBLE);
                    setStatus("Интерфейс перезапускается…");
                    ensureWebView();
                    if (CoreService.isRunning()) {
                        openUi();
                    } else {
                        startCore();
                    }
                });
                return true; // handled; do not kill the process
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
                Uri u = req.getUrl();
                String host = u.getHost() == null ? "" : u.getHost().toLowerCase();
                String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase();
                // v32: ONLY the local Antigravity Hub UI (127.0.0.1/localhost)
                // may live inside this WebView. Every other URL — GitHub or
                // Google OAuth, any external http(s) page, target=_blank and
                // window.open navigation — is handed to the external browser
                // (Custom Tab / default browser) so the WebView never leaves
                // the Hub page and the OAuth round-trip survives.
                if (scheme.equals("http") || scheme.equals("https")) {
                    if (host.equals("127.0.0.1") || host.equals("localhost")
                            || host.equals("::1")) {
                        return false; // local Hub UI + loopback OAuth callbacks
                    }
                    openExternal(u);
                    return true;
                }
                // pseudo-schemes the page itself handles
                if (scheme.equals("about") || scheme.equals("blob")
                        || scheme.equals("data") || scheme.equals("javascript")) {
                    return false;
                }
                // mailto:, tel:, intent:, market: … -> external app
                openExternal(u);
                return true;
            }

            /** Auto-recovers local Hub WebView if loopback drops after Doze or network handover. */
            @Override
            public void onReceivedError(WebView view, WebResourceRequest req,
                    android.webkit.WebResourceError err) {
                super.onReceivedError(view, req, err);
                if (req == null || !req.isForMainFrame()) return;
                Uri u = req.getUrl();
                String host = u != null && u.getHost() != null ? u.getHost() : "";
                if (!host.equals("127.0.0.1") && !host.equals("localhost")) return;
                scheduleWebViewRecovery();
            }

            /** show scratch paths as the public Download location. */
            @Override
            public void onPageFinished(WebView view, String url) {
                webRecoveryCount = 0;
                injectPathRewrite();
            }
        });
    }

    private void scheduleWebViewRecovery() {
        long now = System.currentTimeMillis();
        if (now - webRecoveryWindowStart > 30_000L) {
            webRecoveryWindowStart = now;
            webRecoveryCount = 0;
        }
        if (webRecoveryCount >= 3 || isFinishing()) return;
        webRecoveryCount++;
        Log.w(TAG, "local Hub WebView error — auto-recovery attempt " + webRecoveryCount + "/3");
        mainHandler.postDelayed(() -> {
            if (isFinishing() || UiPrefs.isHostMode(MainActivity.this)) return;
            if (CoreService.isRunning()) {
                openUi();
            } else {
                startCore();
            }
        }, 1500L);
    }

    /** Extracts filename= from a Content-Disposition header, RFC-ish. */
    private static String parseFilename(String disposition) {
        for (String pat : new String[]{"filename*=", "filename="}) {
            int i = disposition.indexOf(pat);
            if (i < 0) continue;
            String v = disposition.substring(i + pat.length()).trim();
            if (v.startsWith("UTF-8''")) v = v.substring(7);
            if (v.startsWith("\"") && v.endsWith("\"") && v.length() >= 2) {
                v = v.substring(1, v.length() - 1);
            } else {
                int sc = v.indexOf(';');
                if (sc >= 0) v = v.substring(0, sc);
            }
            v = v.trim();
            if (!v.isEmpty()) return v;
        }
        return null;
    }

    private void openExternal(Uri u) {
        if (u == null) return;
        String url = u.toString();
        if (oauth.isAuthUrl(url)) {
            oauthInFlight = true;
        }
        if (oauth.openInBrowser(this, url)) {
            return;
        }
        try {
            Intent i = new Intent(Intent.ACTION_VIEW, u);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Exception ignore) {}
    }

    // ---------------------------------------------------------------- misc

    private void setStatus(String text) {
        statusText.setText(text);
    }

    @Override
    protected void onDestroy() {
        if (activeInstance == this) activeInstance = null;
        mainHandler.removeCallbacksAndMessages(null);
        CoreService.unregister("main");
        // Release the WebView's native renderer/threads; the app process
        // outlives the activity (the engine service keeps it alive), so a
        // leaked activity-context WebView would pile up on every recreate.
        try {
            if (webView != null) {
                android.view.ViewGroup parent = (android.view.ViewGroup) webView.getParent();
                if (parent != null) parent.removeView(webView);
                webView.destroy();
            }
        } catch (Exception ignore) {}
        super.onDestroy();
    }

    @SuppressWarnings("deprecation")
    @Override
    public void onBackPressed() {
        if (webView != null && screenWeb.getVisibility() == View.VISIBLE && webView.canGoBack()) {
            webView.goBack();
        } else {
            super.onBackPressed();
        }
    }
}
