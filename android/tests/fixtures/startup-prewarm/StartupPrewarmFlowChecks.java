package com.pilipala.marcomovie;

import java.util.concurrent.*;

/** Executes the actual Activity schedule method against small UI and engine-contract doubles. */
public final class StartupPrewarmFlowChecks {
    static int checks;
    static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
        checks++;
    }
    interface Change { void apply(MainActivity a); }
    static void invalid(Change change) throws Exception {
        MainActivity a = new MainActivity();
        try {
            a.scheduleStartupPrewarm(a.site);
            change.apply(a); a.root.frame();
            check(a.ui.timers.isEmpty() && a.opens.get() == 0, "ineligible Activity skips prewarm");
        } finally { a.startupPrewarm.cancel(); a.scheduler.close(); }
    }
    public static void main(String[] args) throws Exception {
        invalid(a -> a.finishing = true);
        invalid(a -> a.destroyed = true);
        invalid(a -> a.foreground = false);
        invalid(a -> a.reduced = true);
        invalid(a -> a.current.home = false);
        invalid(a -> a.appDialog = new Object());
        invalid(a -> a.playbackLoading = new Object());
        invalid(a -> a.pendingPlayerTransition = true);
        invalid(a -> a.prefs.selected = "other");
        invalid(a -> a.config = new Object());
        invalid(a -> a.privateMode = true);
        invalid(a -> a.engineEpoch++);

        MainActivity a = new MainActivity();
        try {
            a.scheduleStartupPrewarm(a.site);
            check(a.opens.get() == 0 && a.ui.timers.isEmpty(), "real Activity entry defers worker submission");
            a.root.frame(); a.ui.timer();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (a.opens.get() == 0 && System.nanoTime() < deadline) Thread.sleep(2);
            check(a.opens.get() == 1 && a.received != null, "real Activity work passes captured source context");

            a.scheduleStartupPrewarm(a.site);
            View originalRoot = a.root;
            a.root = new View(); a.startupPrewarm.cancel();
            check(originalRoot.frames.isEmpty(), "cancel removes callback from captured root, not replacement");
        } finally { a.startupPrewarm.cancel(); a.scheduler.close(); }

        a = new MainActivity();
        CountDownLatch started = new CountDownLatch(4), release = new CountDownLatch(1);
        final MainActivity target = a;
        try {
            for (int i = 0; i < 4; i++) a.worker.execute(() -> {
                started.countDown();
                try { release.await(); } catch (InterruptedException ignored) { }
            });
            check(started.await(2, TimeUnit.SECONDS), "worker capacity occupied before delayed dispatch");
            a.scheduleStartupPrewarm(a.site); a.root.frame(); a.ui.timer();
            CountDownLatch processed = new CountDownLatch(1);
            a.worker.execute(processed::countDown);
            synchronized (a) { a.config = new Object(); a.engineEpoch++; }
            release.countDown();
            check(processed.await(2, TimeUnit.SECONDS), "queued prewarm processed after config switch");
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (target.received == null && System.nanoTime() < deadline) Thread.sleep(2);
            check(a.opens.get() == 0 && target.received != null,
                    "captured context reaches engine even when configuration changes in worker queue");
        } finally { release.countDown(); a.startupPrewarm.cancel(); a.scheduler.close(); }
        System.out.println("ALL PASS StartupPrewarmFlowChecks: " + checks + "; extracted Activity method, UI/engine contract doubles");
    }
}
