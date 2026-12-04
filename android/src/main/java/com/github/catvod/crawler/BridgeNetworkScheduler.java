package com.github.catvod.crawler;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/** A distinct finite host ABI lane; no CallerRuns, UI or playback worker reuse. */
final class BridgeNetworkScheduler extends ThreadPoolExecutor {
    BridgeNetworkScheduler(int workers, int queued, String name) {
        super(workers, workers, 30, TimeUnit.SECONDS,
                new ArrayBlockingQueue<Runnable>(queued), threads(name), new AbortPolicy());
        allowCoreThreadTimeOut(true);
    }
    private static ThreadFactory threads(String name) {
        AtomicInteger ids = new AtomicInteger();
        return task -> { Thread t = new Thread(task, name + "-" + ids.incrementAndGet()); t.setDaemon(true); return t; };
    }
}
