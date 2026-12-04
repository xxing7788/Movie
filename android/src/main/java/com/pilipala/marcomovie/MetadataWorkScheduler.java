package com.pilipala.marcomovie;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/** Public ratings/subject lookup only; separate from decoding, image work and UI. */
final class MetadataWorkScheduler extends ThreadPoolExecutor {
    static final int WORKERS = 4, QUEUED = 32;
    MetadataWorkScheduler() { this(WORKERS, QUEUED, 30, TimeUnit.SECONDS); }
    MetadataWorkScheduler(int workers, int queued, long idle, TimeUnit unit) {
        super(workers, workers, idle, unit, new ArrayBlockingQueue<Runnable>(queued), threads(), new AbortPolicy());
        allowCoreThreadTimeOut(true);
    }
    private static ThreadFactory threads() {
        AtomicInteger ids = new AtomicInteger();
        return work -> { Thread t = new Thread(work, "media-ratings-resolver-" + ids.incrementAndGet()); t.setDaemon(true); return t; };
    }
    @Override protected void afterExecute(Runnable task, Throwable failure) {
        super.afterExecute(task, failure);
        if (task instanceof Future<?> && ((Future<?>) task).isDone()) try { ((Future<?>) task).get(); }
        catch (ExecutionException error) { if (error.getCause() instanceof Error) throw (Error) error.getCause(); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        catch (CancellationException ignored) { }
    }
}
