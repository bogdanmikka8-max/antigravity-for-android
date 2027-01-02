package com.antigravity.client;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;

/**
 * Ensures the engine's private scratch directory is always a real writable
 * directory (cleanly removing any legacy symlink left over from older versions
 * without requiring MANAGE_EXTERNAL_STORAGE).
 */
public final class ScratchRedirect {

    private static final String TAG = "ScratchRedirect";
    private static final String APP_DATA_NAME = "antigravity-app";

    private ScratchRedirect() {}

    static File privateDir(Context ctx) {
        return new File(new File(new File(ctx.getFilesDir(), ".gemini"),
                APP_DATA_NAME), "scratch");
    }

    static boolean isEnabled(Context ctx) {
        return false;
    }

    static boolean hasAccess(Context ctx) {
        return false;
    }

    /** Removes any stale symlink from previous versions and ensures private scratch dir exists. */
    static String apply(Context ctx) {
        File priv = privateDir(ctx);
        try {
            if (Files.isSymbolicLink(priv.toPath())) {
                Files.deleteIfExists(priv.toPath());
                Log.i(TAG, "removed legacy scratch symlink");
            }
            if (!priv.isDirectory()) {
                //noinspection ResultOfMethodCallIgnored
                priv.mkdirs();
            }
            return "ok: private";
        } catch (IOException e) {
            return "error: " + e.getMessage();
        }
    }
}
