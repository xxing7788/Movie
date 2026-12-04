package com.pilipala.marcomovie;

import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Optional poster cache only. Bounded periodic maintenance never visits user-data folders. */
final class PosterDiskCache {
    static final long MAX_BYTES = 64L * 1024 * 1024;
    static final int MAX_FILES = 384, MAX_FILE_BYTES = 8 * 1024 * 1024;
    static final long TTL_MS = TimeUnit.DAYS.toMillis(7);
    private static final long SWEEP_INTERVAL_NS = TimeUnit.MINUTES.toNanos(5);
    private static final java.util.concurrent.locks.ReentrantLock PUBLISH_LOCK = new java.util.concurrent.locks.ReentrantLock();
    private static final Map<String, PosterDiskCache> INSTANCES = new LinkedHashMap<>(4, .75f, true);
    private static final ThreadPoolExecutor MAINTENANCE = createExecutor();
    private static ThreadPoolExecutor createExecutor() {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(0, 1, 30, TimeUnit.SECONDS,
                new ArrayBlockingQueue<Runnable>(1), r -> {
                    Thread t = new Thread(r, "poster-cache-maintenance"); t.setDaemon(true); return t;
                });
        return pool;
    }
    static synchronized PosterDiskCache forDirectory(File directory) {
        String key = directory.getAbsolutePath();
        PosterDiskCache cache = INSTANCES.get(key);
        if (cache == null) {
            cache = new PosterDiskCache(directory, MAX_BYTES, MAX_FILES, TTL_MS);
            INSTANCES.put(key, cache);
            while (INSTANCES.size() > 4) INSTANCES.remove(INSTANCES.keySet().iterator().next());
        }
        return cache;
    }
    final File directory;
    final long maxBytes, ttlMs;
    final int maxFiles;
    final boolean automaticMaintenance;
    private final AtomicBoolean queued = new AtomicBoolean();
    private final AtomicInteger writes = new AtomicInteger();
    private volatile long lastSweepNs = -1;

    PosterDiskCache(File directory, long maxBytes, int maxFiles, long ttlMs) {
        this(directory, maxBytes, maxFiles, ttlMs, true);
    }
    PosterDiskCache(File directory, long maxBytes, int maxFiles, long ttlMs, boolean automatic) {
        this.directory = directory; this.maxBytes = maxBytes; this.maxFiles = maxFiles; this.ttlMs = ttlMs;
        automaticMaintenance = automatic;
    }
    byte[] read(File file) {
        if (!owned(file, false)) return null;
        requestMaintenance(false);
        byte[] value = BoundedFileCache.read(file, MAX_FILE_BYTES, ttlMs, System.currentTimeMillis());
        return value != null && value.length > 128 ? value : null;
    }
    boolean write(File file, byte[] bytes) {
        if (!owned(file, false)) return false;
        // A cache sweep must never hold up a visible poster's decode/display path.
        if (!PUBLISH_LOCK.tryLock()) return false;
        boolean published;
        try { published = BoundedFileCache.write(file, bytes, MAX_FILE_BYTES); }
        finally { PUBLISH_LOCK.unlock(); }
        if (published) requestMaintenance(true);
        return published;
    }
    void requestMaintenance(boolean wrote) {
        if (!automaticMaintenance) return;
        if (wrote) writes.incrementAndGet();
        long now = System.nanoTime(), last = lastSweepNs;
        if (last >= 0 && now - last < SWEEP_INTERVAL_NS && writes.get() < 16) return;
        if (!queued.compareAndSet(false, true)) return;
        try {
            MAINTENANCE.execute(() -> {
                writes.getAndSet(0);
                try { trim(System.currentTimeMillis()); }
                catch (RuntimeException unavailable) { /* Optional maintenance cannot crash the app. */ }
                catch (OutOfMemoryError insufficient) { /* A cache sweep may be abandoned under memory pressure. */ }
                finally {
                    lastSweepNs = System.nanoTime(); queued.set(false);
                    if (writes.get() >= 16) requestMaintenance(false);
                }
            });
        } catch (RejectedExecutionException busy) { queued.set(false); }
    }
    private boolean owned(File file, boolean temporary) {
        if (file == null) return false;
        String name = file.getName();
        boolean recognized = name.matches("[a-f0-9]{32}\\.img")
                || temporary && name.matches("cache-[A-Za-z0-9_-]+\\.tmp");
        if (!recognized) return false;
        try {
            return directory.getCanonicalFile().equals(file.getCanonicalFile().getParentFile());
        } catch (IOException | SecurityException unavailable) { return false; }
    }
    static final class Entry {
        final File file; final long length, modified;
        Entry(File file) { this.file = file; length = file.length(); modified = file.lastModified(); }
    }
    static final class Stats {
        int remainingFiles, deletedFiles; long remainingBytes, deletedBytes;
    }
    /** Worker-only; publication and deletion share a lock so a replacement cannot be pruned stale. */
    Stats trim(long now) {
        PUBLISH_LOCK.lock();
        try { return trimLocked(now); }
        finally { PUBLISH_LOCK.unlock(); }
    }
    private Stats trimLocked(long now) {
        Stats result = new Stats(); File[] files = directory.listFiles();
        if (files == null) return result;
        List<Entry> retained = new ArrayList<>();
        for (File file : files) {
            if (!file.isFile() || !owned(file, true)) continue;
            Entry entry = new Entry(file); long age = now - entry.modified;
            if (file.getName().endsWith(".tmp")) {
                // Do not touch active atomic writes; only orphaned day-old temporary files.
                if (age > TimeUnit.DAYS.toMillis(1)) delete(entry, result);
                continue;
            }
            if (entry.length <= 0 || entry.length > MAX_FILE_BYTES || age > ttlMs) {
                if (delete(entry, result)) continue;
            }
            retained.add(entry); result.remainingFiles++; result.remainingBytes += entry.length;
        }
        Collections.sort(retained, (a, b) -> Long.compare(a.modified, b.modified));
        for (Entry entry : retained) {
            if (result.remainingFiles <= maxFiles && result.remainingBytes <= maxBytes) break;
            if (delete(entry, result)) {
                result.remainingFiles--; result.remainingBytes -= entry.length;
            }
        }
        return result;
    }
    private boolean delete(Entry entry, Stats result) {
            if (!entry.file.isFile() || !owned(entry.file, true)
                    || entry.file.length() != entry.length || entry.file.lastModified() != entry.modified)
                return false;
            if (!entry.file.delete()) return false;
            result.deletedFiles++; result.deletedBytes += entry.length; return true;
    }
}
