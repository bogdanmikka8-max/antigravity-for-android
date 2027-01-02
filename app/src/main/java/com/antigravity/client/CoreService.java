package com.antigravity.client;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import android.system.Os;
import android.system.ErrnoException;

/**
* Fully standalone mode: unpacks the bundled glibc runtime + Google's
 * language_server from assets/ and runs it directly in the app's filesDir.
 * No Termux, no root, no PC. The server serves the Hub UI on a fixed HTTP
 * port; WebView opens it with a bootstrap token from POST /auth/mint.
 *
* targetSdk must stay <= 28 so Android allows exec() from filesDir.
 */
public class CoreService extends Service {

    private static final String TAG = "CoreService";
    static final int HTTP_PORT = 45157;
    /** local CONNECT relay port (shared with MainActivity's WebView PAC). */
    static final int RELAY_UI_PORT = 45160;
    static final String RUNTIME_DIR = "runtime";
    static final String ACTION_RESTART = "com.antigravity.client.ACTION_RESTART";
    static final String ACTION_ROTATE_TUNNEL = "com.antigravity.client.ACTION_ROTATE_TUNNEL";

    /** LS flags mirroring the desktop standalone launch (proven in sandbox). */
    private static final String[] LS_ARGS = {
            "--standalone",
            "--override_ide_name", "antigravity",
            "--subclient_type", "hub",
            "--override_ide_version", "2.43.1",
            "--override_user_agent_name", "antigravity",
            "--https_server_port", "0",
            "--http_server_port", String.valueOf(HTTP_PORT),
            "--app_data_dir", "antigravity-app",
            "--api_server_url", "https://generativelanguage.googleapis.com",
            "--cloud_code_endpoint", "https://daily-cloudcode-pa.googleapis.com",
            "--enable_sidecars",
            "--persistent_mode",
    };

    public interface Listener { void onCoreEvent(String state, String detail); }

    private static final Map<String, Listener> listeners = new HashMap<>();
    private static volatile CoreService instance;
    private static volatile String csrfToken = UUID.randomUUID().toString();
    private static volatile Process coreProcess;
    private static final AtomicBoolean started = new AtomicBoolean(false);
    // dev bridge (Android-API socket) + webdesk (browser terminal)
    private DevBridge devBridge;
    private Process webdeskProc;
    /** per-boot random token; static so the notification and DevBridge
     * read the same value across service restarts. */
    private static volatile String webdeskToken;
    private static volatile String lastError;
    private volatile UnlockProxy unlockProxy;
    /** local CONNECT relay (Direct-First + optional AutoTunnel / user proxy). */
    private volatile ConnectRelay relay;
    /** Background zero-config geo-bypass daemon (ag-autotunnel). */
    private volatile Process autoTunnelProc;
    /** Multi-channel OAuth/external URL launcher watcher. */
    private volatile OpenUrlWatcher openUrlWatcher;
    private volatile com.antigravity.client.net.NetworkMonitor networkMonitor;

    // ------------------------------------------------------------- lifecycle

