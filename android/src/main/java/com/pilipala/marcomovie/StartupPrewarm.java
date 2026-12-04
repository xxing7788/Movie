package com.pilipala.marcomovie;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;

/** Optional warmup, never credentials or foreground work. Control methods run on the UI thread. */
final class StartupPrewarm {
    static final long DELAY_MS = 750;

    interface Queue {
        void afterFrame(Runnable task);
        void later(Runnable task, long delayMs);
        void remove(Runnable task);
    }

    interface Permit { boolean allowed(); }

    private volatile int serial;
    private Queue queue;
    private Runnable frame, delayed;
    private Future<?> running;

    void schedule(Queue dispatch, ExecutorService executor, Permit permit, Runnable work) {
        cancel();
        queue = dispatch;
        final int ticket = serial;
        delayed = () -> {
            if (ticket != serial) return;
            frame = delayed = null;
            queue = null;
            if (!permit.allowed()) return;
            try {
                running = RequestScope.submit(executor, () -> {
                    if (ticket != serial) return;
                    try {
                        RequestScope.checkCurrent();
                        work.run();
                    } catch (java.io.InterruptedIOException cancelled) {
                        // Optional speculation has no error UI or retry loop.
                    }
                });
            } catch (RejectedExecutionException closed) { /* Activity has finished. */ }
        };
        frame = () -> {
            if (ticket != serial) return;
            frame = null;
            if (!permit.allowed()) {
                delayed = null;
                queue = null;
                return;
            }
            dispatch.later(delayed, DELAY_MS);
        };
        dispatch.afterFrame(frame);
    }

    void cancel() {
        serial++;
        if (queue != null) {
            if (frame != null) queue.remove(frame);
            if (delayed != null) queue.remove(delayed);
        }
        queue = null;
        frame = delayed = null;
        if (running != null) running.cancel(true);
        running = null;
    }
}
