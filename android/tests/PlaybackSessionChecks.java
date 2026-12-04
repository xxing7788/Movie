package com.pilipala.marcomovie;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

public final class PlaybackSessionChecks {
    static int checks;
    static void check(boolean value, String label) { if (!value) throw new AssertionError(label); checks++; }
    static final class Player { int released; }
    static final class Queue implements PlaybackSession.UiQueue {
        final java.util.Queue<Runnable> jobs = new ConcurrentLinkedQueue<>();
        boolean reject;
        public boolean post(Runnable action) { if (reject) return false; jobs.add(action); return true; }
        void drain() { Runnable action; while ((action = jobs.poll()) != null) action.run(); }
    }
    static PlaybackSession<Player> owner() { return new PlaybackSession<>(p -> p.released++, null); }
    public static void main(String[] args) throws Exception {
        PlaybackSession<Player> owner = owner(); Queue ui = new Queue();
        PlaybackSession<Player>.Token token = owner.begin(); Player pending = new Player();
        AtomicInteger attached = new AtomicInteger();
        token.publish(ui, pending, () -> true, attached::incrementAndGet);
        check(owner.ownedCount() == 1 && pending.released == 0, "session owns configured player before UI dispatch");
        owner.invalidate(); ui.jobs.clear();
        check(pending.released == 1 && owner.ownedCount() == 0 && attached.get() == 0,
                "dropping UI queue cannot orphan configured player");
        token.publish(ui, new Player(), () -> true, attached::incrementAndGet);
        check(ui.jobs.isEmpty() && attached.get() == 0, "closed token cannot publish a new candidate");

        token = owner.begin(); Player active = new Player();
        token.publish(ui, active, () -> true, attached::incrementAndGet); ui.drain();
        check(attached.get() == 1 && owner.ownedCount() == 1, "UI adoption transfers candidate to active ownership");
        owner.invalidate();
        check(active.released == 0, "invalidation does not release player before history read");
        check(owner.releaseOwned(active) && active.released == 1 && owner.ownedCount() == 0,
                "history owner releases active player exactly once");
        owner.releaseActive(); check(active.released == 1, "late active cleanup is idempotent");

        token = owner.begin(); Player duplicateCandidate = new Player(), first = new Player();
        token.publish(ui, first, () -> true, () -> { }); ui.drain();
        token.publish(ui, duplicateCandidate, () -> true, attached::incrementAndGet); ui.drain();
        check(first.released == 0 && duplicateCandidate.released == 1 && attached.get() == 1,
                "second candidate cannot replace an already adopted player");
        owner.invalidate(); owner.releaseActive(); check(first.released == 1, "orphaned UI alias can still be released by session");

        token = owner.begin(); Player rejected = new Player(); ui.reject = true;
        token.publish(ui, rejected, () -> true, attached::incrementAndGet);
        check(rejected.released == 1 && owner.ownedCount() == 0, "post(false) releases candidate"); ui.reject = false;
        Player failedPost = new Player(); boolean threw = false;
        try { token.publish(action -> { throw new IllegalStateException("synthetic dispatcher failure"); },
                failedPost, () -> true, () -> { }); } catch (IllegalStateException expected) { threw = true; }
        check(threw && failedPost.released == 1 && owner.ownedCount() == 0, "throwing dispatcher closes candidate and preserves failure");
        Player gated = new Player(); token.publish(ui, gated, () -> false, attached::incrementAndGet); ui.drain();
        check(gated.released == 1 && attached.get() == 1, "failed page/surface gate never adopts");
        Player failedAttach = new Player(); token.publish(ui, failedAttach, () -> true,
                () -> { throw new IllegalStateException("synthetic attach failure"); });
        threw = false; try { ui.drain(); } catch (IllegalStateException expected) { threw = true; }
        check(threw && failedAttach.released == 1 && owner.ownedCount() == 0, "failed attachment does not retain native ownership");

        Player stale = new Player(); token.publish(ui, stale, () -> true, attached::incrementAndGet);
        PlaybackSession<Player>.Token newer = owner.begin(); Player latest = new Player();
        newer.publish(ui, latest, () -> true, attached::incrementAndGet); ui.drain();
        check(stale.released == 1 && latest.released == 0 && attached.get() == 2, "stale queued callbacks cannot double-release or replace newest player");
        owner.invalidate(); owner.releaseActive();

        AtomicInteger failures = new AtomicInteger();
        PlaybackSession<Player> brokenRelease = new PlaybackSession<>(p -> { p.released++; throw new IllegalStateException("synthetic release failure"); }, e -> failures.incrementAndGet());
        PlaybackSession<Player>.Token broken = brokenRelease.begin();
        Player one = new Player(), two = new Player(); broken.publish(ui, one, () -> true, () -> { }); broken.publish(ui, two, () -> true, () -> { });
        brokenRelease.invalidate(); ui.drain();
        check(one.released == 1 && two.released == 1 && failures.get() == 2 && brokenRelease.ownedCount() == 0,
                "one failing backend release cannot block other cleanup");

        ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, new LinkedBlockingQueue<Runnable>());
        CountDownLatch occupied = new CountDownLatch(1), release = new CountDownLatch(1);
        executor.execute(() -> { occupied.countDown(); try { release.await(); } catch (InterruptedException ignored) { } });
        try {
            check(occupied.await(2, TimeUnit.SECONDS), "global initialization lane occupied");
            AtomicInteger runs = new AtomicInteger(); Future<?> last = null;
            for (int i = 0; i < 100; i++) {
                PlaybackSession<Player>.Token next = owner.begin();
                last = next.submit(executor, runs::incrementAndGet);
                owner.invalidate();
                check(last.isCancelled(), "queued obsolete initialization cancelled");
            }
            check(executor.getQueue().size() <= 1, "new submissions purge old cancelled initialization records");
            PlaybackSession<Player>.Token current = owner.begin();
            Future<?> valid = current.submit(executor, runs::incrementAndGet); release.countDown(); valid.get(2, TimeUnit.SECONDS);
            check(runs.get() == 1, "only current queued initialization executes");

            CountDownLatch started = new CountDownLatch(1), nativeReturn = new CountDownLatch(1), ended = new CountDownLatch(1);
            AtomicBoolean interrupted = new AtomicBoolean(); Player late = new Player();
            PlaybackSession<Player>.Token running = owner.begin();
            Future<?> inNative = running.submit(executor, () -> {
                started.countDown();
                try { nativeReturn.await(); } catch (InterruptedException unsafe) { interrupted.set(true); }
                running.publish(ui, late, () -> true, attached::incrementAndGet); ended.countDown();
            });
            check(started.await(2, TimeUnit.SECONDS), "native initialization stand-in started");
            owner.invalidate();
            check(!inNative.isCancelled(), "running native initialization is not force-cancelled");
            nativeReturn.countDown();
            check(ended.await(2, TimeUnit.SECONDS) && !interrupted.get() && late.released == 1,
                    "late initialized player released without interrupting native work");
        } finally { release.countDown(); owner.invalidate(); owner.releaseActive(); executor.shutdownNow(); }
        System.out.println("ALL PASS PlaybackSessionChecks: " + checks + "; local fake players and real executors only");
    }
}
