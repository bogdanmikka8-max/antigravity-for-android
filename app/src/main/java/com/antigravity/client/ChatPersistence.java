package com.antigravity.client;

import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Log;

import androidx.documentfile.provider.DocumentFile;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * Persists Antigravity chat history and artifacts with ZERO storage permissions:
 * - Automatic / manual incremental backup via Android SAF (ACTION_OPEN_DOCUMENT_TREE
 *   + DocumentFile) into a user-selected folder (survives uninstall & reinstall).
 * - Portable .zip export via MediaStore.Downloads (API 29+) or SAF folder.
 * - Verified .zip import via SAF OpenDocument with SQLite header & Zip-Slip checks.
 */
public final class ChatPersistence {

    private static final String TAG = "ChatPersistence";
    private static final String PREFS = "chat_persistence";
    private static final String KEY_ENABLED = "enabled";
    private static final String KEY_TREE_URI = "backup_tree_uri";
    private static final String APP_DATA_NAME = "antigravity-app";
    private static final String BACKUP_SUBDIR = "chats_backup";
    private static final Object LOCK = new Object();

    private static final String[] SYNC_DIRS = {
            "conversations",
            "brain",
            "annotations"
    };

    private static final String[] SYNC_FILES = {
            "conversation_summaries.db",
            "conversation_summaries.db-wal",
            "conversation_summaries.db-shm",
            "agyhub_summaries_proto.pb"
    };

    private static ScheduledExecutorService scheduler;

    private ChatPersistence() {}

    /** filesDir/.gemini/antigravity-app */
    static File appDataDir(Context ctx) {
        return new File(new File(ctx.getFilesDir(), ".gemini"), APP_DATA_NAME);
    }

