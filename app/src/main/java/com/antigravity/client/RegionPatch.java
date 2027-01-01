package com.antigravity.client;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Client-side eligibility/region patch for the bundled language_server
 * (v2.43.1, arm64).
 *
 * Seven separate gates read AuthResult.hasValidAuth (bool at struct offset +8)
 * across the login and plan-selection flow. Each gate is the instruction pair:
 *   ldrb wR,[xN,#8]        ; load hasValidAuth
 *   tbz/tbnz wR,#0,<else>  ; branch away from the eligible path if 0
 * followed by a unique 4-byte anchor instruction. The patch rewrites the pair:
 *   movz wR,#1 ; strb wR,[xN,#8]
 * forcing the flag true in memory. Each 12-byte signature occurs once in 2.43.1.
 *
 * Safety: every write is verified; disabling the toggle reverts all 7 gates
 * in-place from Gate.sig without requiring a 268 MB backup copy.
 */
final class RegionPatch {

    private static final String TAG = "RegionPatch";
    private static final String PREFS = "region_patch";

    private static final class Gate {
        final byte[] sig;   // ldrb + tbz/tbnz + tail (12 bytes, unique)
        final byte[] repl;  // movz + strb (8 bytes)
        Gate(byte[] sig, byte[] repl) { this.sig = sig; this.repl = repl; }
    }

    private static Gate[] gates() {
        List<Gate> l = new ArrayList<>();
        // v2.43.1 arm64: [ldrb wRt,[xRn,#8]] [tbz/tbnz wRt,#0] [tail] -> [movz wRt,#1] [strb wRt,[xRn,#8]]
        add(l, "05204039051500361f2003d5", "2500805205200039"); // evaluateCurrentAuthWithCause
        add(l, "43204039c3000036e07741f9", "2300805243200039"); // evaluateCurrentAuthWithCause 2
        add(l, "23204039c3070036e02b41f9", "2300805223200039"); // resolveAutomaticPlan
        add(l, "0420403924020036e10b54a9", "2400805204200039"); // selectConsumerPlan
        add(l, "43214039c3020036bb420094", "2300805243210039"); // finalizeLoginAfterValidate
        add(l, "64204039c4000036e07740f9", "2400805264200039"); // finalizeLoginAfterValidate 2
        add(l, "64204039a4010036e4974aa9", "2400805264200039"); // PersonalAuthValidator.Validate
        return l.toArray(new Gate[0]);
    }

    private static void add(List<Gate> l, String sigHex, String replHex) {
        l.add(new Gate(hex(sigHex), hex(replHex)));
    }

    private static byte[] hex(String s) {
        byte[] b = new byte[s.length() / 2];
        for (int i = 0; i < b.length; i++) {
            b[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        }
        return b;
    }

    private RegionPatch() {}

    // -------------------------------------------------------------- state

    static boolean isEnabled(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("enabled", true);
    }

    static void setEnabled(Context ctx, boolean on) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("enabled", on).apply();
    }

    static String getStatus(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("status", "не применялся");
    }

    private static void setStatus(Context ctx, String s) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("status", s).apply();
    }

    // -------------------------------------------------------------- api

    /**
     * Runs on every engine start and on every toggle change. Applies or
     * reverts the patch on the unpacked binary. Idempotent; leaves the
     * engine untouched when signatures are absent.
     */
    static void sync(Context ctx) {
        File bin = new File(ctx.getFilesDir(), CoreService.RUNTIME_DIR + "/bin/liblanguage_server.so");
        if (!bin.isFile()) return;
        try {
            if (isEnabled(ctx)) {
                int[] r = apply(bin);
                if (r[0] + r[1] == 0) {
                    setStatus(ctx, "сигнатуры не найдены (движок не тронут)");
                    Log.w(TAG, "no gate signatures found — engine left unpatched");
                } else if (r[0] > 0) {
                    setStatus(ctx, "активен: " + (r[0] + r[1]) + "/7 гейтов");
                    Log.i(TAG, "patched " + r[0] + " new + " + r[1] + " already");
                } else {
                    setStatus(ctx, "активен: " + r[1] + "/7 гейтов");
                }
            } else {
                if (revert(bin)) {
                    setStatus(ctx, "отключён (оригинал восстановлен)");
                    Log.i(TAG, "original binary restored");
                } else {
                    setStatus(ctx, "отключён");
                }
            }
        } catch (IOException e) {
            setStatus(ctx, "ошибка: " + e.getMessage());
            Log.w(TAG, "patch failed", e);
        }
    }

    // ------------------------------------------------------------ core

    /** @return {newly patched, already patched, missing} */
    private static int[] apply(File bin) throws IOException {
        Gate[] gs = gates();
        long[] sigOff = new long[gs.length];
        long[] replOff = new long[gs.length];
        int missing = 0;
        for (int i = 0; i < gs.length; i++) {
            sigOff[i] = find(bin, gs[i].sig);
            if (sigOff[i] < 0) {
                byte[] repl12 = Arrays.copyOf(gs[i].repl, 12);
                System.arraycopy(gs[i].sig, 8, repl12, 8, 4);
                replOff[i] = find(bin, repl12);
                if (replOff[i] < 0) missing++;
            }
        }
        int patched = 0, already = 0;
        for (int i = 0; i < gs.length; i++) {
            if (sigOff[i] >= 0) patched++;
            else if (replOff[i] >= 0) already++;
        }
        if (patched == 0) {
            File legacyBak = new File(bin.getParentFile(), "liblanguage_server.so.orig");
            if (legacyBak.isFile()) {
                //noinspection ResultOfMethodCallIgnored
                legacyBak.delete();
            }
            return new int[]{0, already, missing};
        }

        File bak = new File(bin.getParentFile(), "liblanguage_server.so.orig");
        if (bak.isFile()) {
            //noinspection ResultOfMethodCallIgnored
            bak.delete();
        }

        try (RandomAccessFile raf = new RandomAccessFile(bin, "rw")) {
            for (int i = 0; i < gs.length; i++) {
                if (sigOff[i] < 0) continue;
                raf.seek(sigOff[i]);
                raf.write(gs[i].repl);
                raf.seek(sigOff[i]);
                byte[] check = new byte[gs[i].repl.length];
                raf.readFully(check);
                if (!Arrays.equals(check, gs[i].repl)) {
                    throw new IOException("verify failed at " + sigOff[i]);
                }
            }
        }
        return new int[]{patched, already, missing};
    }

    /** Reverts patched gates in-place (0 bytes backup); also handles legacy .orig. */
    private static boolean revert(File bin) throws IOException {
        File bak = new File(bin.getParentFile(), "liblanguage_server.so.orig");
        if (bak.isFile()) {
            copy(bak, bin);
            //noinspection ResultOfMethodCallIgnored
            bak.delete();
            return true;
        }
        Gate[] gs = gates();
        long[] replOff = new long[gs.length];
        int found = 0;
        for (int i = 0; i < gs.length; i++) {
            byte[] repl12 = Arrays.copyOf(gs[i].repl, 12);
            System.arraycopy(gs[i].sig, 8, repl12, 8, 4);
            replOff[i] = find(bin, repl12);
            if (replOff[i] >= 0) found++;
        }
        if (found == 0) return false;
        try (RandomAccessFile raf = new RandomAccessFile(bin, "rw")) {
            for (int i = 0; i < gs.length; i++) {
                if (replOff[i] < 0) continue;
                byte[] orig8 = Arrays.copyOf(gs[i].sig, 8);
                raf.seek(replOff[i]);
                raf.write(orig8);
                raf.seek(replOff[i]);
                byte[] check = new byte[8];
                raf.readFully(check);
                if (!Arrays.equals(check, orig8)) {
                    throw new IOException("revert verify failed at " + replOff[i]);
                }
            }
        }
        return true;
    }

    /** Stream-scans the file for the pattern (read-only). */
    private static long find(File f, byte[] pat) throws IOException {
        final int W = 1 << 20;
        byte[] buf = new byte[W + pat.length];
        try (FileInputStream in = new FileInputStream(f)) {
            long filePos = 0;
            int carry = 0;
            while (true) {
                int n = in.read(buf, carry, W);
                if (n <= 0) break;
                int total = carry + n;
                outer:
                for (int i = 0; i + pat.length <= total; i++) {
                    for (int j = 0; j < pat.length; j++) {
                        if (buf[i + j] != pat[j]) continue outer;
                    }
                    return filePos + i;
                }
                System.arraycopy(buf, total - pat.length + 1, buf, 0, pat.length - 1);
                carry = pat.length - 1;
                filePos += total - carry;
            }
        }
        return -1;
    }

    private static void copy(File src, File dst) throws IOException {
        try (FileChannel in = new FileInputStream(src).getChannel();
             FileChannel out = new FileOutputStream(dst).getChannel()) {
            in.transferTo(0, in.size(), out);
        }
    }
}
