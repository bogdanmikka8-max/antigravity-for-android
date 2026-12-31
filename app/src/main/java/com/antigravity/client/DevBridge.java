package com.antigravity.client;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.wifi.WifiManager;
import android.os.BatteryManager;
import android.os.Build;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;
import android.text.TextUtils;
import android.util.Log;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
* the dev bridge — a tiny line-protocol server on the abstract
 * unix socket "antigravity-dev" that lets the shell (the `dev` CLI,
 * busybox nc, or any script) reach Android features:
 * clipboard, notifications, toasts, share sheet, vibration, battery,
 * device info, and the webdesk control plane (url/start/stop).
 *
* Every request is one line "cmd [arg…]", the answer is one line
 * (plain text or JSON), then EOF. Requests are handled on a single
 * thread (serialized access to the clipboard / notification APIs).
 */
public class DevBridge {
    private static final String TAG = "DevBridge";
    static final String SOCK = "antigravity-dev";

    private final CoreService svc;
    private final AtomicBoolean up = new AtomicBoolean(false);
    private Thread thread;
    private android.net.LocalServerSocket lss;

    DevBridge(CoreService svc) {
        this.svc = svc;
    }

    boolean start() {
        try {
            // abstract-namespace socket: no filesystem permission games,
            // reachable from any of our processes (the `dev` CLI, nc)
            final android.net.LocalServerSocket lss = new android.net.LocalServerSocket(SOCK);
            this.lss = lss;
            thread = new Thread(() -> runAbstract(lss), "dev-bridge");
            thread.setDaemon(true);
            thread.start();
            up.set(true);
            return true;
        } catch (IOException e) {
            Log.w(TAG, "bridge bind failed: " + e);
            return false;
        }
    }

    void stop() {
        up.set(false);
        try { if (lss != null) lss.close(); } catch (IOException ignore) {}
    }

    private void runAbstract(android.net.LocalServerSocket lss) {
        while (up.get()) {
            try {
                final android.net.LocalSocket sock = lss.accept();
                Thread t = new Thread(() -> serve(sock), "dev-conn");
                t.setDaemon(true);
                t.start();
            } catch (IOException e) {
                if (up.get()) Log.w(TAG, "accept: " + e);
                return;
            }
        }
    }

    private void serve(android.net.LocalSocket sock) {
        try (BufferedReader in = new BufferedReader(new InputStreamReader(
                sock.getInputStream(), StandardCharsets.UTF_8));
             PrintWriter out = new PrintWriter(sock.getOutputStream(), true)) {
            String line = in.readLine();
            if (line == null || line.length() > 4096) return;
            String answer = handle(line.trim());
            out.print(answer);
            out.print('\n');
            out.flush();
        } catch (IOException e) {
            Log.w(TAG, "serve: " + e);
        } finally {
            try { sock.close(); } catch (IOException ignore) {}
        }
    }

    /** One request line -> one answer line (may be multi-KB JSON). */
    private String handle(String req) {
        try {
            String cmd = req;
            String arg = "";
            int sp = req.indexOf(' ');
            if (sp >= 0) {
                cmd = req.substring(0, sp);
                arg = req.substring(sp + 1);
            }
            switch (cmd) {
                case "ping": return "pong";
                case "clip": return clip(arg);
                case "notify": return notify(arg);
                case "toast": return toast(arg);
                case "share": return share(arg);
                case "vibrate": return vibrate(arg);
                case "battery": return battery();
                case "info": return info();
                // supervisor health report.
                // `dev diag` — one JSON blob: verdict, components, events.
                case "diag": return Supervisor.diag();
                case "webdesk-url": return webdeskUrl();
                case "webdesk-start": return svc.webdeskStart();
                case "webdesk-stop": return svc.webdeskStop();
                case "open-url": return svc.openExternalUrl(arg);
                default: return "ERR unknown command: " + cmd;
            }
        } catch (Exception e) {
            return "ERR " + e;
        }
    }

    // ------------------------------------------------------------- clip