    static boolean isEnabled(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_ENABLED, true);
    }

    static void setEnabled(Context ctx, boolean value) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_ENABLED, value).apply();
    }

    static Uri getBackupTreeUri(Context ctx) {
        String s = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_TREE_URI, "");
        return (s == null || s.isEmpty()) ? null : Uri.parse(s);
    }

    static void setBackupTreeUri(Context ctx, Uri uri) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY_TREE_URI, uri == null ? "" : uri.toString()).apply();
    }

    static boolean hasBackupFolder(Context ctx) {
        Uri uri = getBackupTreeUri(ctx);
        if (uri == null) return false;
        try {
            DocumentFile root = DocumentFile.fromTreeUri(ctx, uri);
            return root != null && root.exists() && root.isDirectory() && root.canWrite();
        } catch (Exception e) {
            return false;
        }
    }

    static String statusSummary(Context ctx) {
        if (!isEnabled(ctx)) {
            return "Автосохранение выключено";
        }
        if (!hasBackupFolder(ctx)) {
            return "Папка не выбрана — нажмите «Выбрать папку» (0 лишних разрешений)";
        }
        try {
            DocumentFile root = DocumentFile.fromTreeUri(ctx, getBackupTreeUri(ctx));
            DocumentFile backup = root != null ? root.findFile(BACKUP_SUBDIR) : null;
            DocumentFile conv = backup != null ? backup.findFile("conversations") : null;
            int count = 0;
            long newest = 0L;
            if (conv != null && conv.isDirectory()) {
                for (DocumentFile f : conv.listFiles()) {
                    if (!f.isFile()) continue;
                    String n = f.getName();
                    if (n == null || n.endsWith("-wal") || n.endsWith("-shm") || n.endsWith(".tmp")) continue;
                    count++;
                    if (f.lastModified() > newest) newest = f.lastModified();
                }
            }
            String folderName = root != null && root.getName() != null ? root.getName() : "SAF";
            String timeStr = newest > 0
                    ? new java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
                            .format(new java.util.Date(newest))
                    : "—";
            return "Активно (" + folderName + ") · чатов: " + count + " · " + timeStr;
        } catch (Exception e) {
            return "Активно (SAF)";
        }
    }

    /** Restores chats from selected SAF backup folder if local conversations are empty. */
    static String restoreIfNeeded(Context ctx) {
        if (!isEnabled(ctx)) return "disabled";
        return restoreInternal(ctx, false);
    }

    /** Force-restores chats from selected SAF backup folder. */
    static String forceRestore(Context ctx) {
        return restoreInternal(ctx, true);
    }

    private static String restoreInternal(Context ctx, boolean overwrite) {
        synchronized (LOCK) {
            if (!hasBackupFolder(ctx)) {
                return "no-folder";
            }
            DocumentFile root = DocumentFile.fromTreeUri(ctx, getBackupTreeUri(ctx));
            DocumentFile backup = root != null ? root.findFile(BACKUP_SUBDIR) : null;
            if (backup == null || !backup.isDirectory()) {
                return "no-backup";
            }
            DocumentFile backupConv = backup.findFile("conversations");
            if (backupConv == null || !backupConv.isDirectory() || backupConv.listFiles().length == 0) {
                return "no-backup";
            }
            File appData = appDataDir(ctx);
            File localConv = new File(appData, "conversations");
            if (!overwrite && hasAnyFiles(localConv)) {
                return "local-exists";
            }
            int restored = 0;
            try {
                //noinspection ResultOfMethodCallIgnored
                appData.mkdirs();
                if (overwrite) {
                    //noinspection ResultOfMethodCallIgnored
                    new File(appData, "conversation_summaries.db-wal").delete();
                    //noinspection ResultOfMethodCallIgnored
                    new File(appData, "conversation_summaries.db-shm").delete();
                }
                for (String dirName : SYNC_DIRS) {
                    DocumentFile srcDir = backup.findFile(dirName);
                    if (srcDir != null && srcDir.isDirectory()) {
                        restored += restoreDocTree(ctx, srcDir, new File(appData, dirName));
                    }
                }
                for (String fileName : SYNC_FILES) {
                    DocumentFile srcFile = backup.findFile(fileName);
                    if (srcFile != null && srcFile.isFile()) {
                        if (copyDocToFileAtomic(ctx, srcFile, new File(appData, fileName))) {
                            restored++;
                        }
                    }
                }
                Log.i(TAG, "restored " + restored + " chat files via SAF");
                return "ok: restored " + restored + " files";
            } catch (Exception e) {
                Log.w(TAG, "SAF restore failed: " + e);
                return "error: " + e.getMessage();
            }
        }
    }

    /** Incrementally backs up local chat data to the user-selected SAF folder. */
    static String backupNow(Context ctx) {
        synchronized (LOCK) {
            if (!hasBackupFolder(ctx)) {
                return "no-folder";
            }
            File appData = appDataDir(ctx);
            File localConv = new File(appData, "conversations");
            if (!hasAnyFiles(localConv)) {
                return "nothing-to-backup";
            }
            try {
                DocumentFile root = DocumentFile.fromTreeUri(ctx, getBackupTreeUri(ctx));
                if (root == null || !root.canWrite()) return "not-writable";
                DocumentFile backup = findOrCreateDir(root, BACKUP_SUBDIR);
                if (backup == null) return "mkdir-failed";

                int copied = 0;
                for (String dirName : SYNC_DIRS) {
                    File src = new File(appData, dirName);
                    if (src.isDirectory()) {
                        DocumentFile dstDir = findOrCreateDir(backup, dirName);
                        if (dstDir != null) {
                            copied += backupTreeToDoc(ctx, src, dstDir);
                        }
                    }
                }
                for (String fileName : SYNC_FILES) {
                    File src = new File(appData, fileName);
                    if (src.isFile()) {
                        if (copyFileToDocIfChanged(ctx, src, backup, fileName)) {
                            copied++;
                        }
                    }
                }
                if (copied > 0) {
                    Log.i(TAG, "backed up " + copied + " updated chat files via SAF");
                }
                return "ok: " + copied + " updated";
            } catch (Exception e) {
                Log.w(TAG, "SAF backup failed: " + e);
                return "error: " + e.getMessage();
            }
        }
    }

    static void backupAsync(Context ctx) {
        final Context appCtx = ctx.getApplicationContext();
        Thread t = new Thread(() -> backupNow(appCtx), "chat-backup-once");
        t.setDaemon(true);
        t.start();
    }

    static synchronized void startPeriodicBackup(Context ctx) {
        if (!isEnabled(ctx)) return;
        if (scheduler != null) return;
        final Context appCtx = ctx.getApplicationContext();
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "chat-backup-timer");
            t.setDaemon(true);
            return t;
        });
        scheduler.scheduleWithFixedDelay(() -> {
            try {
                if (isEnabled(appCtx) && hasBackupFolder(appCtx)) {
                    backupNow(appCtx);
                }
            } catch (Throwable t) {
                Log.w(TAG, "periodic backup error: " + t);
            }
        }, 30, 90, TimeUnit.SECONDS);
    }

    static synchronized void stopPeriodicBackup() {
        if (scheduler != null) {
            scheduler.shutdownNow();
            scheduler = null;
        }
    }

    /** Validates that a file starts with the 16-byte SQLite 3 magic header. */
    static boolean isValidSqliteFile(File f) {
        if (f == null || !f.isFile() || f.length() < 16) return false;
        byte[] hdr = new byte[16];
        try (FileInputStream in = new FileInputStream(f)) {
            int n = in.read(hdr);
            if (n < 16) return false;
            return "SQLite format 3\0".equals(new String(hdr, StandardCharsets.US_ASCII));
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Exports all chats into Download/Antigravity/antigravity-chats-YYYYMMdd-HHmm.zip
     * using MediaStore.Downloads (API 29+, zero permissions) or selected SAF folder.
     */
    static String exportChatsToDownloadsZip(Context ctx) throws IOException {
        synchronized (LOCK) {
            File appData = appDataDir(ctx);
            if (!hasAnyFiles(new File(appData, "conversations"))) {
                throw new IOException("Нет чатов для экспорта");
            }
            String stamp = new java.text.SimpleDateFormat("yyyyMMdd-HHmm", java.util.Locale.US)
                    .format(new java.util.Date());
            String fileName = "antigravity-chats-" + stamp + ".zip";
            File tmpZip = new File(ctx.getCacheDir(), fileName);
            try {
                int added = zipDirectoryTree(appData, tmpZip);
                if (added == 0) throw new IOException("Архив оказался пуст");

                if (Build.VERSION.SDK_INT >= 29) {
                    ContentValues cv = new ContentValues();
                    cv.put(MediaStore.MediaColumns.DISPLAY_NAME, fileName);
                    cv.put(MediaStore.MediaColumns.MIME_TYPE, "application/zip");
                    cv.put(MediaStore.MediaColumns.RELATIVE_PATH,
                            Environment.DIRECTORY_DOWNLOADS + "/Antigravity");
                    Uri uri = ctx.getContentResolver().insert(
                            MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                    if (uri == null) throw new IOException("MediaStore insert failed");
                    try (FileInputStream in = new FileInputStream(tmpZip);
                         OutputStream out = ctx.getContentResolver().openOutputStream(uri)) {
                        if (out == null) throw new IOException("openOutputStream failed");
                        pumpStream(in, out);
                    }
                    return "Download/Antigravity/" + fileName;
                }
                if (hasBackupFolder(ctx)) {
                    DocumentFile root = DocumentFile.fromTreeUri(ctx, getBackupTreeUri(ctx));
                    DocumentFile doc = root != null ? root.createFile("application/zip", fileName) : null;
                    if (doc == null) throw new IOException("Не удалось создать файл в SAF");
                    try (FileInputStream in = new FileInputStream(tmpZip);
                         OutputStream out = ctx.getContentResolver().openOutputStream(doc.getUri())) {
                        if (out == null) throw new IOException("openOutputStream failed");
                        pumpStream(in, out);
                    }
                    return (root.getName() != null ? root.getName() : "SAF") + "/" + fileName;
                }
                throw new IOException("Сначала выберите папку бэкапа");
            } finally {
                //noinspection ResultOfMethodCallIgnored
                tmpZip.delete();
            }
        }
    }

    /** Package-private helper for unit-tested atomic .zip creation. */
    static int zipDirectoryTree(File appData, File outZip) throws IOException {
        File parent = outZip.getParentFile();
        if (parent != null && !parent.isDirectory()) {
            //noinspection ResultOfMethodCallIgnored
            parent.mkdirs();
        }
        File tmp = new File(parent, outZip.getName() + ".tmp");
        int count = 0;
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(tmp))) {
            for (String dirName : SYNC_DIRS) {
                File dir = new File(appData, dirName);
                if (dir.isDirectory()) {
                    count += addDirToZip(dir, dirName, zos);
                }
            }
            for (String fileName : SYNC_FILES) {
                File f = new File(appData, fileName);
                if (f.isFile()) {
                    addFileToZip(f, fileName, zos);
                    count++;
                }
            }
        } catch (IOException e) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw e;
        }
        if (!tmp.renameTo(outZip)) {
            //noinspection ResultOfMethodCallIgnored
            outZip.delete();
            if (!tmp.renameTo(outZip)) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
                throw new IOException("rename failed: " + outZip);
            }
        }
        return count;
    }

    private static int addDirToZip(File dir, String prefix, ZipOutputStream zos) throws IOException {
        File[] kids = dir.listFiles();
        if (kids == null) return 0;
        int n = 0;
        for (File f : kids) {
            String name = f.getName();
            if (name.equals(".probe") || name.endsWith(".tmp")) continue;
            String entryName = prefix + "/" + name;
            if (f.isDirectory()) {
                n += addDirToZip(f, entryName, zos);
            } else if (f.isFile()) {
                addFileToZip(f, entryName, zos);
                n++;
            }
        }
        return n;
    }

    private static void addFileToZip(File f, String entryName, ZipOutputStream zos) throws IOException {
        ZipEntry entry = new ZipEntry(entryName);
        entry.setTime(f.lastModified());
        zos.putNextEntry(entry);
        try (FileInputStream in = new FileInputStream(f)) {
            pumpStream(in, zos);
        }
        zos.closeEntry();
    }

    /** Imports chats from a .zip stream after verifying integrity and preventing Zip-Slip. */
    static String importChatsFromZip(Context ctx, InputStream zipIn) {
        synchronized (LOCK) {
            try {
                File appData = appDataDir(ctx);
                int count = extractChatsZipVerified(zipIn, appData);
                return "ok: restored " + count + " files";
            } catch (Exception e) {
                Log.w(TAG, "zip import failed: " + e);
                return "error: " + e.getMessage();
            }
        }
    }

    /** Package-private helper for unit-tested safe & verified .zip restore. */
    static int extractChatsZipVerified(InputStream zipIn, File targetAppData) throws IOException {
        File stage = new File(targetAppData.getParentFile(), ".zip-import-stage-" + System.nanoTime());
        if (!stage.mkdirs()) {
            throw new IOException("mkdir stage failed");
        }
        try {
            String stageCanon = stage.getCanonicalPath() + File.separator;
            int extracted = 0;
            byte[] buf = new byte[32768];
            try (ZipInputStream zis = new ZipInputStream(zipIn)) {
                ZipEntry entry;
                while ((entry = zis.getNextEntry()) != null) {
                    if (entry.isDirectory()) continue;
                    String rawName = entry.getName().replace('\\', '/');
                    if (rawName.startsWith("/") || rawName.contains("..")) {
                        throw new IOException("Небезопасный путь в архиве: " + rawName);
                    }
                    File out = new File(stage, rawName);
                    if (!out.getCanonicalPath().startsWith(stageCanon)) {
                        throw new IOException("Zip-Slip путь отклонён: " + rawName);
                    }
                    File p = out.getParentFile();
                    if (p != null && !p.isDirectory()) {
                        //noinspection ResultOfMethodCallIgnored
                        p.mkdirs();
                    }
                    try (FileOutputStream fos = new FileOutputStream(out)) {
                        int n;
                        while ((n = zis.read(buf)) >= 0) {
                            if (n > 0) fos.write(buf, 0, n);
                        }
                    }
                    extracted++;
                }
            }
            if (extracted == 0 || !hasAnyFiles(new File(stage, "conversations"))) {
                throw new IOException("Архив не содержит чатов Antigravity");
            }
            File db = new File(stage, "conversation_summaries.db");
            if (db.isFile() && !isValidSqliteFile(db)) {
                throw new IOException("Повреждённая база SQLite в архиве");
            }
            //noinspection ResultOfMethodCallIgnored
            targetAppData.mkdirs();
            //noinspection ResultOfMethodCallIgnored
            new File(targetAppData, "conversation_summaries.db-wal").delete();
            //noinspection ResultOfMethodCallIgnored
            new File(targetAppData, "conversation_summaries.db-shm").delete();

            int restored = 0;
            for (String dirName : SYNC_DIRS) {
                File src = new File(stage, dirName);
                if (src.isDirectory()) {
                    restored += copyTreeIncremental(src, new File(targetAppData, dirName));
                }
            }
            for (String fileName : SYNC_FILES) {
                File src = new File(stage, fileName);
                if (src.isFile() && copyFileAtomic(src, new File(targetAppData, fileName))) {
                    restored++;
                }
            }
            return restored;
        } finally {
            deleteRecursive(stage);
        }
    }

    // ------------------------------------------------------------- SAF helpers

    private static DocumentFile findOrCreateDir(DocumentFile parent, String name) {
        DocumentFile existing = parent.findFile(name);
        if (existing != null && existing.isDirectory()) return existing;
        return parent.createDirectory(name);
    }

    private static int backupTreeToDoc(Context ctx, File srcDir, DocumentFile dstDir) throws IOException {
        File[] children = srcDir.listFiles();
        if (children == null) return 0;
        int count = 0;
        for (File child : children) {
            String name = child.getName();
            if (name.equals(".probe") || name.endsWith(".tmp")) continue;
            if (child.isDirectory()) {
                DocumentFile sub = findOrCreateDir(dstDir, name);
                if (sub != null) count += backupTreeToDoc(ctx, child, sub);
            } else if (child.isFile()) {
                if (copyFileToDocIfChanged(ctx, child, dstDir, name)) count++;
            }
        }
        return count;
    }

    private static boolean copyFileToDocIfChanged(Context ctx, File src, DocumentFile parentDir, String name)
            throws IOException {
        DocumentFile existing = parentDir.findFile(name);
        if (existing != null && existing.isFile()
                && existing.length() == src.length()
                && Math.abs(existing.lastModified() - src.lastModified()) < 5000L) {
            return false;
        }
        DocumentFile target = existing;
        if (target == null || !target.isFile()) {
            target = parentDir.createFile("application/octet-stream", name);
        }
        if (target == null) return false;
        try (FileInputStream in = new FileInputStream(src);
             OutputStream out = ctx.getContentResolver().openOutputStream(target.getUri(), "wt")) {
            if (out == null) return false;
            pumpStream(in, out);
        }
        return true;
    }

    private static int restoreDocTree(Context ctx, DocumentFile srcDir, File dstDir) throws IOException {
        if (!dstDir.isDirectory() && !dstDir.mkdirs()) {
            throw new IOException("mkdir failed: " + dstDir);
        }
        int count = 0;
        for (DocumentFile child : srcDir.listFiles()) {
            String name = child.getName();
            if (name == null || name.equals(".probe") || name.endsWith(".tmp")) continue;
            File dstChild = new File(dstDir, name);
            if (child.isDirectory()) {
                count += restoreDocTree(ctx, child, dstChild);
            } else if (child.isFile()) {
                if (copyDocToFileAtomic(ctx, child, dstChild)) count++;
            }
        }
        return count;
    }

    private static boolean copyDocToFileAtomic(Context ctx, DocumentFile src, File dst) throws IOException {
        File parent = dst.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new IOException("mkdir failed: " + parent);
        }
        File tmp = new File(parent, dst.getName() + ".tmp");
        try (InputStream in = ctx.getContentResolver().openInputStream(src.getUri());
             FileOutputStream out = new FileOutputStream(tmp)) {
            if (in == null) return false;
            pumpStream(in, out);
            out.flush();
        } catch (IOException e) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw e;
        }
        if (!tmp.renameTo(dst)) {
            //noinspection ResultOfMethodCallIgnored
            dst.delete();
            if (!tmp.renameTo(dst)) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
                throw new IOException("rename failed: " + dst);
            }
        }
        return true;
    }

    // ------------------------------------------------------------- Local helpers

    private static void pumpStream(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[32768];
        int n;
        while ((n = in.read(buf)) >= 0) {
            if (n > 0) out.write(buf, 0, n);
        }
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) {
                for (File k : kids) deleteRecursive(k);
            }
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    private static boolean hasAnyFiles(File dir) {
        if (dir == null || !dir.isDirectory()) return false;
        File[] list = dir.listFiles();
        return list != null && list.length > 0;
    }

    private static int copyTreeIncremental(File srcDir, File dstDir) throws IOException {
        if (!dstDir.isDirectory() && !dstDir.mkdirs()) {
            throw new IOException("mkdir failed: " + dstDir);
        }
        File[] children = srcDir.listFiles();
        if (children == null) return 0;
        int count = 0;
        for (File child : children) {
            String name = child.getName();
            if (name.equals(".probe") || name.endsWith(".tmp")) continue;
            File dstChild = new File(dstDir, name);
            if (child.isDirectory()) {
                count += copyTreeIncremental(child, dstChild);
            } else if (child.isFile()) {
                if (copyFileIfChanged(child, dstChild)) count++;
            }
        }
        return count;
    }

    private static boolean copyFileIfChanged(File src, File dst) throws IOException {
        if (dst.isFile()
                && dst.length() == src.length()
                && Math.abs(dst.lastModified() - src.lastModified()) < 2000L) {
            return false;
        }
        return copyFileAtomic(src, dst);
    }

    private static boolean copyFileAtomic(File src, File dst) throws IOException {
        File parent = dst.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new IOException("mkdir failed: " + parent);
        }
        File tmp = new File(parent, dst.getName() + ".tmp");
        try (FileInputStream in = new FileInputStream(src);
             FileOutputStream out = new FileOutputStream(tmp)) {
            pumpStream(in, out);
            out.flush();
        } catch (IOException e) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw e;
        }
        //noinspection ResultOfMethodCallIgnored
        tmp.setLastModified(src.lastModified());
        if (!tmp.renameTo(dst)) {
            //noinspection ResultOfMethodCallIgnored
            dst.delete();
            if (!tmp.renameTo(dst)) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
                throw new IOException("rename failed: " + dst);
            }
        }
        return true;
    }
}
