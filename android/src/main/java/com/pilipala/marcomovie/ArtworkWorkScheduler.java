package com.pilipala.marcomovie;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/** Optional HD lookup/composition only; never block UI or steal playback slots. */
final class ArtworkWorkScheduler extends ThreadPoolExecutor {
    static final int WORKERS = 4, QUEUED = 32;
    ArtworkWorkScheduler() { this(WORKERS, QUEUED, 30, TimeUnit.SECONDS); }
    ArtworkWorkScheduler(int workers, int queued, long idle, TimeUnit unit) {
        super(workers, workers, idle, unit, new ArrayBlockingQueue<Runnable>(queued), threads(), new AbortPolicy());
        allowCoreThreadTimeOut(true);
    }
    private static ThreadFactory threads() {
        AtomicInteger ids = new AtomicInteger();
        return work -> { Thread t = new Thread(work, "immersive-hd-backdrop-" + ids.incrementAndGet()); t.setDaemon(true); return t; };
    }
}
