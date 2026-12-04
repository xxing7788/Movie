package com.pilipala.marcomovie;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

public final class StartupPrewarmChecks {
    private static int checks;
    static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
        checks++;
    }

    static final class Queue implements StartupPrewarm.Queue {
        final List<Runnable> frames = new ArrayList<>(), timers = new ArrayList<>();
        long delay;
        public void afterFrame(Runnable task) { frames.add(task); }
        public void later(Runnable task, long delayMs) { timers.add(task); delay = delayMs; }
        public void remove(Runnable task) { frames.remove(task); timers.remove(task); }
        void frame() { frames.remove(0).run(); }
        void timer() { timers.remove(0).run(); }
    }

    public static void main(String[] args) throws Exception {
        ActivityWorkScheduler scheduler = new ActivityWorkScheduler(null);
        StartupPrewarm warmup = new StartupPrewarm();
        Queue queue = new Queue();
        AtomicBoolean allowed = new AtomicBoolean(true);
        AtomicInteger executed = new AtomicInteger();
        try {
            warmup.schedule(queue, scheduler.worker, allowed::get, executed::incrementAndGet);
            check(executed.get() == 0 && scheduler.worker.getTaskCount() == 0,
                    "startup schedules no worker before frame callback");
            queue.frame();
            check(executed.get() == 0 && queue.delay == StartupPrewarm.DELAY_MS,
                    "warmup deferred after first frame opportunity");
            queue.timer();
            scheduler.worker.submit(() -> { }).get(2, TimeUnit.SECONDS);
            check(waitFor(executed, 1), "valid warmup runs once");

            warmup.schedule(queue, scheduler.worker, allowed::get, executed::incrementAndGet);
            Runnable oldFrame = queue.frames.get(0);
            warmup.cancel(); oldFrame.run();
            check(queue.frames.isEmpty() && queue.timers.isEmpty(), "cancel removes frame and stale callback is inert");

            warmup.schedule(queue, scheduler.worker, allowed::get, executed::incrementAndGet);
            queue.frame(); Runnable oldTimer = queue.timers.get(0);
            warmup.cancel(); oldTimer.run();
            check(queue.timers.isEmpty() && executed.get() == 1,
                    "cancel removes delay and stale timer cannot dispatch");

            allowed.set(false);
            warmup.schedule(queue, scheduler.worker, allowed::get, executed::incrementAndGet);
            queue.frame();
            check(queue.timers.isEmpty(), "ineligible page does not schedule delay");
            allowed.set(true);
            warmup.schedule(queue, scheduler.worker, allowed::get, executed::incrementAndGet);
            queue.frame(); allowed.set(false); queue.timer();
            check(executed.get() == 1, "permit checked again at dispatch");

            allowed.set(true);
            CountDownLatch occupied = new CountDownLatch(1), release = new CountDownLatch(1);
            scheduler.phonetic.execute(() -> {
                occupied.countDown();
                try { release.await(); } catch (InterruptedException ignored) { }
            });
            try {
                check(occupied.await(2, TimeUnit.SECONDS), "serial executor occupied");
                warmup.schedule(queue, scheduler.phonetic, allowed::get, executed::incrementAndGet);
                queue.frame(); queue.timer(); warmup.cancel();
                scheduler.phonetic.purge();
                check(scheduler.phonetic.getQueue().isEmpty(), "navigation cancels queued warmup before it starts");
            } finally { release.countDown(); }

            CountDownLatch started = new CountDownLatch(1), stopped = new CountDownLatch(1);
            AtomicBoolean scopeCancelled = new AtomicBoolean();
            warmup.schedule(queue, scheduler.worker, allowed::get, () -> {
                RequestScope scope = RequestScope.current(); started.countDown();
                try { new CountDownLatch(1).await(); }
                catch (InterruptedException ignored) { scopeCancelled.set(scope.cancelled); }
                finally { stopped.countDown(); }
            });
            queue.frame(); queue.timer();
            check(started.await(2, TimeUnit.SECONDS), "warmup gets host cancellation scope");
            warmup.cancel();
            check(stopped.await(2, TimeUnit.SECONDS) && scopeCancelled.get(),
                    "stop cancels running warmup scope before interrupt");

            warmup.schedule(queue, scheduler.worker, allowed::get, () -> executed.addAndGet(100));
            Runnable superseded = queue.frames.get(0);
            warmup.schedule(queue, scheduler.worker, allowed::get, executed::incrementAndGet);
            superseded.run(); queue.frame(); queue.timer();
            check(waitFor(executed, 2), "replacement suppresses old warmup, runs new once");
            scheduler.close();
            warmup.schedule(queue, scheduler.worker, allowed::get, executed::incrementAndGet);
            queue.frame(); queue.timer();
            check(executed.get() == 2, "closed executor rejection stays optional");
        } finally { warmup.cancel(); scheduler.close(); }
        System.out.println("ALL PASS StartupPrewarmChecks: " + checks + "; deterministic queue, real worker scopes");
    }

    private static boolean waitFor(AtomicInteger counter, int expected) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (counter.get() < expected && System.nanoTime() < end) Thread.sleep(2);
        return counter.get() == expected;
    }
}
