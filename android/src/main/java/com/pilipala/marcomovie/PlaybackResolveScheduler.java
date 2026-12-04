package com.pilipala.marcomovie;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Process-shared resolution only. Never borrows the UI or native-init lane.
 * Ignoring cancellation cannot create an unbounded number of plugin threads;
 * admission failure is reported by the playback UI, never CallerRuns/discard.
 */
final class PlaybackResolveScheduler extends ThreadPoolExecutor {
    static final int WORKERS = 4, QUEUED = 8;
    static final long IDLE_SECONDS = 30;

    PlaybackResolveScheduler() { this(WORKERS, QUEUED, IDLE_SECONDS, TimeUnit.SECONDS); }

    PlaybackResolveScheduler(int workers, int queued, long idle, TimeUnit unit) {
        super(workers, workers, idle, unit, new ArrayBlockingQueue<Runnable>(queued),
                threads(), new AbortPolicy());
        allowCoreThreadTimeOut(true);
    }

    private static ThreadFactory threads() {
        AtomicInteger sequence = new AtomicInteger();
        return work -> {
            Thread thread = new Thread(work, "player-resolve-" + sequence.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
    }
}
