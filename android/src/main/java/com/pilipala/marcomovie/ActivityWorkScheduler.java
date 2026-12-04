package com.pilipala.marcomovie;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Activity-owned work only; search, native engines and playback keep their isolated budgets. */
final class ActivityWorkScheduler implements AutoCloseable {
    static final long IDLE_SECONDS = 30;
    final OwnedPool worker, details, artwork, phonetic;

    ActivityWorkScheduler(Runnable backgroundThreadSetup) {
        this(IDLE_SECONDS, TimeUnit.SECONDS, backgroundThreadSetup);
    }

    ActivityWorkScheduler(long idle, TimeUnit unit, Runnable backgroundThreadSetup) {
        // Keep existing concurrency until actual device measurements justify tuning it.
        worker = new OwnedPool("page", 4, idle, unit, null);
        details = new OwnedPool("detail", 4, idle, unit, null);
        artwork = new OwnedPool("artwork", 8, idle, unit, backgroundThreadSetup);
        phonetic = new OwnedPool("phonetic", 1, idle, unit, backgroundThreadSetup);
    }

    @Override
    public void close() {
        // Publish closure for every domain before invoking cancellation callbacks.
        List<Runnable> tasks = new ArrayList<>();
        for (OwnedPool pool : pools()) tasks.addAll(pool.beginClose());
        for (Runnable task : tasks) cancel(task);
        for (OwnedPool pool : pools()) pool.shutdownNow();
    }

    private OwnedPool[] pools() { return new OwnedPool[] {worker, details, artwork, phonetic}; }

    private static void cancel(Runnable task) {
        if (task instanceof Future<?>) ((Future<?>) task).cancel(true);
    }

    static final class OwnedPool extends ThreadPoolExecutor {
        private final Object admission = new Object();
        private final Set<OwnedTask> owned =
                Collections.newSetFromMap(new IdentityHashMap<OwnedTask, Boolean>());
        private boolean closed;

        private final class OwnedTask implements Runnable {
            final Runnable task;
            OwnedTask(Runnable task) { this.task = task; }
            public void run() {
                boolean skip;
                synchronized (admission) { skip = closed; }
                // Canceling an active request may unblock the worker. Do not let it
                // drain queued work before shutdownNow has reached this pool.
                if (skip) { cancel(task); return; }
                task.run();
            }
        }

        OwnedPool(String role, int capacity, long idle, TimeUnit unit, Runnable threadSetup) {
            super(capacity, capacity, idle, unit, new LinkedBlockingQueue<Runnable>(),
                    factory(role, threadSetup));
            allowCoreThreadTimeOut(true);
        }

        private static java.util.concurrent.ThreadFactory factory(String role, Runnable setup) {
            AtomicInteger ids = new AtomicInteger();
            return task -> new Thread(() -> {
                if (setup != null) {
                    try { setup.run(); }
                    catch (RuntimeException ignored) { /* Priority is optional, not task delivery. */ }
                }
                task.run();
            }, "movie-" + role + "-" + ids.incrementAndGet());
        }

        @Override
        public void execute(Runnable task) {
            if (task == null) throw new NullPointerException("task");
            try {
                synchronized (admission) {
                    if (closed) throw new RejectedExecutionException("Activity work closed");
                    OwnedTask tracked = new OwnedTask(task);
                    owned.add(tracked);
                    try { super.execute(tracked); }
                    catch (RuntimeException failure) {
                        owned.remove(tracked);
                        throw failure;
                    }
                }
            } catch (RuntimeException failure) {
                cancel(task);
                throw failure;
            }
        }

        @Override
        protected void afterExecute(Runnable task, Throwable error) {
            synchronized (admission) { owned.remove(task); }
            super.afterExecute(task, error);
        }

        @Override
        public void purge() {
            synchronized (admission) {
                java.util.Iterator<OwnedTask> it = owned.iterator();
                while (it.hasNext()) {
                    OwnedTask tracked = it.next();
                    if (tracked.task instanceof Future<?> && ((Future<?>) tracked.task).isDone()) {
                        getQueue().remove(tracked);
                        it.remove();
                    }
                }
            }
        }

        List<Runnable> beginClose() {
            synchronized (admission) {
                closed = true;
                List<Runnable> result = new ArrayList<>();
                for (OwnedTask task : owned) result.add(task.task);
                return result;
            }
        }

        @Override
        public List<Runnable> shutdownNow() {
            for (Runnable task : beginClose()) cancel(task);
            List<Runnable> queued = super.shutdownNow(), original = new ArrayList<>();
            synchronized (admission) {
                for (Runnable task : queued) {
                    OwnedTask tracked = (OwnedTask) task;
                    original.add(tracked.task);
                    owned.remove(tracked);
                }
            }
            for (Runnable task : original) cancel(task);
            return original;
        }

        int retainedTasks() { synchronized (admission) { return owned.size(); } }
    }
}
