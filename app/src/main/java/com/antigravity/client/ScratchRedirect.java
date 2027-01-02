package com.antigravity.client;

import android.content.Context;
import android.os.Environment;
import android.system.Os;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;

/**
* the engine's agent working files (<code>~/.gemini/antigravity-app/
 * scratch</code>, HOME = the app's private filesDir) are unreachable from
 * any file manager without root. The engine has no env knob for this path
 * (verified: no APP_DATA_DIR / GEMINI_HOME style override in the binary),
 * so we redirect it with a symlink instead — a proven Termux technique:
 *
* <pre>filesDir/.gemini/antigravity-app/scratch
 * -> /storage/emulated/0/Download/Antigravity/scratch</pre>
 *
* The engine keeps writing through its own path (binary untouched); files
 * physically land in the public Download folder, visible in any manager.
 *
* Access rules:
 * - Android 11+ : MANAGE_EXTERNAL_STORAGE ("all files access"), requested
 * from the settings screen via Settings.ACTION_MANAGE_APP_
 * ALL_FILES_ACCESS_PERMISSION.
 * - Android <=10: WRITE_EXTERNAL_STORAGE runtime grant (targetSdk 28 +
 * requestLegacyExternalStorage) + real fs write probe,
 * because getExternalStorageDirectory() lies on some
 * devices.
 *
* Redirect is applied BEFORE the engine starts (CoreService.runCore). If
 * the symlink exists and is no longer writable (permission revoked), the
 * link is rolled back to a normal directory so the engine never breaks.
 */
public final class ScratchRedirect {

    private static final String TAG = "ScratchRedirect";
    private static final String PREFS = "scratch_redirect";
    private static final String KEY = "enabled";

    /** app-data dir name under $HOME/.gemini (LS_ARGS --app_data_dir). */
    private static final String APP_DATA_NAME = "antigravity-app";

    private ScratchRedirect() {}

    /** /storage/emulated/0/Download/Antigravity/scratch */
    public static File publicDir() {
        return new File(new File(
                Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_DOWNLOADS),
                "Antigravity"), "scratch");
    }

    /** filesDir/.gemini/antigravity-app/scratch */
    static File privateDir(Context ctx) {
        return new File(new File(new File(ctx.getFilesDir(), ".gemini"),
                APP_DATA_NAME), "scratch");
    }

    static boolean isEnabled(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY, true); // ON by default: files must be reachable
    }

    static void setEnabled(Context ctx, boolean value) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY, value).apply();
    }

    /** True when the OS would plausibly let us write to public Download. */
    static boolean hasAccess(Context ctx) {
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            return android.os.Environment.isExternalStorageManager();
        }
        // <=10: WRITE_EXTERNAL_STORAGE grant. Needed only up to 29, but
        // harmless to also have on 28 and below where it is install-time.
        return androidx.core.content.ContextCompat.checkSelfPermission(ctx,
                android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                == android.content.pm.PackageManager.PERMISSION_GRANTED;
    }

    /**
* Real write probe: can this process actually create a file inside the
     * public scratch dir? Storage permissions lie surprisingly often, so
     * every transition is verified with an actual create+write+delete.
     */
    static boolean probeWritable(File dir) {
        try {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            File probe = new File(dir, ".probe-" + System.currentTimeMillis());
            try (FileOutputStream fos = new FileOutputStream(probe)) {
                fos.write(0x2A);
            }
            boolean ok = probe.length() == 1;
            //noinspection ResultOfMethodCallIgnored
            probe.delete();
            return ok;
        } catch (Exception e) {
            return false;
        }
    }

    /**
* Ensures the symlink private -> public. MUST run before the engine
     * starts so it never sees a half-migrated tree. Idempotent; returns
     * null on success or a human-readable error.
     */
    static String apply(Context ctx) {
        if (!isEnabled(ctx)) {
            revert(ctx); // setting turned off -> normal private dir
            return null;
        }
        File priv = privateDir(ctx);
        File pub = publicDir();
        boolean haveAccess = hasAccess(ctx);

        // Case 1: link already in place — verify it still resolves and is
        // writable; roll back if the user revoked all-files access.
        if (Files.isSymbolicLink(priv.toPath())) {
            if (haveAccess && probeWritable(pub)) return "ok: link active";
            Log.w(TAG, "link exists but public dir not writable — reverting to private");
            return revert(ctx);
        }

        // Case 2: no link. If we cannot write publicly, keep the private
        // dir (engine keeps working, just not reachable — same as).
        if (!haveAccess || !probeWritable(pub)) {
            Log.i(TAG, "no public storage access; scratch stays private");
            return "no-access";
        }

        // Case 3: migrate private scratch into public, then link.
        String err = DirMover.mergeMove(priv, pub);
        if (err != null) return "миграция не удалась: " + err;
        try {
            File parent = priv.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                return "не создана папка " + parent;
            }
            Files.createSymbolicLink(priv.toPath(), pub.toPath());
        } catch (IOException e) {
            return "symlink не создан: " + e.getMessage();
        }
        return "ok: migrated";
    }

    /**
* Rolls the redirect back: moves the public tree into the private dir
     * and removes the symlink. Used when the toggle is switched off or
     * access is revoked. Returns null on success or an error message.
     */
    static String revert(Context ctx) {
        File priv = privateDir(ctx);
        File pub = publicDir();
        if (!Files.isSymbolicLink(priv.toPath())) return null;
        // Remove the link FIRST: otherwise priv resolves to pub and the
        // merge-move below would compare every file with itself and wipe
        // the tree (same-inode "identical" deletes).
        try {
            Files.deleteIfExists(priv.toPath());
        } catch (IOException e) {
            return "symlink не удалён: " + e.getMessage();
        }
        if (!pub.isDirectory()) return null; // nothing to move back
        String err = DirMover.mergeMove(pub, priv);
        if (err != null) return err; // public tree survives, user files safe
        return null;
    }
}
