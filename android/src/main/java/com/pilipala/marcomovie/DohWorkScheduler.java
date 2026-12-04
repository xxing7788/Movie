package com.pilipala.marcomovie;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Separate process-wide DoH budget; never borrows the playback/UI/close lane. */
final class DohWorkScheduler extends ThreadPoolExecutor {
    static final int WORKERS = 4, QUEUED = 32;
    static final long IDLE_SECONDS = 30;
    DohWorkScheduler() { this(WORKERS, QUEUED, IDLE_SECONDS, TimeUnit.SECONDS); }
    DohWorkScheduler(int workers, int queued, long idle, TimeUnit unit) {
        super(workers, workers, idle, unit, new ArrayBlockingQueue<Runnable>(queued), threads(), new AbortPolicy());
        allowCoreThreadTimeOut(true);
    }
    private static ThreadFactory threads() {
        AtomicInteger ids = new AtomicInteger();
        return task -> {
            Thread thread = new Thread(task, "cms-doh-" + ids.incrementAndGet());
            thread.setDaemon(true); return thread;
        };
    }
}
