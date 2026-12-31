package com.antigravity.client;

import android.content.Context;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Deque;
import java.util.Iterator;
import java.util.Locale;

/**
* — Supervisor: the reliability core.
 *
* Owns the incident journal every subsystem reports into (engine, webdesk,
 * relay, dev bridge), computes restart policy (exponential backoff with a
 * cap), and renders the health report used by `dev diag`.
 *
* Design notes:
 * - The journal is a bounded in-memory ring mirrored to
 * cacheDir/supervisor.log so it survives process restarts of the *app*
* (the phone case that matters: user reopens the app, the history is
 * there). Kept tiny (200 entries / ~64 KB file cap).
 * - All timestamps are wall-clock; events are also surfaced in logcat for
 * live debugging.
 * - Restart policy: delay = base * 2^(attempt-1), capped. After a
 * successful up-time streak (2 min) the attempt counter resets.
 */
public final class Supervisor {

    private static final String TAG = "Supervisor";
    static final int HTTP_PORT = CoreService.HTTP_PORT;

    private static final int MAX_EVENTS = 200;
    private static final long MAX_LOG_BYTES = 64_000;

    /** Restart policy: first retry immediately, then 1s, 2s, 4s, capped at 30s. */
    static long restartDelayMs(int attempt) {
        if (attempt <= 1) return 0;
        long d = 500L << Math.min(attempt - 1, 6); // 1s,2s,…,32s cap at 6 shifts
        return Math.min(d, 30_000);
    }

    /** A run that stays up this long resets the backoff counter. */
    static final long UPTIME_RESET_MS = 120_000;

    // ---------------------------------------------------------------- state

    private static final Object LOCK = new Object();
    // event ring: [ts, level, component, message]
    private static final Deque<String[]> EVENTS = new ArrayDeque<>(MAX_EVENTS);

    /** Component state: engine / webdesk / relay / devbridge / unlock. */
    static final class Comp {
        String state = "stopped"; // stopped|starting|running|failed
        long startedAt;          // when the current run went up (0 = n/a)
        long lastChange;
        int restarts;            // total restarts this boot session
        int attempts;            // backoff counter since last healthy streak
        String lastError = "";
    }

    private static final java.util.Map<String, Comp> COMPS = new java.util.HashMap<>();

    static Comp comp(String name) {
        synchronized (LOCK) {
            Comp c = COMPS.get(name);
            if (c == null) {
                c = new Comp();
                c.lastChange = System.currentTimeMillis();
                COMPS.put(name, c);
            }
            return c;
        }
    }

    // --------------------------------------------------------------- events

    /** Levels: info | warn | error | restart | recovered. */
    static void event(String level, String component, String message) {
        String ts = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                .format(new Date());
        synchronized (LOCK) {
            EVENTS.addLast(new String[]{ts, level, component, message == null ? "" : message});
            while (EVENTS.size() > MAX_EVENTS) EVENTS.pollFirst();
        }
        Log.println(level.equals("error") ? Log.ERROR :
                        level.equals("warn") ? Log.WARN : Log.INFO,
                TAG, component + ": " + message);
        appendToFile(ts, level, component, message);
    }

    /** Marks a component's state transition (also a journal event). */
    static void setState(String name, String state, String detail) {
        Comp c = comp(name);
        synchronized (LOCK) {
            c.state = state;
            c.lastChange = System.currentTimeMillis();
            if ("running".equals(state)) {
                // a fresh healthy run: if the previous run lived long enough,
                // forget the backoff attempts
                if (c.startedAt > 0 && System.currentTimeMillis() - c.startedAt >= UPTIME_RESET_MS) {
                    c.attempts = 0;
                }
                c.startedAt = System.currentTimeMillis();
            }
            if ("failed".equals(state) && detail != null) c.lastError = detail;
        }
        event("running".equals(state) ? "info" :
                "failed".equals(state) ? "error" : "info",
                name, "-> " + state + (detail == null || detail.isEmpty() ? "" : " (" + detail + ")"));
    }

    /** Counts a restart attempt (drives the backoff). */
    static void noteRestart(String name, String reason) {
        Comp c = comp(name);
        synchronized (LOCK) {
            c.restarts++;
            c.attempts++;
        }
        event("restart", name, "restart #" + c.restarts + ": " + reason
                + " (next delay " + restartDelayMs(c.attempts) + "ms)");
    }

    // ----------------------------------------------------------------- diag

    /** Overall verdict: green / yellow / red. */
    static String verdict() {
        synchronized (LOCK) {
            boolean red = false, yellow = false;
            for (Comp c : COMPS.values()) {
                if ("failed".equals(c.state)) red = true;
                else if (!"running".equals(c.state) && !"stopped".equals(c.state)) yellow = true;
            }
            return red ? "red" : yellow ? "yellow" : "green";
        }
    }

