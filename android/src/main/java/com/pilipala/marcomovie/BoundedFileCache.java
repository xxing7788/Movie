package com.pilipala.marcomovie;

import java.io.*;

/** Optional cache only: bounded reads and atomic publication, never partially visible files. */
final class BoundedFileCache {
    static byte[] read(File file, int limit, long ttlMs, long now) {
        if (file == null || !file.isFile() || file.length() <= 0 || file.length() > limit)
            return null;
        long age = now - file.lastModified();
        if (age < 0 || age > ttlMs) return null;
        try (InputStream in = new FileInputStream(file);
                ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int n;
            while ((n = in.read(buffer)) != -1) {
                RequestScope.checkCurrent();
                if (n > limit - out.size()) return null;
                out.write(buffer, 0, n);
            }
            return out.toByteArray();
        } catch (IOException unavailable) {
            return null;
        }
    }

    static boolean write(File file, byte[] bytes, int limit) {
        if (file == null || bytes == null || bytes.length == 0 || bytes.length > limit)
            return false;
        File pending = null;
        try {
            RequestScope.checkCurrent();
            File directory = file.getParentFile();
            if (directory == null) return false;
            if (!directory.isDirectory() && !directory.mkdirs()) return false;
            pending = File.createTempFile("cache-", ".tmp", directory);
            try (FileOutputStream out = new FileOutputStream(pending)) {
                out.write(bytes);
            }
            RequestScope.checkCurrent();
            if (pending.renameTo(file)) return true;
            // Android renames atomically. On Windows a cache miss during replacement is
            // acceptable; a visible partial JPEG/JSON is not. Never delete directories.
            if (!file.isFile() || !file.delete()) return false;
            return pending.renameTo(file);
        } catch (IOException unavailable) {
            return false;
        } finally {
            if (pending != null) pending.delete();
        }
    }
}
