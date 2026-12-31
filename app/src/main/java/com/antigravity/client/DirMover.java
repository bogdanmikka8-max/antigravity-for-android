package com.antigravity.client;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;

/**
* Pure-JVM directory merge-move used by ScratchRedirect (kept free of
 * Android imports so it can be unit-tested on the desktop with plain
 * javac/java). Moves the whole tree from src into dst:
 *
* - dst missing          -> plain move (rename when possible, else copy)
 * - dir exists in both   -> merge recursively
 * - file exists in both  -> the newer version wins (identical = skip)
 * - symlinks             -> recreated at dst, never followed
 *
* The move is resumable: a retry over a half-moved tree recognizes the
 * already-copied files (same size + mtime) and just deletes the sources.
 * On success src no longer exists. Returns null on success or a
 * human-readable error.
 */
public final class DirMover {

    private DirMover() {}

    public static String mergeMove(File src, File dst) {
        try {
            if (!src.exists()) return null; // nothing to move

            // Guard: src and dst must not be the same directory — directly
            // or through a symlink (e.g. dst is a link pointing at src).
            // Otherwise the "identical files" check below passes on the very
            // same inodes and deletes every file in the tree.
            if (src.getCanonicalPath().equals(dst.getCanonicalPath())) {
                return "исходник и назначение совпадают: " + src;
            }

            if (Files.isSymbolicLink(src.toPath())) {
                if (dst.exists()) {         // dst wins, drop the link
                    Files.deleteIfExists(src.toPath());
                } else {
                    ensureParent(dst);
                    Files.createSymbolicLink(dst.toPath(),
                            Files.readSymbolicLink(src.toPath()));
                    Files.deleteIfExists(src.toPath());
                }
                return null;
            }

            if (src.isDirectory()) {
                File[] kids = src.listFiles();
                if (kids == null) return "не читается: " + src;
                //noinspection ResultOfMethodCallIgnored
                dst.mkdirs();
                for (File kid : kids) {
                    String err = mergeMove(kid, new File(dst, kid.getName()));
                    if (err != null) return err;
                }
                // every child has been moved away by now
                //noinspection ResultOfMethodCallIgnored
                src.delete();
                return null;
            }

            if (src.isFile()) {
                if (dst.isDirectory()) return "конфликт файла с папкой: " + dst;
                if (dst.isFile()) {
                    boolean identical = dst.length() == src.length()
                            && dst.lastModified() == src.lastModified();
                    boolean dstNewer = dst.lastModified() >= src.lastModified();
                    if (identical || dstNewer) {
                        Files.deleteIfExists(src.toPath());
                        return null;
                    }
                    // src is newer -> fall through and overwrite dst
                }
                ensureParent(dst);
                if (!src.renameTo(dst)) {           // cross-device: copy
                    copyFile(src, dst);
                    dst.setLastModified(src.lastModified());
                    Files.deleteIfExists(src.toPath());
                }
                return null;
            }
            return null; // special file (fifo/socket): skip
        } catch (IOException e) {
            return "перемещение не удалось: " + e.getMessage();
        }
    }

    private static void ensureParent(File f) throws IOException {
        File p = f.getParentFile();
        if (p != null && !p.isDirectory() && !p.mkdirs()) {
            throw new IOException("не создана папка " + p);
        }
    }

    private static void copyFile(File src, File dst) throws IOException {
        try (FileInputStream in = new FileInputStream(src);
             FileOutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
    }
}