    /**
* The `dev diag` payload: verdict + per-component health + last events.
     * Rendered as JSON; the dev CLI prints it as-is.
     */
    static String diag() {
        JSONObject o = new JSONObject();
        try {
            o.put("verdict", verdict());
            o.put("time", new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                    .format(new Date()));
            JSONArray comps = new JSONArray();
            synchronized (LOCK) {
                for (java.util.Map.Entry<String, Comp> e : COMPS.entrySet()) {
                    Comp c = e.getValue();
                    JSONObject j = new JSONObject();
                    j.put("name", e.getKey());
                    j.put("state", c.state);
                    j.put("uptimeMs", "running".equals(c.state)
                            ? System.currentTimeMillis() - c.startedAt : 0);
                    j.put("restarts", c.restarts);
                    if (!c.lastError.isEmpty()) j.put("lastError", c.lastError);
                    comps.put(j);
                }
                o.put("components", comps);

                JSONArray ev = new JSONArray();
                Iterator<String[]> it = EVENTS.descendingIterator();
                int n = 0;
                while (it.hasNext() && n < 20) {
                    String[] e = it.next();
                    JSONObject j = new JSONObject();
                    j.put("ts", e[0]);
                    j.put("level", e[1]);
                    j.put("comp", e[2]);
                    j.put("msg", e[3]);
                    ev.put(j);
                    n++;
                }
                o.put("events", ev);
            }
        } catch (Exception e) {
            Log.w(TAG, "diag: " + e);
        }
        return o.toString();
    }

    /** Plain-text rendering for the notification / quick human read. */
    static String diagText() {
        StringBuilder sb = new StringBuilder("Antigravity supervisor: " + verdict() + "\n");
        synchronized (LOCK) {
            for (java.util.Map.Entry<String, Comp> e : COMPS.entrySet()) {
                Comp c = e.getValue();
                sb.append(e.getKey()).append(": ").append(c.state);
                if ("running".equals(c.state) && c.startedAt > 0) {
                    sb.append(" (").append(up(c.startedAt)).append(")");
                }
                sb.append(", restarts ").append(c.restarts);
                if (!c.lastError.isEmpty()) sb.append("\n  err: ").append(c.lastError);
                sb.append('\n');
            }
            int n = 0;
            Iterator<String[]> it = EVENTS.descendingIterator();
            while (it.hasNext() && n < 5) {
                String[] e = it.next();
                sb.append(e[0]).append(" [").append(e[1]).append("] ")
                        .append(e[2]).append(": ").append(e[3]).append('\n');
                n++;
            }
        }
        return sb.toString();
    }

    private static String up(long sinceMs) {
        long s = (System.currentTimeMillis() - sinceMs) / 1000;
        if (s < 60) return s + "s";
        if (s < 3600) return (s / 60) + "m";
        return (s / 3600) + "h" + ((s % 3600) / 60 != 0 ? " " + ((s % 3600) / 60) + "m" : "");
    }

    // ------------------------------------------------------------------ log

    private static File logFile(Context ctx) {
        return new File(ctx.getCacheDir(), "supervisor.log");
    }

    /** Appends one line; trims the file to the tail when it outgrows the cap. */
    private static void appendToFile(String ts, String level, String comp, String msg) {
        try {
            Context ctx = appCtx;
            if (ctx == null) return;
            File f = logFile(ctx);
            //noinspection ResultOfMethodCallIgnored
            f.getParentFile().mkdirs();
            try (FileOutputStream o = new FileOutputStream(f, true)) {
                o.write((ts + " " + level + " " + comp + ": "
                        + (msg == null ? "" : msg).replace('\n', ' ') + "\n")
                        .getBytes("UTF-8"));
            }
            if (f.length() > MAX_LOG_BYTES) {
                byte[] b = java.nio.file.Files.readAllBytes(f.toPath());
                int cut = b.length - 32_000;
                for (; cut < b.length && b[cut] != '\n'; cut++) { /* find line start */ }
                if (cut > 0 && cut < b.length) {
                    java.nio.file.Files.write(f.toPath(),
                            java.util.Arrays.copyOfRange(b, cut, b.length),
                            java.nio.file.StandardOpenOption.TRUNCATE_EXISTING,
                            java.nio.file.StandardOpenOption.WRITE);
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "journal append failed: " + e);
        }
    }

    /** Application context (registered by CoreService at startup). */
    private static volatile Context appCtx;

    /** CoreService registers itself so the journal knows where to live. */
    static void attach(Context ctx) {
        appCtx = ctx.getApplicationContext();
        event("info", "supervisor", "attached, journal at cacheDir/supervisor.log");
    }
}
