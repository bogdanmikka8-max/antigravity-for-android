package com.antigravity.client;

import android.content.Context;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Log;
import android.webkit.MimeTypeMap;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;

/**
* File bridge between Android and the engine ().
 *
 * The engine runs with HOME = filesDir, so its workspace ("antigravity-app",
 * the --app_data_dir) is app-private storage the engine can read and write
 * freely. These helpers move user content across that boundary:
 *
* - exportToDownloads(ctx, name, mime, bytes): saves engine-produced
 * files (downloads, exports) into the system Downloads collection via
 * MediaStore on API 29+, or the legacy public Downloads dir below.
 */
final class FileBridge {

    private static final String TAG = "FileBridge";

    private FileBridge() {}

    /**
* Saves bytes (a download from the engine UI) into the public
     * Downloads collection. MediaStore needs no permission on API 29+;
     * below that we write to the legacy Downloads dir (WRITE_EXTERNAL_STORAGE
     * is declared for those versions).
     *
* @return the display path for a toast, or null on failure.
     */
    static String exportToDownloads(Context ctx, String name, String mime, byte[] bytes) {
        try {
            name = sanitize(name == null || name.isEmpty() ? "download" : name);
            if (mime == null || mime.isEmpty() || mime.equals("application/octet-stream")) {
                mime = guessMime(name);
            }
            if (Build.VERSION.SDK_INT >= 29) {
                android.content.ContentValues cv = new android.content.ContentValues();
                cv.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                cv.put(MediaStore.MediaColumns.MIME_TYPE, mime);
                cv.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                android.net.Uri coll = mime.startsWith("image/") ? MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                        : mime.startsWith("video/") ? MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                        : mime.startsWith("audio/") ? MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
                        : MediaStore.Downloads.EXTERNAL_CONTENT_URI;
                android.net.Uri out = ctx.getContentResolver().insert(coll, cv);
                if (out == null) throw new IOException("MediaStore insert failed");
                try (OutputStream os = ctx.getContentResolver().openOutputStream(out)) {
                    os.write(bytes);
                }
                return Environment.DIRECTORY_DOWNLOADS + "/" + name;
            }
            File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            File dest = uniqueTarget(dir, name);
            try (OutputStream os = new FileOutputStream(dest)) {
                os.write(bytes);
            }
            return dest.getAbsolutePath();
        } catch (Exception e) {
            Log.w(TAG, "export failed: " + e);
            return null;
        }
    }

    /** Reads the whole stream from a WebView URLConnection into memory. */
    static byte[] readAll(java.io.InputStream in) throws IOException {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        while ((n = in.read(buf)) >= 0) bos.write(buf, 0, n);
        return bos.toByteArray();
    }

    // ---------------------------------------------------------------- utils

    private static String sanitize(String name) {
        return name.replaceAll("[/\\\\:*?\"<>|]", "_").trim();
    }

    private static File uniqueTarget(File dir, String name) {
        File f = new File(dir, name);
        if (!f.exists()) return f;
        String base = name;
        String ext = "";
        int dot = name.lastIndexOf('.');
        if (dot > 0) {
            base = name.substring(0, dot);
            ext = name.substring(dot);
        }
        int i = 1;
        while (f.exists() && i < 1000) {
            f = new File(dir, base + "_" + i + ext);
            i++;
        }
        return f;
    }

    private static String guessMime(String name) {
        String ext = MimeTypeMap.getFileExtensionFromUrl(name);
        String mime = ext == null ? null
                : MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext.toLowerCase());
        return mime == null ? "application/octet-stream" : mime;
    }
}