    private String clip(String arg) {
        ClipboardManager cm = (ClipboardManager)
                svc.getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm == null) return "ERR no clipboard service";
        if (arg.equals("get")) {
            CharSequence t = cm.getPrimaryClip() != null && cm.getPrimaryClip().getItemCount() > 0
                    ? cm.getPrimaryClip().getItemAt(0).coerceToText(svc) : "";
            return t == null ? "" : t.toString().replace('\n', ' ');
        }
        if (arg.startsWith("set ")) {
            cm.setPrimaryClip(ClipData.newPlainText("antigravity", arg.substring(4)));
            return "OK";
        }
        return "ERR clip: get | set <text>";
    }

    // ------------------------------------------------------------ notify

    private String notify(String arg) {
        String title = arg, text = "";
        int sp = arg.indexOf(' ');
        if (sp >= 0) { title = arg.substring(0, sp); text = arg.substring(sp + 1); }
        NotificationManager nm = (NotificationManager)
                svc.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return "ERR no notification service";
        String ch = "antigravity-dev";
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(new NotificationChannel(
                    ch, "Antigravity dev", NotificationManager.IMPORTANCE_DEFAULT));
            android.app.Notification n = new android.app.Notification.Builder(svc, ch)
                    .setSmallIcon(android.R.drawable.stat_notify_chat)
                    .setContentTitle(title).setContentText(text).setAutoCancel(true)
                    .build();
            nm.notify((title + System.nanoTime()).hashCode() & 0xffff, n);
        } else {
            android.app.Notification n = new android.app.Notification.Builder(svc)
                    .setSmallIcon(android.R.drawable.stat_notify_chat)
                    .setContentTitle(title).setContentText(text).setAutoCancel(true)
                    .getNotification();
            nm.notify((title + System.nanoTime()).hashCode() & 0xffff, n);
        }
        return "OK";
    }

    private String toast(String arg) {
        android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
        h.post(() -> Toast.makeText(svc, arg, Toast.LENGTH_LONG).show());
        return "OK";
    }

    private String share(String arg) {
        File f = new File(arg);
        if (!f.isFile()) return "ERR not a file: " + arg;
        android.net.Uri uri = androidx.core.content.FileProvider.getUriForFile(
                svc, svc.getPackageName() + ".fileprovider", f);
        Intent i = new Intent(Intent.ACTION_SEND);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_STREAM, uri);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        i.setPackage(null); // chooser every time
        Intent chooser = Intent.createChooser(i, "Share " + f.getName());
        chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
        h.post(() -> svc.startActivity(chooser));
        return "OK";
    }

    private String vibrate(String arg) {
        int ms = 300;
        try { ms = Integer.parseInt(arg.trim()); } catch (Exception ignore) {}
        if (ms <= 0 || ms > 5000) ms = 300;
        Vibrator v;
        if (Build.VERSION.SDK_INT >= 31) {
            VibratorManager vm = (VibratorManager)
                    svc.getSystemService(Context.VIBRATOR_MANAGER_SERVICE);
            v = vm == null ? null : vm.getDefaultVibrator();
        } else {
            v = (Vibrator) svc.getSystemService(Context.VIBRATOR_SERVICE);
        }
        if (v == null) return "ERR no vibrator";
        v.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE));
        return "OK";
    }

    private String battery() {
        android.content.Intent B = svc.registerReceiver(null,
                new android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (B == null) return "{}";
        int level = B.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
        int scale = B.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
        int st = B.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
        return String.format(Locale.ROOT,
                "{\"level\":%d,\"charging\":%b}",
                scale > 0 ? level * 100 / scale : -1,
                st == BatteryManager.BATTERY_STATUS_CHARGING
                        || st == BatteryManager.BATTERY_STATUS_FULL);
    }

    private String info() {
        String ip = wifiIp();
        return String.format(Locale.ROOT,
                "{\"model\":\"%s\",\"sdk\":%d,\"release\":\"%s\"," +
                        "\"cpu_abi\":\"%s\",\"ip\":\"%s\",\"webdesk\":\"%s\"}",
                Build.MODEL, Build.VERSION.SDK_INT, Build.VERSION.RELEASE,
                Build.SUPPORTED_ABIS[0], ip, TextUtils.htmlEncode(webdeskUrl()));
    }

    private String wifiIp() {
        try {
            ConnectivityManager cm = (ConnectivityManager)
                    svc.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) {
                Network n = cm.getActiveNetwork();
                if (n != null) {
                    LinkProperties lp = cm.getLinkProperties(n);
                    if (lp != null) {
                        for (android.net.LinkAddress la : lp.getLinkAddresses()) {
                            InetAddress a = la.getAddress();
                            if (a instanceof Inet4Address && !a.isLoopbackAddress()) {
                                return a.getHostAddress();
                            }
                        }
                    }
                }
            }
        } catch (Exception ignore) {}
        try {
            WifiManager wm = (WifiManager) svc.getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                int ip = wm.getConnectionInfo().getIpAddress();
                if (ip != 0) {
                    return String.format(Locale.ROOT, "%d.%d.%d.%d",
                            ip & 0xff, (ip >> 8) & 0xff, (ip >> 16) & 0xff, (ip >> 24) & 0xff);
                }
            }
        } catch (Exception ignore) {}
        return "";
    }

    private String webdeskUrl() {
        String url = svc.webdeskUrl();
        return url == null ? "" : url;
    }
}
