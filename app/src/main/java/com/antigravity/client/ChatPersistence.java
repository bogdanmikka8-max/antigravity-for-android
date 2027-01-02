package com.antigravity.client;

import android.content.Context;
import android.os.Environment;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * Persists Antigravity chat history and artifacts in public storage
 * (/storage/emulated/0/Download/Antigravity/chats_backup) so chats survive
 * app uninstall and reinstall (e.g. rolling back or upgrading versions).
 *
 * Uses incremental copy instead of symlinking SQLite onto FUSE/sdcardfs,
 * avoiding WAL/mmap I/O errors while keeping backups fast and safe.
 */
public final class ChatPersistence {

    private static final String TAG = "ChatPersistence";
    private static final String PREFS = "chat_persistence";
    private static final String KEY_ENABLED = "enabled";
    private static final String APP_DATA_NAME = "antigravity-app";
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

    /** /storage/emulated/0/Download/Antigravity/chats_backup */
    public static File backupDir() {
        return new File(new File(
                Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_DOWNLOADS),
                "Antigravity"), "chats_backup");
    }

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

    static String statusSummary(Context ctx) {
        if (!isEnabled(ctx)) {
            return "Автосохранение выключено";
        }
        if (!ScratchRedirect.hasAccess(ctx)) {
            return "Нет доступа к памяти — выдайте разрешение в настройках";
        }
        File backup = backupDir();
        File conv = new File(backup, "conversations");
        int count = 0;
        long newest = 0L;
        if (conv.isDirectory()) {
            File[] files = conv.listFiles();
            if (files != null) {
                for (File f : files) {
                    if (!f.isFile()) continue;
                    String n = f.getName();
                    if (n.endsWith("-wal") || n.endsWith("-shm") || n.endsWith(".tmp")) continue;
                    count++;
                    if (f.lastModified() > newest) newest = f.lastModified();
                }
            }
        }
        long bytes = dirSize(backup);
        String sizeStr = bytes < 1024 * 1024
                ? String.format(java.util.Locale.US, "%.0f КБ", bytes / 1024.0)
                : String.format(java.util.Locale.US, "%.1f МБ", bytes / (1024.0 * 1024.0));
        String timeStr = newest > 0
                ? new java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
                        .format(new java.util.Date(newest))
                : "—";
        return "Активно · чатов: " + count + " · " + sizeStr + " · " + timeStr
                + "\nDownload/Antigravity/chats_backup";
    }

    private static long dirSize(File f) {
        if (f == null || !f.exists()) return 0L;
        if (f.isFile()) return f.length();
        long sum = 0L;
        File[] list = f.listFiles();
        if (list != null) {
            for (File c : list) sum += dirSize(c);
        }
        return sum;
    }

    /**
     * Restores chats from public backup into private app data if local
     * conversations are empty (fresh install after uninstall).
     * MUST be called before the engine starts.
     */
    static String restoreIfNeeded(Context ctx) {
        if (!isEnabled(ctx)) return "disabled";
        return restoreInternal(ctx, false);
    }

    /** Force-restores chats from public backup (triggered manually from Settings). */
    static String forceRestore(Context ctx) {
        return restoreInternal(ctx, true);
    }

    private static String restoreInternal(Context ctx, boolean overwrite) {
        synchronized (LOCK) {
            if (!ScratchRedirect.hasAccess(ctx)) {
                return "no-access";
            }
            File backup = backupDir();
            File backupConv = new File(backup, "conversations");
            if (!hasAnyFiles(backupConv)) {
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
                    // Remove stale SQLite WAL/SHM files before restoring so DB opens cleanly.
                    new File(appData, "conversation_summaries.db-wal").delete();
                    new File(appData, "conversation_summaries.db-shm").delete();
                }
                for (String dirName : SYNC_DIRS) {
                    File src = new File(backup, dirName);
                    if (src.isDirectory()) {
                        restored += copyTreeIncremental(src, new File(appData, dirName));
                    }
                }
                for (String fileName : SYNC_FILES) {
                    File src = new File(backup, fileName);
                    if (src.isFile()) {
                        if (copyFileAtomic(src, new File(appData, fileName))) {
                            restored++;
                        }
                    }
                }
                Log.i(TAG, "restored " + restored + " chat files from " + backup);
                return "ok: restored " + restored + " files";
            } catch (Exception e) {
                Log.w(TAG, "restore failed: " + e);
                return "error: " + e.getMessage();
            }
        }
    }

    /** Incrementally backs up local chat data to public Download/Antigravity/chats_backup. */
    static String backupNow(Context ctx) {
        synchronized (LOCK) {
            if (!ScratchRedirect.hasAccess(ctx)) {
                return "no-access";
            }
            File backup = backupDir();
            if (!ScratchRedirect.probeWritable(backup)) {
                return "not-writable";
            }
            File appData = appDataDir(ctx);
            File localConv = new File(appData, "conversations");
            if (!hasAnyFiles(localConv)) {
                return "nothing-to-backup";
            }
            int copied = 0;
            try {
                for (String dirName : SYNC_DIRS) {
                    File src = new File(appData, dirName);
                    if (src.isDirectory()) {
                        copied += copyTreeIncremental(src, new File(backup, dirName));
                    }
                }
                for (String fileName : SYNC_FILES) {
                    File src = new File(appData, fileName);
                    if (src.isFile()) {
                        if (copyFileAtomic(src, new File(backup, fileName))) {
                            copied++;
                        }
                    }
                }
                if (copied > 0) {
                    Log.i(TAG, "backed up " + copied + " updated chat files");
                }
                return "ok: " + copied + " updated";
            } catch (Exception e) {
                Log.w(TAG, "backup failed: " + e);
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
                if (isEnabled(appCtx)) {
                    backupNow(appCtx);
                }
            } catch (Throwable t) {
                Log.w(TAG, "periodic backup error: " + t);
            }
        }, 30, 60, TimeUnit.SECONDS);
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

    /** Exports all chats & artifacts into a portable timestamped .zip in Download/Antigravity. */
    static File exportChatsToZip(Context ctx) throws IOException {
        synchronized (LOCK) {
            if (!ScratchRedirect.hasAccess(ctx)) {
                throw new IOException("Нет доступа к памяти");
            }
            File appData = appDataDir(ctx);
            if (!hasAnyFiles(new File(appData, "conversations"))) {
                throw new IOException("Нет чатов для экспорта");
            }
            File outDir = new File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    "Antigravity");
            //noinspection ResultOfMethodCallIgnored
            outDir.mkdirs();
            String stamp = new java.text.SimpleDateFormat("yyyyMMdd-HHmm", java.util.Locale.US)
                    .format(new java.util.Date());
            File outZip = new File(outDir, "antigravity-chats-" + stamp + ".zip");
            int added = zipDirectoryTree(appData, outZip);
            if (added == 0) {
                throw new IOException("Архив оказался пуст");
            }
            return outZip;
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
        byte[] buf = new byte[32768];
        try (FileInputStream in = new FileInputStream(f)) {
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (n > 0) zos.write(buf, 0, n);
            }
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
                if (copyFileIfChanged(child, dstChild)) {
                    count++;
                }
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
        byte[] buf = new byte[32768];
        try (FileInputStream in = new FileInputStream(src);
             FileOutputStream out = new FileOutputStream(tmp)) {
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (n > 0) out.write(buf, 0, n);
            }
            out.flush();
        } catch (IOException e) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw e;
        }
        //noinspection ResultOfMethodCallIgnored
        tmp.setLastModified(src.lastModified());
        if (!tmp.renameTo(dst)) {
            // Fallback for filesystems where renameTo over existing file fails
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
