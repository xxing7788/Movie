package com.pilipala.marcomovie;

import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Reserved lossless disconnect lane, separate from optional business work.
 * Keep the existing two-worker limit and pending-close ownership; never reject
 * or discard a socket close to make a queue metric look bounded. Idle stacks
 * may retire only when no pending close remains. This is NOT a global FD cap.
 */
final class RequestCloseScheduler extends ThreadPoolExecutor {
    static final int WORKERS = 2;
    static final long IDLE_SECONDS = 30;
    RequestCloseScheduler() { this(IDLE_SECONDS, TimeUnit.SECONDS); }
    RequestCloseScheduler(long idle, TimeUnit unit) {
        super(WORKERS, WORKERS, idle, unit, new LinkedBlockingQueue<Runnable>(), threads());
        allowCoreThreadTimeOut(true);
    }
    private static ThreadFactory threads() {
        AtomicInteger ids = new AtomicInteger();
        return work -> {
            Thread thread = new Thread(work, "movie-request-close-" + ids.incrementAndGet());
            thread.setDaemon(true); return thread;
        };
    }
}
