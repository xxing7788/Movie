package com.pilipala.marcomovie;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** Real Java executors and cancellation scopes; no device, network or Android doubles. */
public final class ActivityWorkSchedulerChecks {
    private static int checks;
    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
        checks++;
    }

    interface Condition { boolean ready(); }
    private static boolean until(Condition condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
        while (!condition.ready() && System.nanoTime() < deadline) Thread.sleep(5);
        return condition.ready();
    }

    public static void main(String[] args) throws Exception {
        AtomicInteger prioritySetups = new AtomicInteger();
        ActivityWorkScheduler owner = new ActivityWorkScheduler(60, TimeUnit.MILLISECONDS,
                prioritySetups::incrementAndGet);
        ActivityWorkScheduler.OwnedPool[] pools = {owner.worker, owner.details, owner.artwork, owner.phonetic};
        try {
            int[] capacities = {4, 4, 8, 1};
            for (int i = 0; i < pools.length; i++) {
                ActivityWorkScheduler.OwnedPool pool = pools[i];
                check(pool.getPoolSize() == 0, "no eager threads " + i);
                check(pool.getCorePoolSize() == capacities[i] && pool.getMaximumPoolSize() == capacities[i],
                        "existing concurrency preserved " + i);
                check(pool.allowsCoreThreadTimeOut(), "idle core retirement enabled " + i);
                check(pool.submit(() -> Thread.currentThread().getName()).get(2, TimeUnit.SECONDS)
                        .startsWith("movie-"), "fixed diagnostic thread label " + i);
            }
            check(prioritySetups.get() == 2, "only artwork and phonetic get optional priority setup");
            check(until(() -> {
                for (ActivityWorkScheduler.OwnedPool pool : pools)
                    if (pool.getPoolSize() != 0) return false;
                return true;
            }), "all idle threads retire without closing owner");
            check(owner.worker.submit(() -> 42).get(2, TimeUnit.SECONDS) == 42,
                    "retired page workers restart on demand");
            check(until(() -> owner.worker.retainedTasks() == 0), "finished work no longer retained");
            CountDownLatch blocked = new CountDownLatch(1), started = new CountDownLatch(1);
            owner.phonetic.execute(() -> {
                started.countDown();
                try { blocked.await(); } catch (InterruptedException ignored) { }
            });
            check(started.await(2, TimeUnit.SECONDS), "serial worker occupied");
            AtomicInteger queuedRuns = new AtomicInteger(), cleaned = new AtomicInteger();
            Future<?> queued = RequestScope.submit(owner.phonetic, queuedRuns::incrementAndGet,
                    cleaned::incrementAndGet);
            queued.cancel(true);
            owner.phonetic.purge();
            check(cleaned.get() == 1 && owner.phonetic.getQueue().isEmpty(),
                    "queued cancellation cleans up and purge removes queue entry");
            check(owner.phonetic.retainedTasks() == 1, "purge retains only running task");
            blocked.countDown();
            check(until(() -> owner.phonetic.retainedTasks() == 0), "running record released");
            check(queuedRuns.get() == 0, "cancelled body never runs");
        } finally { owner.close(); }

        ActivityWorkScheduler closing = new ActivityWorkScheduler(null);
        CountDownLatch started = new CountDownLatch(1), release = new CountDownLatch(1);
        AtomicBoolean cancelledBeforeInterrupt = new AtomicBoolean(), crossPoolRejected = new AtomicBoolean();
        AtomicInteger cleanups = new AtomicInteger(), queuedRuns = new AtomicInteger();
        Future<?> running = RequestScope.submit(closing.phonetic, () -> {
            RequestScope scope = RequestScope.current();
            RequestScope.onCancel(() -> {
                try { closing.artwork.execute(() -> { }); }
                catch (RejectedExecutionException expected) { crossPoolRejected.set(true); }
            });
            started.countDown();
            try { release.await(); }
            catch (InterruptedException ignored) { cancelledBeforeInterrupt.set(scope.cancelled); }
        }, cleanups::incrementAndGet);
        List<Future<?>> queued = new ArrayList<>();
        try {
            check(started.await(2, TimeUnit.SECONDS), "running scope started");
            for (int i = 0; i < 12; i++) queued.add(RequestScope.submit(closing.phonetic,
                    queuedRuns::incrementAndGet, cleanups::incrementAndGet));
            for (int i = 0; i < 12; i++) closing.phonetic.execute(queuedRuns::incrementAndGet);
            closing.close();
            check(running.isCancelled(), "close cancels running future, not only its thread");
            check(until(cancelledBeforeInterrupt::get), "scope cancellation published before interrupt");
            check(crossPoolRejected.get(), "all domains closed before cancellation callback");
            for (Future<?> future : queued) check(future.isCancelled(), "shutdown cancels queued future");
            check(cleanups.get() == 13 && queuedRuns.get() == 0,
                    "every queued scope gets completion exactly once, no queued work executes");
            check(closing.phonetic.awaitTermination(2, TimeUnit.SECONDS), "pool terminates");
            check(closing.phonetic.retainedTasks() == 0, "shutdown releases admission records");
            closing.close();
            check(cleanups.get() == 13, "owner close is idempotent");
        } finally { release.countDown(); closing.close(); }

        ActivityWorkScheduler priorityFailure = new ActivityWorkScheduler(() -> {
            throw new SecurityException("synthetic priority denied");
        });
        try {
            check(priorityFailure.artwork.submit(() -> 7).get(2, TimeUnit.SECONDS) == 7,
                    "optional thread setup failure cannot lose tasks");
        } finally { priorityFailure.close(); }
        System.out.println("ALL PASS ActivityWorkSchedulerChecks: " + checks + "; local executors only");
    }
}