    @Override
    public IBinder onBind(Intent intent) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        instance = this;
        startForeground(1, buildNotification());
        // supervisor journal attached first — everything below reports.
        Supervisor.attach(this);
        // Keep the CPU awake while the (long-lived) engine connections run:
        // mid-read TCP aborts (ECONNABORTED) are typical when Doze freezes
        // the app between a request and its response.
        acquireWakeLock();
        acquireWifiLock();
        registerNetworkWatch();
        if (intent != null && ACTION_RESTART.equals(intent.getAction()) && started.get()) {
            new Thread(this::restartEngineNow, "core-manual-restart").start();
            return START_STICKY;
        }
        if (intent != null && ACTION_ROTATE_TUNNEL.equals(intent.getAction())) {
            new Thread(() -> {
                AutoTunnelClient.rotateNode(true);
                try {
                    NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
                    if (nm != null) nm.notify(1, buildNotification());
                } catch (Exception ignore) {}
            }, "notif-rotate-tunnel").start();
            return START_STICKY;
        }
        Supervisor.setState("engine", "starting", "service start");
        if (started.compareAndSet(false, true)) {
            new Thread(this::runCore, "core-run").start();
            // Engine watchdog: watches the core process, restarts it with
            // exponential backoff when it dies, and journals every incident.
            new Thread(this::superviseCore, "supervisor").start();
        } else {
            // Service already running (activity reopened). The port probe
            // must NOT run on the main thread (NetworkOnMainThread) —
            // answer off-thread and re-emit whatever fits.
            new Thread(() -> {
                if (isPortUp()) {
                    emit("ready", "http://127.0.0.1:" + HTTP_PORT);
                } else {
                    emit("waiting", "Движок уже запускается…");
                }
            }, "port-probe").start();
        }
        return START_STICKY;
    }

    /** Soft engine restart triggered from SettingsActivity or the notification action. */
    private void restartEngineNow() {
        try {
            Supervisor.setState("engine", "starting", "manual restart");
            emit("starting", "Перезапуск language_server…");
            if (coreProcess != null) {
                coreProcess.destroy();
                coreProcess = null;
            }
            killOrphans();
            RegionPatch.sync(this);
            launchCore();
            if (waitForPort(60_000)) {
                Supervisor.setState("engine", "running", "manual restart ok");
                emit("ready", "http://127.0.0.1:" + HTTP_PORT);
                bootstrapBaseCliToolsAsync();
                try {
                    String url = webdeskStart();
                    if (url != null) startForeground(1, buildNotification());
                } catch (Exception ignore) {}
            } else {
                Supervisor.setState("engine", "failed", "manual restart timed out");
                emit("failed", "Сервер не поднялся после перезапуска");
            }
        } catch (Exception e) {
            Supervisor.setState("engine", "failed", "manual restart error: " + e);
            emit("failed", "Ошибка перезапуска: " + e.getMessage());
        }
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        // v36: keep the engine alive when the user swipes the app away from Recents
        // so background coding tasks finish uninterrupted.
        Supervisor.event("info", "engine", "UI swiped away — continuing in background");
        ChatPersistence.backupAsync(this);
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        ChatPersistence.stopPeriodicBackup();
        ChatPersistence.backupNow(this);
        unregisterNetworkWatch();
        releaseWakeLock();
        releaseWifiLock();
        Supervisor.setState("engine", "stopped", "service destroyed");
        Supervisor.event("info", "engine", "CoreService.onDestroy");
        if (coreProcess != null) {
            coreProcess.destroy();
            coreProcess = null;
        }
        if (unlockProxy != null) {
            unlockProxy.stop();
            unlockProxy = null;
        }
        if (relay != null) {
            relay.stop();
            relay = null;
        }
        autoTunnelStop();
        if (openUrlWatcher != null) {
            openUrlWatcher.stop();
            openUrlWatcher = null;
        }
        if (devBridge != null) {
            devBridge.stop();
            devBridge = null;
        }
        webdeskStop();
        started.set(false);
        if (instance == this) instance = null;
        super.onDestroy();
    }

    // ------------------------------------------------------------ public API

    static void register(String key, Listener l) { listeners.put(key, l); }
    static void unregister(String key) { listeners.remove(key); }
    static String csrf() { return csrfToken; }
    static String error() { return lastError; }
    static boolean isRunning() { return coreProcess != null && coreProcess.isAlive(); }

    String openExternalUrl(String url) {
        OpenUrlWatcher watcher = openUrlWatcher;
        if (watcher == null) return "ERR watcher inactive";
        return watcher.dispatchIfValid(url) ? "OK" : "ERR invalid url";
    }

    static String currentWebdeskUrl() {
        CoreService s = instance;
        return s != null ? s.webdeskUrl() : null;
    }

    static String currentLocalWebdeskUrl() {
        CoreService s = instance;
        if (s == null || s.webdeskUrl() == null || webdeskToken == null) return null;
        return "http://127.0.0.1:8022/?token=" + webdeskToken;
    }

    static void requestRestart(Context ctx) {
        Intent svc = new Intent(ctx, CoreService.class);
        svc.setAction(ACTION_RESTART);
        if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(svc);
        else ctx.startService(svc);
    }

    /** Fires listener callbacks on the main thread. */
    private static void emit(String state, String detail) {
        Log.i(TAG, state + (detail == null ? "" : ": " + detail));
        Handler h = new Handler(Looper.getMainLooper());
        for (Listener l : new ArrayList<>(listeners.values())) {
            h.post(() -> {
                try { l.onCoreEvent(state, detail); } catch (Exception ignore) {}
            });
        }
    }

    // ----------------------------------------------------------- core launch

    private void runCore() {
        try {
            cleanupLegacyFiles();
            emit("installing", "Распаковка движка (первый запуск ~1-2 мин)…");
            installRuntime();
            verifyAndHealRuntime();

            // redirect the agent scratch dir into the public Download
            // folder (symlink) BEFORE the engine starts, so workspace files
            // (simple-game etc.) are reachable from any file manager.
            // Never fatal: on failure the engine keeps its private dir.
            try {
                String r = ScratchRedirect.apply(this);
                Log.i(TAG, "scratch redirect: " + r);
            } catch (Exception e) {
                Log.w(TAG, "scratch redirect failed: " + e);
            }

            // v48: restore saved chats from public storage if this is a fresh install,
            // and start periodic backup so chats survive app uninstall/reinstall.
            try {
                String cr = ChatPersistence.restoreIfNeeded(this);
                Log.i(TAG, "chat restore: " + cr);
                ChatPersistence.startPeriodicBackup(this);
            } catch (Exception e) {
                Log.w(TAG, "chat persistence init failed: " + e);
            }

            // Client-side eligibility patch (region gate) on the unpacked
            // binary, before the engine ever runs. Toggleable from the UI.
            RegionPatch.sync(this);

            // Local loadCodeAssist interceptor: the engine's cloud-code
            // endpoint points here and geo-ineligible tiers are stripped
            // from responses (region unlock layer 2). Toggleable from UI.
            if (UnlockProxySettings.isEnabled(this)) {
                unlockProxy = new UnlockProxy(this);
                if (!unlockProxy.start()) {
                    unlockProxy = null;
                    Log.w(TAG, "unlock proxy failed to start — engine goes direct");
                }
            }

            // local CONNECT relay — the no-VPN layer. ALWAYS on, zero
            // configuration: the engine gets HTTP_PROXY/HTTPS_PROXY pointed
            // here, and the relay either dials out directly (bypass) or
            // through the user's proxy when one is set in settings. This
            // gives us one controllable funnel for all engine traffic
            // (retry on DPI aborts, single proxy path for http AND socks5).
            if (AutoTunnelSettings.isEnabled(this)) {
                autoTunnelStart();
            }

            if (relay == null) {
                ConnectRelay r = new ConnectRelay(this);
                if (r.start()) {
                    relay = r;
                } else {
                    Log.w(TAG, "connect relay failed to start — engine egress direct");
                }
            }

            if (openUrlWatcher == null) {
                OpenUrlWatcher watcher = new OpenUrlWatcher(this);
                watcher.start();
                openUrlWatcher = watcher;
            }

            // dev bridge — Android APIs for the shell (`dev` CLI)
            if (devBridge == null) {
                DevBridge db = new DevBridge(this);
                if (db.start()) {
                    devBridge = db;
                } else {
                    Log.w(TAG, "dev bridge failed to start");
                }
            }

            // v32 (Bug #4): if an engine process from a previous service
            // incarnation is still alive AND answering on the port, ADOPT
            // it. The old flow killed and relaunched a perfectly healthy
            // engine on every service recreate, which wiped in-memory
            // sessions, subagents and OAuth tokens — the exact "server
            // restart after switching apps" symptom. Only a silent port
            // justifies a real relaunch (the supervisor handles that).
            if (isPortUp()) {
                Supervisor.setState("engine", "running", "adopted surviving engine process");
                Supervisor.event("info", "engine",
                        "engine alive on port " + HTTP_PORT + " — adopted, no restart");
                emit("ready", "http://127.0.0.1:" + HTTP_PORT);
                bootstrapBaseCliToolsAsync();
                try {
                    String url = webdeskStart();
                    if (url != null) startForeground(1, buildNotification());
                } catch (Exception ignore) {}
                return;
            }

            emit("starting", "Запуск language_server…");
            killOrphans();
            launchCore();
            emit("waiting", "Ожидание сервера на порту " + HTTP_PORT + "…");

            if (!waitForPort(60_000)) {
                lastError = "Сервер не поднялся за 60 секунд";
                emit("failed", lastError);
                stopSelf();
                return;
            }
            Supervisor.setState("engine", "running", "port " + HTTP_PORT + " up");
            emit("ready", "http://127.0.0.1:" + HTTP_PORT);
            bootstrapBaseCliToolsAsync();

            // webdesk — the phone becomes a workspace reachable
            // from any browser on the LAN. Tokened URL goes into the
            // persistent notification; start AFTER the engine is up.
            try {
                String url = webdeskStart();
                Log.i(TAG, "webdesk: " + url);
            } catch (Exception e) {
                Log.w(TAG, "webdesk start failed: " + e);
            }
            try {
                startForeground(1, buildNotification());
            } catch (Exception ignore) {}
        } catch (Exception e) {
            lastError = e.getMessage() == null ? e.toString() : e.getMessage();
            emit("failed", lastError);
            stopSelf();
        }
    }

    /**
* — the supervisor loop of.
     *
* Watches the engine process after it goes "running": a dead process
     * or a port that stops answering while the process pretends to be
     * alive (hang) both count as incidents. Restart policy comes from
     * Supervisor.restartDelayMs (exponential backoff, capped at 30 s,
     * reset after a 2-minute healthy streak). Recovery re-runs the same
     * launchCore path as the first boot — runtime is already unpacked,
     * so a restart costs seconds, not minutes.
     *
* Bounded: max 5 attempts per streak; after that the loop stops
     * trying (the user needs the notification, not a battery drain) —
     * the engine stays "failed" in dev diag until the user or BootReceiver
     * re-arms it by reopening the app.
     */
    private volatile int consecutivePortFails = 0;

    private void superviseCore() {
        // v36: generous grace window + consecutive-failure threshold (5x4s)
        // prevents false "hang" restarts during heavy LLM streaming or
        // Wi-Fi <-> 4G handovers.
        final long graceMs = 30_000;
        long lastUp = System.currentTimeMillis();
        while (started.get()) {
            long pollMs = (MainActivity.isForeground() || agentBusy) ? 4_000L : 12_000L;
            try { Thread.sleep(pollMs); } catch (InterruptedException e) { return; }
            Process p = coreProcess;
            if (p == null) {
                if (isPortUp()) {
                    consecutivePortFails = 0;
                    if (!"running".equals(Supervisor.comp("engine").state)) {
                        Supervisor.setState("engine", "running", "adopted engine (no local pid)");
                    }
                    continue;
                }
                if (!"starting".equals(Supervisor.comp("engine").state)) {
                    Supervisor.setState("engine", "starting", "waiting for first launch");
                }
                lastUp = System.currentTimeMillis();
                continue;
            }
            boolean portUp = isPortUp();
            if (p.isAlive() && portUp) {
                consecutivePortFails = 0;
                lastUp = System.currentTimeMillis();
                if (!"running".equals(Supervisor.comp("engine").state)) {
                    Supervisor.setState("engine", "running", "recovered (port answering)");
                }
                continue;
            }
            String state = Supervisor.comp("engine").state;
            if (p.isAlive() && "starting".equals(state)) {
                continue;
            }
            if (p.isAlive()) {
                consecutivePortFails++;
                if (consecutivePortFails < 5) {
                    continue; // wait for 5 consecutive port misses (~20-35s) before declaring a hang
                }
            }
            if (System.currentTimeMillis() - lastUp < graceMs) continue;
            consecutivePortFails = 0;

            String reason = !p.isAlive()
                    ? "process exited (rc=" + safeExit(p) + ")"
                    : "alive but port " + HTTP_PORT + " not answering (hang)";
            Supervisor.setState("engine", "failed", reason);
            Supervisor.noteRestart("engine", reason);
            int attempt = Supervisor.comp("engine").attempts;
            if (attempt > 5) {
                Supervisor.event("error", "engine",
                        "giving up after " + attempt + " attempts — reopen the app");
                lastError = "Движок упал: " + reason;
                emit("failed", lastError + " (перезапуск прекращён)");
                stopSelf();
                return;
            }
            long delay = Supervisor.restartDelayMs(attempt);
            Supervisor.event("warn", "engine",
                    "restart in " + delay + " ms (" + reason + ")");
            if (delay > 0) {
                try { Thread.sleep(Math.min(delay, 30_000)); }
                catch (InterruptedException e) { return; }
            }
            if (!started.get() || coreProcess == null) return; // user raced us
            try {
                Supervisor.setState("engine", "starting", "supervisor restart");
                killOrphans();
                launchCore();
                if (waitForPort(60_000)) {
                    Supervisor.setState("engine", "running", "restarted by supervisor");
                    Supervisor.event("recovered", "engine", "port up after restart");
                    emit("ready", "http://127.0.0.1:" + HTTP_PORT);
                    try {
                        String url = webdeskStart();
                        if (url != null) startForeground(1, buildNotification());
                    } catch (Exception ignore) {}
                    lastUp = System.currentTimeMillis();
                } else {
                    Supervisor.setState("engine", "failed", "restart did not come up");
                }
            } catch (Exception e) {
                Supervisor.setState("engine", "failed", "restart error: " + e);
            }
        }
    }

    private static String safeExit(Process p) {
        try { return String.valueOf(p.exitValue()); }
        catch (IllegalThreadStateException e) { return "?"; }
        catch (Exception e) { return "n/a"; }
    }

    private void installRuntime() throws IOException {
        File runtimeDir = new File(getFilesDir(), RUNTIME_DIR);
        File marker = new File(runtimeDir, ".installed");
        File engineMarker = new File(runtimeDir, ".engine_version");
        File binDir = new File(runtimeDir, "bin");
        File libDir = new File(runtimeDir, "lib");
        File coreFile = new File(binDir, "liblanguage_server.so");

        // v40: split engine version vs tools version so APK updates that only
        // change our lightweight tools (pkg/webdesk/curl/agutil) finish in ~1-2s
        // instead of re-decompressing the 246 MB engine.gzip every time.
        String wantEngine = "2.43.1-patchelf2";
        String want = "2.43.1-v2.5";

        String curInstalled = readString(marker);
        boolean hasCore = coreFile.isFile() && coreFile.length() > 100_000_000L;
        boolean engineCurrent = hasCore && wantEngine.equals(readString(engineMarker));

        if (marker.isFile() && hasCore && want.equals(curInstalled)
                && wantEngine.equals(readString(engineMarker))) {
            return; // already unpacked at the expected version
        }
        // Preserve pkg database/cache (runtime/pkg) across runtime upgrades
        // so user-installed glibc packages (git, python, etc.) survive APK updates.
        File pkgDir = new File(runtimeDir, "pkg");
        File pkgBackup = new File(getFilesDir(), ".runtime-pkg-backup");
        boolean savedPkg = false;
        if (pkgDir.isDirectory()) {
            rmRf(pkgBackup);
            savedPkg = pkgDir.renameTo(pkgBackup);
        }
        File engineBackup = new File(getFilesDir(), ".runtime-engine-backup.so");
        boolean savedEngine = false;
        if (engineCurrent) {
            rmRf(engineBackup);
            savedEngine = coreFile.renameTo(engineBackup);
            if (savedEngine) {
                emit("installing", "Быстрое обновление инструментов (1–2 сек)…");
            }
        }
        rmRf(runtimeDir);
        //noinspection ResultOfMethodCallIgnored
        runtimeDir.mkdirs();

        unpackAssets("runtime", runtimeDir, savedEngine);
        if (savedEngine && engineBackup.isFile()) {
            //noinspection ResultOfMethodCallIgnored
            binDir.mkdirs();
            //noinspection ResultOfMethodCallIgnored
            engineBackup.renameTo(coreFile);
        }
        if (savedPkg && pkgBackup.isDirectory()) {
            rmRf(pkgDir);
            //noinspection ResultOfMethodCallIgnored
            pkgBackup.renameTo(pkgDir);
        }
        // Trust our local interceptor CA: the engine validates TLS against
        // this file (SSL_CERT_FILE), so the leaf for 127.0.0.1 must chain to
        // a CA listed here.
        appendUnlockCa(new File(runtimeDir, "certs/ca-certificates.crt"));
        setExecutableRecursive(binDir);
        setExecutableRecursive(libDir);
        installShellToolbox(binDir); // bash + coreutils + Go tools
        restorePkgShims(binDir);     // re-link installed usr/glibc/bin tools
        writeString(engineMarker, wantEngine);
        writeString(marker, want);
    }

    /** Self-heals missing or corrupted runtime binaries on startup without touching chats/packages. */
    private void verifyAndHealRuntime() throws IOException {
        File runtimeDir = new File(getFilesDir(), RUNTIME_DIR);
        File binDir = new File(runtimeDir, "bin");
        File libDir = new File(runtimeDir, "lib");
        File coreFile = new File(binDir, "liblanguage_server.so");
        File ldFile = new File(libDir, "ld-linux-aarch64.so.1");
        File tunnelFile = new File(binDir, "ag-autotunnel");
        File caFile = new File(runtimeDir, "certs/ca-certificates.crt");

        boolean healthy = coreFile.isFile() && coreFile.length() > 100_000_000L
                && ldFile.isFile() && tunnelFile.isFile()
                && caFile.isFile() && caFile.length() > 10_000L;
        if (healthy) {
            if (!coreFile.canExecute()) coreFile.setExecutable(true, false);
            if (!ldFile.canExecute()) ldFile.setExecutable(true, false);
            if (!tunnelFile.canExecute()) tunnelFile.setExecutable(true, false);
            return;
        }
        Supervisor.event("warn", "runtime", "integrity check failed — self-healing runtime");
        emit("installing", "Восстановление целостности движка…");
        //noinspection ResultOfMethodCallIgnored
        new File(runtimeDir, ".installed").delete();
        //noinspection ResultOfMethodCallIgnored
        new File(runtimeDir, ".engine_version").delete();
        installRuntime();
    }

    /** Regenerates runtime/bin launchers for usr/glibc packages after runtime upgrade. */
    private void restorePkgShims(File binDir) {
        try {
            File glibcBin = new File(getFilesDir(), "usr/glibc/bin");
            File pkgBin = new File(binDir, "pkg");
            if (!glibcBin.isDirectory() || !pkgBin.isFile()) return;
            ProcessBuilder pb = new ProcessBuilder(pkgBin.getAbsolutePath(), "-q", "shims");
            pb.directory(getFilesDir());
            pb.environment().put("HOME", getFilesDir().getAbsolutePath());
            pb.redirectErrorStream(true);
            Process p = pb.start();
            p.waitFor(10, java.util.concurrent.TimeUnit.SECONDS);
            Log.i(TAG, "pkg shims restored after runtime unpack");
        } catch (Exception e) {
            Log.w(TAG, "restorePkgShims failed (non-fatal): " + e);
        }
    }

    /**
* v32 shell toolbox — two-layer delegation.
     *
* 1) SYSTEM FIRST (Bug #1): the bundled static busybox dies with SIGSYS
     * ("Bad system call", exit 159) on Android 16 — the seccomp filter of
     * app processes kills third-party static binaries whose syscall set
     * leaves the app whitelist (rseq / clone3 / close_range family), while
     * Android's own /system/bin tools (Bionic/Toybox) pass the filter by
     * construction. Every applet that exists under /system/bin is therefore
     * symlinked to the system binary: ls, grep, find, tar, sed, uname,
     * env, which, sha256sum… all work again.
* 2) BUSYBOX FALLBACK: applets the system does not ship (wget, vi, diff…)
     * keep the busybox symlink — availability preserved. The Go-built
     * curl and awk land in bin/ as their own static binaries (see
     * scripts/build_tools.sh) and cover the HTTPS + text-processing gap
     * that neither toybox nor busybox can fill on-device.
     *
* bash (musl-static — proven to survive Android seccomp) stays in bin/
     * behind a tiny sh wrapper that guards against an unreachable cwd
     * before exec'ing bin/bash.bin (Bug #2): the engine spawns $SHELL
     * with the session's working directory and a deleted/unreachable cwd
     * made every bash start print "shell-init: error retrieving current
     * directory: getcwd: … Permission denied".
     */
    private void installShellToolbox(File binDir) {
        try {
            File bb = new File(binDir, "busybox");
            if (!bb.isFile()) {
                Log.w(TAG, "busybox missing from assets — shell stays default");
                return;
            }
            //noinspection ResultOfMethodCallIgnored
            bb.setExecutable(true, false);
            File bash = new File(binDir, "bash");
            if (bash.isFile()) {
                installBashWrapper(binDir, bash);
            }
            // v35: replace busybox-bound applets that hit Android 16 SIGSYS:
            // - wget -> shell shim over our Go curl
            // - zip/tree -> symlinks to our pure-Go agutil multicall binary
            // - ash -> /system/bin/sh
            installWgetWrapper(binDir);
            File agutil = new File(binDir, "agutil");
            if (agutil.isFile()) {
                //noinspection ResultOfMethodCallIgnored
                agutil.setExecutable(true, false);
                for (String sub : new String[]{"zip", "tree", "rg", "jq"}) {
                    try {
                        File l = new File(binDir, sub);
                        //noinspection ResultOfMethodCallIgnored
                        l.delete();
                        java.nio.file.Files.createSymbolicLink(l.toPath(), agutil.toPath());
                    } catch (Exception ignore) {}
                }
            }
            try {
                File ash = new File(binDir, "ash");
                //noinspection ResultOfMethodCallIgnored
                ash.delete();
                java.nio.file.Files.createSymbolicLink(
                        ash.toPath(), new File("/system/bin/sh").toPath());
            } catch (Exception ignore) {}
            // v32: for every coreutils name, /system/bin (toybox) wins over
            // the bundled busybox — system binaries are the ones Android 16
            // seccomp actually allows to run. busybox remains the fallback
            // for applets the system does not ship.
            String[] applets = {"sh", "ash", "ls", "cat", "cp", "mv", "rm", "mkdir",
                    "rmdir", "ln", "touch", "chmod", "chown", "head", "tail", "grep",
                    "egrep", "fgrep", "sed", "awk", "cut", "sort", "uniq", "wc",
                    "tr", "find", "xargs", "tar", "gzip", "gunzip", "zcat", "zip",
                    "unzip", "basename", "dirname", "date", "du", "df", "env",
                    "printf", "echo", "test", "true", "false", "seq", "tee", "stat",
                    "md5sum", "sha256sum", "base64", "which", "whoami", "id", "ps",
                    "kill", "killall", "sleep", "timeout", "yes", "nohup", "wget",
                    "diff", "patch", "vi", "less", "more", "bc",
                    "expr", "readlink", "realpath", "sync", "uname",
                    "hostname", "clear", "free", "top", "uptime", "tree", "rg", "jq", "time",
                    "mktemp", "renice", "nice", "watch", "curl"};
            int sys = 0, bbz = 0;
            for (String app : applets) {
                File link = new File(binDir, app);
                if (link.exists() || app.equals("bash") || app.equals("busybox")) continue;
                try {
                    File sysBin = new File("/system/bin", app);
                    if (sysBin.isFile() && sysBin.canExecute()) {
                        // os.symlink needs API 21+ — fine (minSdk 24).
                        java.nio.file.Files.createSymbolicLink(
                                link.toPath(), sysBin.toPath());
                        sys++;
                        continue;
                    }
                    java.nio.file.Files.createSymbolicLink(
                            link.toPath(),
                            new java.io.File(binDir, "busybox").toPath());
                    bbz++;
                } catch (Exception e) {
                    // e.g. SELinux denies symlink in filesDir — non-fatal,
                    // busybox is still callable as "busybox <applet>".
                }
            }
            Log.i(TAG, "shell toolbox ready: bash=" + bash.isFile()
                    + ", system symlinks=" + sys + ", busybox symlinks=" + bbz);
        } catch (Exception e) {
            Log.w(TAG, "shell toolbox failed (non-fatal): " + e);
        }
    }

    /**
* v32 (Bug #2): bin/bash becomes a small sh wrapper; the real musl
     * bash is moved to bin/bash.bin. The wrapper verifies the inherited
     * cwd is reachable and otherwise jumps to $HOME before exec'ing the
     * real binary — kills the getcwd() spam at its root while keeping a
     * healthy session cwd untouched. Best-effort: if the rename fails,
     * bash keeps working directly as before.
     */
    private void installBashWrapper(File binDir, File bash) throws IOException {
        File real = new File(binDir, "bash.bin");
        if (!real.isFile()) {
            if (!bash.renameTo(real)) {
                //noinspection ResultOfMethodCallIgnored
                bash.setExecutable(true, false);
                return;
            }
        }
        //noinspection ResultOfMethodCallIgnored
        real.setExecutable(true, false);
        writeString(bash, BASH_WRAPPER);
        //noinspection ResultOfMethodCallIgnored
        bash.setExecutable(true, false);
        Log.i(TAG, "bash cwd-guard wrapper installed");
    }

    private void installWgetWrapper(File binDir) {
        try {
            File wget = new File(binDir, "wget");
            //noinspection ResultOfMethodCallIgnored
            wget.delete();
            writeString(wget, WGET_WRAPPER);
            //noinspection ResultOfMethodCallIgnored
            wget.setExecutable(true, false);
        } catch (Exception e) {
            Log.w(TAG, "wget wrapper failed (non-fatal): " + e);
        }
    }

    /** v35: pure-sh wget compatibility shim delegating to Go curl (no busybox SIGSYS). */
    private static final String WGET_WRAPPER =
            "#!/system/bin/sh\n"
            + "# v35 wget shim over Go curl (avoids Android 16 busybox SIGSYS).\n"
            + "BASEDIR=$(dirname \"$0\")\n"
            + "OUT=\"\"; SILENT=\"\"; INSECURE=\"\"; TIMEOUT=\"\"; UA=\"\"; DIR=\"\"; URL=\"\"\n"
            + "while [ $# -gt 0 ]; do\n"
            + "  case \"$1\" in\n"
            + "    -q|--quiet) SILENT=\"-s\" ;;\n"
            + "    -O) shift; OUT=\"$1\" ;;\n"
            + "    -O*) OUT=\"${1#-O}\" ;;\n"
            + "    -qO-) SILENT=\"-s\"; OUT=\"-\" ;;\n"
            + "    -qO) SILENT=\"-s\"; shift; OUT=\"$1\" ;;\n"
            + "    -P|--directory-prefix) shift; DIR=\"$1\" ;;\n"
            + "    -T|--timeout) shift; TIMEOUT=\"$1\" ;;\n"
            + "    -U|--user-agent) shift; UA=\"$1\" ;;\n"
            + "    --no-check-certificate) INSECURE=\"-k\" ;;\n"
            + "    -nv|--no-verbose|-c|--continue|-nc|--no-clobber) ;;\n"
            + "    http://*|https://*) URL=\"$1\" ;;\n"
            + "  esac\n"
            + "  shift\n"
            + "done\n"
            + "if [ -z \"$URL\" ]; then\n"
            + "  echo \"usage: wget [-q] [-O FILE|-] [-P DIR] [--no-check-certificate] URL\" >&2\n"
            + "  exit 2\n"
            + "fi\n"
            + "set -- -f -L\n"
            + "[ -n \"$SILENT\" ] && set -- \"$@\" -s -S\n"
            + "[ -n \"$INSECURE\" ] && set -- \"$@\" -k\n"
            + "[ -n \"$TIMEOUT\" ] && set -- \"$@\" -m \"$TIMEOUT\"\n"
            + "[ -n \"$UA\" ] && set -- \"$@\" -A \"$UA\"\n"
            + "if [ \"$OUT\" = \"-\" ]; then\n"
            + "  exec \"$BASEDIR/curl\" \"$@\" \"$URL\"\n"
            + "elif [ -n \"$OUT\" ]; then\n"
            + "  exec \"$BASEDIR/curl\" \"$@\" -o \"$OUT\" \"$URL\"\n"
            + "elif [ -n \"$DIR\" ]; then\n"
            + "  mkdir -p \"$DIR\"\n"
            + "  BASE=$(basename \"${URL%%\\?*}\")\n"
            + "  [ -z \"$BASE\" ] && BASE=\"index.html\"\n"
            + "  exec \"$BASEDIR/curl\" \"$@\" -o \"$DIR/$BASE\" \"$URL\"\n"
            + "else\n"
            + "  exec \"$BASEDIR/curl\" \"$@\" -O \"$URL\"\n"
            + "fi\n";

    /** sh wrapper replacing bin/bash — see installBashWrapper. */
    private static final String BASH_WRAPPER =
            "#!/system/bin/sh\n"
            + "# v32 bash cwd-guard wrapper (Bug #2). The engine spawns $SHELL\n"
            + "# with the session cwd; when that directory is unreachable\n"
            + "# getcwd() fails and bash spams 'shell-init: error retrieving\n"
            + "# current directory'. Guard: reachable cwd kept as-is,\n"
            + "# unreachable -> fall back to $HOME.\n"
            + "BASEDIR=$(dirname \"$0\")\n"
            + "AG_HOME=${HOME:-/data/user/0/com.antigravity.client/files}\n"
            + "if /system/bin/pwd >/dev/null 2>&1; then\n"
            + "  exec \"$BASEDIR/bash.bin\" \"$@\"\n"
            + "fi\n"
            + "cd \"$AG_HOME\" 2>/dev/null || cd /data/user/0/com.antigravity.client/files\n"
            + "exec \"$BASEDIR/bash.bin\" \"$@\"\n";

    /** Appends the interceptor CA to the unpacked trust store (idempotent). */
    private void appendUnlockCa(File caBundle) throws IOException {
        String ca;
        try (InputStream in = getAssets().open("runtime/proxy/unlock-ca.crt");
             java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream()) {
            copyStream(in, bos);
            ca = new String(bos.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
        }
        String cur;
        try {
            cur = new String(java.nio.file.Files.readAllBytes(caBundle.toPath()),
                    java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception e) {
            cur = "";
        }
        if (cur.contains("Antigravity Local Unlock CA")) return; // already there
        try (OutputStream fos = new FileOutputStream(caBundle, true)) {
            if (!cur.endsWith("\n")) fos.write('\n');
            fos.write(ca.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
    }

    private static String readString(File f) {
        try {
            byte[] b = java.nio.file.Files.readAllBytes(f.toPath());
            return new String(b, java.nio.charset.StandardCharsets.UTF_8).trim();
        } catch (Exception e) {
            return "";
        }
    }

    private void unpackAssets(String assetRoot, File outDir, boolean skipEngine) throws IOException {
        String[] names = getAssets().list(assetRoot);
        if (names == null) throw new IOException("asset " + assetRoot + " missing");
        //noinspection ResultOfMethodCallIgnored
        outDir.mkdirs();
        for (String name : names) {
            String assetPath = assetRoot + "/" + name;
            if (name.endsWith(".gzip")) {
                if (skipEngine && name.equals("engine.gzip")) {
                    continue; // v40 incremental upgrade: keep existing 246 MB engine
                }
                File out = new File(outDir, name.substring(0, name.length() - 5));
                if (name.equals("engine.gzip")) {
                    out = new File(outDir, "liblanguage_server.so");
                }
                try (InputStream in = new java.util.zip.GZIPInputStream(getAssets().open(assetPath));
                     OutputStream fos = new FileOutputStream(out)) {
                    copyStream(in, fos);
                }
                continue;
            }
            File out = new File(outDir, name);
            String[] sub = getAssets().list(assetPath);
            if (sub != null && sub.length > 0) {
                unpackAssets(assetPath, out, skipEngine);
            } else {
                try (InputStream in = getAssets().open(assetPath);
                     OutputStream fos = new FileOutputStream(out)) {
                    copyStream(in, fos);
                }
            }
        }
    }

    private void launchCore() throws IOException {
        File binDir = new File(getFilesDir(), RUNTIME_DIR + "/bin");
        File libDir = new File(getFilesDir(), RUNTIME_DIR + "/lib");
        File loader = new File(binDir, "libloader.so");
        File core = new File(binDir, "liblanguage_server.so");
        File compat = new File(libDir, "liblse_compat.so");
        if (!loader.isFile() || !core.isFile()) {
            throw new IllegalStateException("Движок не распакован: " + binDir);
        }
        // DNS fix: Android has no /etc/resolv.conf, so Go's resolver (a raw
        // openat syscall — not interceptable via LD_PRELOAD) falls back to
        // 127.0.0.1:53 and every upstream call, including the OAuth token
        // exchange, dies with "connection refused". The language_server
        // binary is patched to open the RELATIVE path "etc//resolv.conf"
        // instead, and the process runs with cwd = filesDir, so we write a
        // real resolv.conf (OS DNS servers + public fallbacks) right here.
        writeResolvConf(new File(getFilesDir(), "etc/resolv.conf"));
        // the bundled glibc libs are patched to resolve their
        // config paths via /proc/self/cwd (cwd = filesDir), so the pkg
        // ecosystem (usr/glibc) reads its NSS/DNS config from here.
        writeGlibcEtc();
        // default workspace: when no project/workspace is open in the
        // product UI, the agent still needs a writable home for files —
        // $HOME/projects, created on every boot, zero user action.
        File projects = new File(getFilesDir(), "projects");
        //noinspection ResultOfMethodCallIgnored
        projects.mkdirs();

        ArrayList<String> cmd = new ArrayList<>();
        // v33: direct exec when the patched PT_INTERP exists so /proc/self/exe
        // resolves to liblanguage_server.so (not libloader.so). This fixes
        // Antigravity plugin-cli shims (gh, etc.) which re-exec /proc/self/exe.
        File directInterp = new File(
                "/data/data/com.antigravity.client/files/runtime/lib/ld-linux-aarch64.so.1");
        if (directInterp.isFile() && directInterp.canExecute()) {
            cmd.add(core.getAbsolutePath());
        } else {
            cmd.add(loader.getAbsolutePath());
            cmd.add("--library-path");
            cmd.add(libDir.getAbsolutePath());
            if (compat.isFile()) {
                cmd.add("--preload");
                cmd.add(compat.getAbsolutePath());
            }
            cmd.add(core.getAbsolutePath());
        }
        boolean skipNext = false;
        for (String a : LS_ARGS) {
            // Route the cloud-code API through the local interceptor when
            // enabled; everything else stays as-is.
            if (a.equals("--cloud_code_endpoint")) { skipNext = true; continue; }
            if (skipNext) { skipNext = false; continue; }
            cmd.add(a);
        }
        if (unlockProxy != null) {
            cmd.add("--cloud_code_endpoint");
            cmd.add("https://127.0.0.1:" + UnlockProxy.PORT);
        } else {
            cmd.add("--cloud_code_endpoint");
            cmd.add("https://daily-cloudcode-pa.googleapis.com");
        }
        cmd.add("--csrf_token");
        cmd.add(csrfToken);

        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(getFilesDir());
        pb.redirectErrorStream(true);
        Map<String, String> env = pb.environment();
        env.put("HOME", getFilesDir().getAbsolutePath());
        // v32 (Bug #2): some spawned shells read PWD before their own
        // getcwd(); an unset/stale PWD contributes to the getcwd() error
        // spam in the terminal. Point it at the same readable directory.
        env.put("PWD", getFilesDir().getAbsolutePath());
        env.put("TMPDIR", getCacheDir().getAbsolutePath());
        env.put("LANG", "C.UTF-8");
        env.put("LC_ALL", "C.UTF-8");
        env.put("GODEBUG", "netdns=cgo");
        env.put("TERM", "xterm-256color");
        // Emit ANTIGRAVITY_OPEN_URL + route browser shims via OpenUrlWatcher for OAuth popup.
        env.put("ANTIGRAVITY_VSCODE_HOST", "1");
        File xdgOpen = new File(binDir, "xdg-open");
        File chromeShim = new File(binDir, "chrome");
        env.put("BROWSER", xdgOpen.getAbsolutePath());
        env.put("CHROME_PATH", chromeShim.getAbsolutePath());
        env.put("PUPPETEER_EXECUTABLE_PATH", chromeShim.getAbsolutePath());
        env.put("DISPLAY", ":0");
        env.put("XDG_DATA_DIRS", new File(getFilesDir(), RUNTIME_DIR).getAbsolutePath());
        env.put("XDG_DATA_HOME", new File(getFilesDir(), ".local/share").getAbsolutePath());
        env.put("XDG_CONFIG_HOME", new File(getFilesDir(), ".config").getAbsolutePath());
        String caBundle = new File(getFilesDir(), RUNTIME_DIR + "/certs/ca-certificates.crt").getAbsolutePath();
        env.put("SSL_CERT_FILE", caBundle);
        // v34: Android system CA store for plugin-cli (gh, etc.) when SSL_CERT_FILE
        // is overridden for a child process; GIT_SSL_CAINFO for pkg-installed git.
        env.put("SSL_CERT_DIR", "/apex/com.android.conscrypt/cacerts:/system/etc/security/cacerts");
        env.put("GIT_SSL_CAINFO", caBundle);
        String path = binDir.getAbsolutePath() + ":/system/bin:/system/xbin";
        // our bin/ (busybox coreutils symlinks + bash) shadows
        // Android's sparse toolbox; bash is the engine's $SHELL when
        // present (falls back to /system/bin/sh).
        env.put("PATH", path);
        File bashBin = new File(binDir, "bash");
        env.put("SHELL", bashBin.isFile()
                ? bashBin.getAbsolutePath() : "/system/bin/sh");
        env.remove("LD_LIBRARY_PATH");
        env.remove("LD_PRELOAD");
        // first-class exe building. The engine can cross-compile
        // (mkexe / go build) right on device: bin/go auto-installs the
        // official Go toolchain on first use, caches go under cacheDir
        // (never backed up, wiped by Android when space is tight), and
        // PATHEXT teaches the engine's shell that .exe is executable.
        File goCache = new File(getCacheDir(), "gocache");
        File goPath = new File(getCacheDir(), "gopath");
        //noinspection ResultOfMethodCallIgnored
        goCache.mkdirs();
        //noinspection ResultOfMethodCallIgnored
        goPath.mkdirs();
        env.put("GOCACHE", goCache.getAbsolutePath());
        env.put("GOPATH", goPath.getAbsolutePath());
        env.put("GOMODCACHE", new File(goPath, "pkg/mod").getAbsolutePath());
        env.put("GOTOOLCHAIN", "local"); // never auto-download toolchains
        env.put("PATHEXT", ".EXE");      // Windows-style lookup for built exes
        File localDir = new File(getFilesDir(), ".local");
        File jdkDir = new File(localDir, "jdk");
        File sdkDir = new File(localDir, "android-sdk");
        env.put("JAVA_HOME", jdkDir.getAbsolutePath());
        env.put("ANDROID_HOME", sdkDir.getAbsolutePath());
        env.put("ANDROID_SDK_ROOT", sdkDir.getAbsolutePath());
        // Optional user proxy (Go honors these for all outbound traffic).
        // no-VPN: the engine ALWAYS funnels through the local ConnectRelay
        // (127.0.0.1:45160) when it is running. The relay dials out directly
        // (bypass) or through the user proxy (http/socks5) — one path for
        // everything, retryable, zero configuration for the user. When the
        // relay is not running (failed to start), fall back to the old
        // behavior: user proxy directly in the env, or nothing.
        String proxy = ProxySettings.get(this);
        boolean relayUp = relay != null;
        if (relayUp) {
            String local = "http://127.0.0.1:" + ConnectRelay.PORT;
            env.put("HTTP_PROXY", local);
            env.put("HTTPS_PROXY", local);
            env.put("NO_PROXY", "localhost,127.0.0.1,::1");
            env.put("http_proxy", local);
            env.put("https_proxy", local);
            env.put("no_proxy", "localhost,127.0.0.1,::1");
        } else if (!proxy.isEmpty()) {
            env.put("HTTP_PROXY", proxy);
            env.put("HTTPS_PROXY", proxy);
            env.put("NO_PROXY", "localhost,127.0.0.1,::1");
            env.put("http_proxy", proxy);
            env.put("https_proxy", proxy);
            env.put("no_proxy", "localhost,127.0.0.1,::1");
        }
        // Engine log → file, so failures can be diagnosed off-device.
        env.put("AG_LOG_FILE", new File(getCacheDir(), "engine.log").getAbsolutePath());

        coreProcess = pb.start();
        // Persist engine stdout/stderr to cache/engine.log (rotated ~4 MB) AND
        // scan lines for AGY_OPEN_URL=/ANTIGRAVITY_OPEN_URL:/OAuth URLs.
        File logFile = new File(getCacheDir(), "engine.log");
        final OpenUrlWatcher watcher = openUrlWatcher;
        new Thread(() -> {
            try (InputStream in = coreProcess.getInputStream();
                 FileOutputStream fos = new FileOutputStream(logFile, true)) {
                byte[] buf = new byte[8192];
                StringBuilder lineBuf = new StringBuilder(256);
                int n;
                while ((n = in.read(buf)) >= 0) {
                    fos.write(buf, 0, n);
                    if (watcher != null) {
                        for (int i = 0; i < n; i++) {
                            char ch = (char) (buf[i] & 0xFF);
                            if (ch == '\n' || ch == '\r') {
                                if (lineBuf.length() > 0) {
                                    watcher.handleStreamLine(lineBuf.toString());
                                    lineBuf.setLength(0);
                                }
                            } else if (lineBuf.length() < 4096) {
                                lineBuf.append(ch);
                            }
                        }
                    }
                    if (logFile.length() > 4_000_000) {
                        // poor man's rotation: keep the tail
                        java.io.RandomAccessFile raf =
                                new java.io.RandomAccessFile(logFile, "rw");
                        try {
                            byte[] tail = new byte[(int) Math.min(1_000_000, raf.length())];
                            raf.seek(raf.length() - tail.length);
                            raf.readFully(tail);
                            raf.setLength(0);
                            raf.write(tail);
                        } finally {
                            raf.close();
                        }
                    }
                }
                if (watcher != null && lineBuf.length() > 0) {
                    watcher.handleStreamLine(lineBuf.toString());
                }
            } catch (Exception ignore) {}
        }, "core-log").start();
    }

    private void killOrphans() {
        try {
            File[] procs = new File("/proc").listFiles();
            if (procs == null) return;
            int me = android.os.Process.myPid();
            for (File p : procs) {
                String name = p.getName();
                if (!name.matches("\\d+")) continue;
                int pid = Integer.parseInt(name);
                if (pid == me) continue;
                try {
                    String cmdline = readSmallFile(new File(p, "cmdline"));
                    if (cmdline != null && cmdline.contains("language_server")) {
                        android.os.Process.sendSignal(pid, 9);
                    }
                } catch (Exception ignore) {}
            }
        } catch (Exception ignore) {}
    }

    private boolean waitForPort(long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (isPortUp()) return true;
            if (coreProcess != null && !coreProcess.isAlive() && !isPortUp()) {
                return false;
            }
            try { Thread.sleep(400); } catch (InterruptedException e) { return false; }
        }
        return false;
    }

    /** One-shot HTTP probe of the UI port. */
    static boolean isPortUp() {
        try {
            java.net.HttpURLConnection c = (java.net.HttpURLConnection)
                    new java.net.URL("http://127.0.0.1:" + HTTP_PORT + "/")
                            .openConnection(java.net.Proxy.NO_PROXY);
            c.setConnectTimeout(3000);
            c.setReadTimeout(4000);
            boolean ok = c.getResponseCode() == 200;
            c.disconnect();
            return ok;
        } catch (Exception e) {
            return false;
        }
    }

    // ------------------------------------------------------------- utilities

    private static volatile boolean agentBusy = false;

    static void updateAgentStatus(boolean busy) {
        agentBusy = busy;
        CoreService svc = instance;
        if (svc == null) return;
        try {
            NotificationManager nm = (NotificationManager) svc.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(1, svc.buildNotification());
        } catch (Exception ignore) {}
    }

    private Notification buildNotification() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(new NotificationChannel(
                    "core", "Antigravity Server", NotificationManager.IMPORTANCE_LOW));
        }
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, "core")
                : new Notification.Builder(this);
        // read the in-memory Supervisor state rather than probing ports on the main thread.
        String netBadge = AutoTunnelClient.shortBadge();
        String baseReady = netBadge.isEmpty()
                ? "Работает в фоне • готов к задачам"
                : "Готов • " + netBadge;
        String text = agentBusy
                ? "Агент отвечает…"
                : (isRunning() || "running".equals(Supervisor.comp("engine").state)
                        ? baseReady
                        : "Запуск движка…");
        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT
                | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);

        Intent openApp = new Intent(this, MainActivity.class);
        openApp.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent appPi = PendingIntent.getActivity(this, 10, openApp, piFlags);

        Intent openSettings = new Intent(this, SettingsActivity.class);
        openSettings.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        PendingIntent settingsPi = PendingIntent.getActivity(this, 11, openSettings, piFlags);

        Intent restartIntent = new Intent(this, CoreService.class);
        restartIntent.setAction(ACTION_RESTART);
        PendingIntent restartPi = Build.VERSION.SDK_INT >= 26
                ? PendingIntent.getForegroundService(this, 12, restartIntent, piFlags)
                : PendingIntent.getService(this, 12, restartIntent, piFlags);

        b.setContentTitle("Antigravity")
                .setContentText(text)
                .setSmallIcon(R.drawable.ic_stat_antigravity)
                .setColor(0xFF4285F4)
                .setContentIntent(appPi)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .addAction(0, "Настройки", settingsPi);

        if (AutoTunnelSettings.isEnabled(this)) {
            Intent rotIntent = new Intent(this, CoreService.class);
            rotIntent.setAction(ACTION_ROTATE_TUNNEL);
            PendingIntent rotPi = Build.VERSION.SDK_INT >= 26
                    ? PendingIntent.getForegroundService(this, 14, rotIntent, piFlags)
                    : PendingIntent.getService(this, 14, rotIntent, piFlags);
            b.addAction(0, "Сменить VPN", rotPi);
        } else {
            String localWebdesk = currentLocalWebdeskUrl();
            if (localWebdesk != null) {
                Intent wd = new Intent(Intent.ACTION_VIEW, Uri.parse(localWebdesk));
                wd.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                PendingIntent wdPi = PendingIntent.getActivity(this, 13, wd, piFlags);
                b.addAction(0, "webdesk", wdPi);
            }
        }
        b.addAction(0, "Перезапуск", restartPi);
        return b.build();
    }

    private static volatile long lastAgentNotifyMs = 0L;

    /**
     * Posts a local notification when the agent finishes a response while
     * the app is in the background or in Host Mode.
     */
    static void notifyAgentResponse() {
        CoreService svc = instance;
        if (svc == null || MainActivity.isForeground() || !UiPrefs.isAgentNotify(svc)) return;
        long now = System.currentTimeMillis();
        if (now - lastAgentNotifyMs < 10_000L) return;
        lastAgentNotifyMs = now;
        try {
            NotificationManager nm = (NotificationManager) svc.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            if (Build.VERSION.SDK_INT >= 26) {
                nm.createNotificationChannel(new NotificationChannel(
                        "agent", "Ответы агента", NotificationManager.IMPORTANCE_DEFAULT));
            }
            int piFlags = PendingIntent.FLAG_UPDATE_CURRENT
                    | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
            Intent openApp = new Intent(svc, MainActivity.class);
            openApp.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            PendingIntent appPi = PendingIntent.getActivity(svc, 20, openApp, piFlags);

            Notification.Builder b = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(svc, "agent")
                    : new Notification.Builder(svc);
            b.setContentTitle("Antigravity")
                    .setContentText("Ответ агента готов")
                    .setSmallIcon(R.drawable.ic_stat_antigravity)
                    .setColor(0xFF4285F4)
                    .setAutoCancel(true)
                    .setContentIntent(appPi);
            nm.notify(2, b.build());
        } catch (Exception e) {
            Log.w(TAG, "agent notification failed: " + e);
        }
    }

    /**
     * One-time background installation of git & python via pkg so agents have
     * full VCS and scripting support out of the box without slowing startup.
     */
    private void bootstrapBaseCliToolsAsync() {
        File marker = new File(getFilesDir(), RUNTIME_DIR + "/.cli_bootstrapped");
        File gitBin = new File(getFilesDir(), "usr/glibc/bin/git");
        File pyBin = new File(getFilesDir(), "usr/glibc/bin/python3");
        if (marker.isFile() && gitBin.isFile() && pyBin.isFile()) return;
        new Thread(() -> {
            try {
                File pkgBin = new File(getFilesDir(), RUNTIME_DIR + "/bin/pkg");
                if (!pkgBin.isFile()) return;
                if (gitBin.isFile() && pyBin.isFile()) {
                    writeString(marker, "ok");
                    return;
                }
                String caBundle = new File(getFilesDir(), RUNTIME_DIR + "/certs/ca-certificates.crt").getAbsolutePath();
                String pathEnv = new File(getFilesDir(), RUNTIME_DIR + "/bin").getAbsolutePath()
                        + ":/system/bin:/system/xbin";

                ProcessBuilder up = new ProcessBuilder(pkgBin.getAbsolutePath(), "update");
                up.directory(getFilesDir());
                up.environment().put("HOME", getFilesDir().getAbsolutePath());
                up.environment().put("PATH", pathEnv);
                up.environment().put("SSL_CERT_FILE", caBundle);
                up.redirectErrorStream(true);
                Process upProc = up.start();
                upProc.waitFor(60, java.util.concurrent.TimeUnit.SECONDS);

                java.util.List<String> cmd = new java.util.ArrayList<>();
                cmd.add(pkgBin.getAbsolutePath());
                cmd.add("install");
                if (!gitBin.isFile()) cmd.add("git-glibc");
                if (!pyBin.isFile()) cmd.add("python-glibc");
                if (cmd.size() <= 2) {
                    writeString(marker, "ok");
                    return;
                }
                ProcessBuilder pb = new ProcessBuilder(cmd);
                pb.directory(getFilesDir());
                pb.environment().put("HOME", getFilesDir().getAbsolutePath());
                pb.environment().put("PATH", pathEnv);
                pb.environment().put("SSL_CERT_FILE", caBundle);
                pb.redirectErrorStream(true);
                Process p = pb.start();
                if (p.waitFor(180, java.util.concurrent.TimeUnit.SECONDS) && p.exitValue() == 0) {
                    writeString(marker, "ok");
                    Log.i(TAG, "base CLI tools (git, python) bootstrapped");
                }
            } catch (Exception e) {
                Log.w(TAG, "CLI bootstrap skipped: " + e);
            }
        }, "cli-bootstrap").start();
    }

    private void cleanupLegacyFiles() {
        try {
            File sp = new File(getApplicationInfo().dataDir, "shared_prefs/account_profiles.xml");
            if (sp.isFile()) sp.delete();
            // Auto-trim oversized logs (> 1 MB -> keep last 256 KB) on startup.
            for (String logName : new String[]{"engine.log", "autotunnel.log", "supervisor.log"}) {
                trimLogFile(new File(getCacheDir(), logName), 1_000_000L, 256_000);
            }
            // Remove stale cached update APKs older than 10 minutes.
            File updDir = new File(getCacheDir(), "update");
            File[] updFiles = updDir.isDirectory() ? updDir.listFiles() : null;
            if (updFiles != null) {
                long cutoff = System.currentTimeMillis() - 10L * 60L * 1000L;
                for (File f : updFiles) {
                    if (f.isFile() && f.lastModified() < cutoff) {
                        //noinspection ResultOfMethodCallIgnored
                        f.delete();
                    }
                }
            }
        } catch (Exception ignore) {}
    }

    private static void trimLogFile(File logFile, long maxBytes, int keepBytes) {
        if (logFile == null || !logFile.isFile() || logFile.length() <= maxBytes) return;
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(logFile, "rw")) {
            int keep = (int) Math.min(keepBytes, raf.length());
            byte[] tail = new byte[keep];
            raf.seek(raf.length() - keep);
            raf.readFully(tail);
            raf.setLength(0);
            raf.write(tail);
        } catch (Exception ignore) {}
    }

    /**
* Writes runtime/etc/resolv.conf with the DNS servers Android currently
     * reports (Wi-Fi/mobile), plus public fallbacks. Mirrors the DnsCollector
     * approach used by the reference antigravity-android build.
     */
    // ---------------------------------------------------- connectivity guard

    private static final long SMART_WAKELOCK_LEASE_MS = 15L * 60L * 1000L;
    private PowerManager.WakeLock wakeLock;
    private android.net.wifi.WifiManager.WifiLock wifiLock;

    /**
     * Renews the smart WakeLock lease during active agent/network work so the
     * CPU stays awake while responding and sleeps automatically after 15 min idle.
     */
    static void touchWakeLock() {
        CoreService svc = instance;
        if (svc != null) svc.acquireWakeLock();
    }

    static void refreshWakeLockMode() {
        CoreService svc = instance;
        if (svc != null) {
            svc.releaseWakeLock();
            svc.acquireWakeLock();
        }
    }

    /**
     * Screen-off Doze freezing is the #1 cause of "software caused connection
     * abort" on a long-lived engine process. In Smart WakeLock mode (default),
     * we acquire a bounded 15-minute lease renewed on every active request;
     * when idle, Android releases it automatically to save battery.
     */
    private synchronized void acquireWakeLock() {
        try {
            if (wakeLock == null) {
                PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                if (pm == null) return;
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Antigravity:core");
                wakeLock.setReferenceCounted(false);
            }
            if (UiPrefs.isSmartWakeLock(this)) {
                wakeLock.acquire(SMART_WAKELOCK_LEASE_MS);
            } else if (!wakeLock.isHeld()) {
                wakeLock.acquire();
            }
        } catch (Exception e) {
            Log.w(TAG, "wake lock failed: " + e);
        }
    }

    private synchronized void releaseWakeLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } catch (Exception ignore) {}
        wakeLock = null;
    }

    /** v36: keeps Wi-Fi awake while screen is off so background coding never drops. */
    @SuppressWarnings("deprecation")
    private void acquireWifiLock() {
        try {
            if (wifiLock != null) return;
            android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager)
                    getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm == null) return;
            int mode = Build.VERSION.SDK_INT >= 29
                    ? android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF
                    : android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF;
            wifiLock = wm.createWifiLock(mode, "Antigravity:wifi");
            wifiLock.setReferenceCounted(false);
            wifiLock.acquire();
        } catch (Exception e) {
            Log.w(TAG, "wifi lock failed: " + e);
        }
    }

    private void releaseWifiLock() {
        try {
            if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        } catch (Exception ignore) {}
        wifiLock = null;
    }

    /**
* Wi-Fi <-> cellular handover changes the device's DNS servers. The
     * patched engine resolves via filesDir/etc/resolv.conf, so refresh it on
     * every network change; otherwise post-handover lookups target dead
     * servers (and the old socket dies with ECONNABORTED mid-read).
     */
    private void registerNetworkWatch() {
        if (networkMonitor != null) return;
        com.antigravity.client.net.NetworkMonitor nm =
                new com.antigravity.client.net.NetworkMonitor(this, this::refreshResolv);
        nm.register();
        networkMonitor = nm;
    }

    private void unregisterNetworkWatch() {
        com.antigravity.client.net.NetworkMonitor nm = networkMonitor;
        networkMonitor = null;
        if (nm != null) nm.unregister();
    }

    private long lastResolvReprobeMs = 0L;

    private void refreshResolv(String why) {
        try {
            consecutivePortFails = 0; // network handover is not an engine hang
            ConnectRelay.clearNetworkCaches();
            writeResolvConf(new File(getFilesDir(), "etc/resolv.conf"));
            writeGlibcEtc();
            if (AutoTunnelSettings.isEnabled(this)) {
                long now = System.currentTimeMillis();
                if (now - lastResolvReprobeMs >= 15_000L) {
                    lastResolvReprobeMs = now;
                    AutoTunnelClient.reprobeAsync();
                }
            }
            Log.i(TAG, "resolv.conf + DNS caches refreshed (" + why + ")");
        } catch (Exception e) {
            Log.w(TAG, "resolv refresh failed: " + e);
        }
    }

    // -------------------------------------------------- autotunnel (v1.3)

    static void syncAutoTunnel(Context ctx) {
        CoreService s = instance;
        if (s == null) return;
        s.autoTunnelStop();
        if (AutoTunnelSettings.isEnabled(ctx)) {
            s.autoTunnelStart();
        }
        AutoTunnelClient.invalidateCache();
    }

    private void killOrphanAutoTunnel() {
        try {
            File[] procs = new File("/proc").listFiles();
            if (procs == null) return;
            int me = android.os.Process.myPid();
            for (File p : procs) {
                String name = p.getName();
                if (!name.matches("\\d+")) continue;
                int pid = Integer.parseInt(name);
                if (pid == me) continue;
                try {
                    String cmdline = readSmallFile(new File(p, "cmdline"));
                    if (cmdline != null && cmdline.contains("ag-autotunnel")
                            && cmdline.contains(String.valueOf(AutoTunnelSettings.SOCKS_PORT))) {
                        android.os.Process.sendSignal(pid, 9);
                    }
                } catch (Exception ignore) {}
            }
        } catch (Exception ignore) {}
    }

    private void autoTunnelStart() {
        if (autoTunnelProc != null && autoTunnelProc.isAlive()) {
            return;
        }
        try {
            File bin = new File(getFilesDir(), RUNTIME_DIR + "/bin/ag-autotunnel");
            if (!bin.isFile()) {
                Supervisor.event("warn", "autotunnel", "binary missing (older runtime)");
                return;
            }
            killOrphanAutoTunnel();
            ArrayList<String> cmd = new ArrayList<>();
            cmd.add(bin.getAbsolutePath());
            cmd.add("-socks");
            cmd.add("127.0.0.1:" + AutoTunnelSettings.SOCKS_PORT);
            cmd.add("-ctrl");
            cmd.add("127.0.0.1:" + AutoTunnelSettings.CONTROL_PORT);
            cmd.add("-cache");
            cmd.add(new File(getFilesDir(), "autotunnel_cache.json").getAbsolutePath());
            cmd.add("-weak-wifi=" + AutoTunnelSettings.isWeakWifiMode(this));
            String relayUrl = AutoTunnelSettings.getRelayUrl(this);
            if (!relayUrl.isEmpty()) {
                cmd.add("-relay");
                cmd.add(relayUrl);
            }
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(getFilesDir());
            pb.environment().put("HOME", getFilesDir().getAbsolutePath());
            pb.environment().put("TMPDIR", getCacheDir().getAbsolutePath());
            pb.environment().put("GODEBUG", "netdns=go");
            String caBundle = new File(getFilesDir(), RUNTIME_DIR + "/certs/ca-certificates.crt").getAbsolutePath();
            pb.environment().put("SSL_CERT_FILE", caBundle);
            pb.environment().put("SSL_CERT_DIR", "/apex/com.android.conscrypt/cacerts:/system/etc/security/cacerts");
            pb.redirectErrorStream(true);
            final Process proc = pb.start();
            autoTunnelProc = proc;
            Supervisor.setState("autotunnel", "running", "127.0.0.1:" + AutoTunnelSettings.SOCKS_PORT);
            final File atLog = new File(getCacheDir(), "autotunnel.log");
            new Thread(() -> {
                try (InputStream is = proc.getInputStream();
                     FileOutputStream fos = new FileOutputStream(atLog, true)) {
                    byte[] buf = new byte[4096];
                    int n;
                    while ((n = is.read(buf)) >= 0) {
                        fos.write(buf, 0, n);
                        if (atLog.length() > 512_000) {
                            try (java.io.RandomAccessFile raf =
                                         new java.io.RandomAccessFile(atLog, "rw")) {
                                byte[] tail = new byte[(int) Math.min(128_000, raf.length())];
                                raf.seek(raf.length() - tail.length);
                                raf.readFully(tail);
                                raf.setLength(0);
                                raf.write(tail);
                            } catch (Exception ignore) {}
                        }
                    }
                } catch (Exception ignore) {}
                if (autoTunnelProc == proc && !proc.isAlive()) {
                    Supervisor.setState("autotunnel", "stopped", "process exited (rc=" + safeExit(proc) + ")");
                }
            }, "autotunnel-log").start();
        } catch (Exception e) {
            Log.w(TAG, "autoTunnelStart: " + e);
            Supervisor.setState("autotunnel", "failed", String.valueOf(e));
        }
    }

    private void autoTunnelStop() {
        Process proc = autoTunnelProc;
        autoTunnelProc = null;
        if (proc != null) {
            proc.destroy();
            try {
                if (!proc.waitFor(1500, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                    proc.destroyForcibly();
                }
            } catch (Exception ignore) {
                try { proc.destroyForcibly(); } catch (Exception ignore2) {}
            }
            Supervisor.setState("autotunnel", "stopped", "disabled");
        }
        killOrphanAutoTunnel();
        AutoTunnelClient.invalidateCache();
    }

    // -------------------------------------------------- webdesk ()

    /** Starts (or returns the running) webdesk and returns its tokened URL. */
    String webdeskStart() {
        if (webdeskProc != null && webdeskProc.isAlive()) {
            return webdeskUrl();
        }
        try {
            File bin = new File(getFilesDir(), RUNTIME_DIR + "/bin/webdesk");
            if (!bin.isFile()) {
                Supervisor.event("warn", "webdesk", "binary missing (older runtime)");
                return null; // older runtime without webdesk
            }
            if (webdeskToken == null) {
                webdeskToken = UUID.randomUUID().toString().replace("-", "");
            }
            String ip = lanIp();
            ProcessBuilder pb = new ProcessBuilder(bin.getAbsolutePath(),
                    "-addr", "0.0.0.0:8022", "-token", webdeskToken,
                    "-ssh", "0.0.0.0:8023");
            pb.directory(getFilesDir());
            pb.environment().put("HOME", getFilesDir().getAbsolutePath());
            pb.environment().put("PWD", getFilesDir().getAbsolutePath());
            pb.environment().put("TMPDIR", getCacheDir().getAbsolutePath());
            pb.environment().put("PATH",
                    new File(getFilesDir(), RUNTIME_DIR + "/bin").getAbsolutePath()
                            + ":/system/bin:/system/xbin");
            pb.environment().put("TERM", "xterm-256color");
            pb.environment().put("GODEBUG", "netdns=go");
            String caBundle = new File(getFilesDir(), RUNTIME_DIR + "/certs/ca-certificates.crt").getAbsolutePath();
            pb.environment().put("SSL_CERT_FILE", caBundle);
            pb.environment().put("SSL_CERT_DIR", "/apex/com.android.conscrypt/cacerts:/system/etc/security/cacerts");
            pb.environment().put("GIT_SSL_CAINFO", caBundle);
            if (relay != null) {
                String local = "http://127.0.0.1:" + ConnectRelay.PORT;
                pb.environment().put("HTTP_PROXY", local);
                pb.environment().put("HTTPS_PROXY", local);
                pb.environment().put("NO_PROXY", "localhost,127.0.0.1,::1");
                pb.environment().put("http_proxy", local);
                pb.environment().put("https_proxy", local);
                pb.environment().put("no_proxy", "localhost,127.0.0.1,::1");
            }
            pb.redirectErrorStream(true);
            webdeskProc = pb.start();
            Supervisor.setState("webdesk", "running", "0.0.0.0:8022");
            // swallow webdesk's stdout on a daemon thread; its death is an
            // event worth journaling watches every process)
            new Thread(() -> {
                try {
                    java.io.InputStream is = webdeskProc.getInputStream();
                    //noinspection StatementWithEmptyBody
                    while (is.read() != -1) { /* drain */ }
                } catch (Exception ignore) {}
                try {
                    if (webdeskProc != null && !webdeskProc.isAlive()) {
                        Supervisor.setState("webdesk", "failed", "process exited");
                    }
                } catch (Exception ignore) {}
            }, "webdesk-drain").start();
            return "http://" + ip + ":8022/?token=" + webdeskToken;
        } catch (Exception e) {
            Log.w(TAG, "webdeskStart: " + e);
            Supervisor.setState("webdesk", "failed", String.valueOf(e));
            return null;
        }
    }

    /** Stops the webdesk process (the server exits on socket close). */
    String webdeskStop() {
        if (webdeskProc != null) {
            webdeskProc.destroy();
            webdeskProc = null;
            Supervisor.setState("webdesk", "stopped", "webdeskStop");
            return "OK";
        }
        return "ERR webdesk not running";
    }

    /** The LAN URL with token, or null. */
    String webdeskUrl() {
        if (webdeskProc == null || !webdeskProc.isAlive()) return null;
        if (webdeskToken == null) return null;
        return "http://" + lanIp() + ":8022/?token=" + webdeskToken;
    }

    // ------------------------------------------------ webdesk control

    /** v37: prefer real Wi-Fi/Ethernet LAN IP over VPN (tun*) or cellular (rmnet*). */
    private static String lanIp() {
        String bestWifi = null;
        String bestLan = null;
        String fallback = null;
        try {
            for (java.util.Enumeration<java.net.NetworkInterface> e =
                         java.net.NetworkInterface.getNetworkInterfaces();
                 e.hasMoreElements(); ) {
                java.net.NetworkInterface nif = e.nextElement();
                if (!nif.isUp() || nif.isLoopback()) continue;
                String name = nif.getName() == null ? "" : nif.getName().toLowerCase();
                boolean isTunnelOrCell = name.startsWith("tun") || name.startsWith("tap")
                        || name.startsWith("ppp") || name.startsWith("rmnet")
                        || name.startsWith("ccmni") || name.startsWith("dummy");
                boolean isWifiOrEth = name.startsWith("wlan") || name.startsWith("eth")
                        || name.startsWith("ap") || name.startsWith("swlan");
                for (java.util.Enumeration<java.net.InetAddress> a =
                             nif.getInetAddresses(); a.hasMoreElements(); ) {
                    java.net.InetAddress ia = a.nextElement();
                    if (!(ia instanceof java.net.Inet4Address) || ia.isLoopbackAddress()) continue;
                    String ip = ia.getHostAddress();
                    if (ip == null) continue;
                    if (isWifiOrEth) {
                        bestWifi = ip;
                    } else if (!isTunnelOrCell && (ip.startsWith("192.168.") || ip.startsWith("172."))) {
                        if (bestLan == null) bestLan = ip;
                    } else if (fallback == null) {
                        fallback = ip;
                    }
                }
            }
        } catch (Exception ignore) {}
        if (bestWifi != null) return bestWifi;
        if (bestLan != null) return bestLan;
        return fallback != null ? fallback : "127.0.0.1";
    }

    /**
* config tree for the pkg-installed glibc ecosystem.
     * absolute-path contract — the bundled libc/ld.so are
     * byte-patched (scripts/patch_glibc_paths.py) to resolve their
     * files under /data/data/com.antigravity.client/env (byte-length
     * twin of the hardwired termux prefix), so we create the symlink
     * dataDir/env -> files/usr/glibc and keep nsswitch/hosts/resolv
     * fresh under it. Absolute paths mean pkg processes work from ANY
     * working directory, not just $HOME. Called before every engine
     * launch; cheap (one symlink check + three small writes).
     */
    private void writeGlibcEtc() {
        try {
            // the absolute glibc prefix used by patched binaries
            File link = new File(getFilesDir().getParentFile(), "env");
            File target = new File(getFilesDir(), "usr/glibc");
            String want = target.getAbsolutePath();
            String have = null;
            try {
                have = Os.readlink(link.getAbsolutePath());
            } catch (ErrnoException e) {
                // ENOENT (fine, create below) or EINVAL (a real file —
                // replace it below); anything else rethrown by outer catch
            }
            if (have == null || !have.equals(want)) {
                if (have != null || link.exists()) {
                    // stale symlink or a regular file in the way
                    //noinspection ResultOfMethodCallIgnored
                    link.delete();
                }
                Os.symlink(want, link.getAbsolutePath());
            }
            File etc = new File(getFilesDir(), "usr/glibc/etc");
            //noinspection ResultOfMethodCallIgnored
            etc.mkdirs();
            writeString(new File(etc, "nsswitch.conf"),
                    "hosts: files dns\nnetworks: files\nprotocols: files\n");
            writeString(new File(etc, "hosts"),
                    "127.0.0.1 localhost\n::1 localhost\n");
            writeResolvConf(new File(etc, "resolv.conf"));
        } catch (Exception e) {
            Log.w(TAG, "glibc etc setup failed (pkg ecosystem may lack DNS): " + e);
        }
    }

    private void writeResolvConf(File out) throws IOException {
        com.antigravity.client.net.DnsCollector.writeResolvConfAtomic(this, out);
    }

    private static void copyStream(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[65536];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
    }

    /** v40: deletes files, directories, and dangling symlinks cleanly. */
    private static void rmRf(File f) {
        if (f == null) return;
        java.nio.file.Path p = f.toPath();
        boolean isSym = java.nio.file.Files.isSymbolicLink(p);
        if (!isSym && f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) rmRf(k);
        }
        try {
            java.nio.file.Files.deleteIfExists(p);
        } catch (Exception ignore) {
            //noinspection ResultOfMethodCallIgnored
            f.delete();
        }
    }

    private static void setExecutableRecursive(File dir) {
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File f : kids) {
            if (f.isDirectory()) setExecutableRecursive(f);
            else if (f.isFile() && !f.getName().endsWith(".crt")
                    && !f.getName().endsWith(".conf") && !f.getName().endsWith(".json")
                    && !f.getName().endsWith(".pbtxt") && !f.getName().endsWith(".md")) {
                //noinspection ResultOfMethodCallIgnored
                f.setExecutable(true, false);
            }
        }
    }

    private static String readSmallFile(File f) {
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] b = new byte[512];
            int n = in.read(b);
            return n > 0 ? new String(b, 0, n) : "";
        } catch (Exception e) { return null; }
    }

    /** v40: unlinks any symlink (e.g. broken Termux resolv.conf/hosts) before writing. */
    private static void writeString(File f, String s) throws IOException {
        try {
            java.nio.file.Path p = f.toPath();
            if (java.nio.file.Files.isSymbolicLink(p)) {
                java.nio.file.Files.deleteIfExists(p);
            }
        } catch (Exception ignore) {}
        try (FileOutputStream o = new FileOutputStream(f)) {
            o.write(s.getBytes("UTF-8"));
        }
    }
}
