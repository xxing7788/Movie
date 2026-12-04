package com.pilipala.emby;

import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.concurrent.*;

/** Dialog-owned callback; workers/deadlines only weakly reference this owner.
 * Inputs belong to the Callable, never a View/Activity. No credential logging. */
public final class AccountTask<T> {
    public interface Ui { boolean post(Runnable action); void remove(Runnable action); }
    public interface Guard { boolean active(); }
    public interface Callback<T> { void complete(T value, Exception error); }
    private static final ThreadPoolExecutor WORK = new ThreadPoolExecutor(2, 2, 30,
            TimeUnit.SECONDS, new ArrayBlockingQueue<Runnable>(4), RequestCancellation.threads("account-connect"),
            new ThreadPoolExecutor.AbortPolicy());
    private static final ScheduledThreadPoolExecutor CLOCK = new ScheduledThreadPoolExecutor(1,
            RequestCancellation.threads("account-deadline"));
    static { WORK.allowCoreThreadTimeOut(true); CLOCK.setKeepAliveTime(30, TimeUnit.SECONDS); CLOCK.allowCoreThreadTimeOut(true); }
    private final Ui ui;
    private final ExecutorService executor;
    private final long timeoutMillis;
    private Guard guard;
    private Callback<T> callback;
    private Attempt<T> current;
    private boolean closed;
    public AccountTask(Ui ui, Guard guard, Callback<T> callback) { this(ui, guard, callback, WORK, 35000); }
    // Injectable execution for deterministic local checks; normal callers use defaults.
    public AccountTask(Ui ui, Guard guard, Callback<T> callback, ExecutorService executor, long timeoutMillis) {
        if (ui == null || guard == null || callback == null || executor == null || timeoutMillis < 1)
            throw new IllegalArgumentException("Account task dependencies required");
        this.ui = ui; this.guard = guard; this.callback = callback;
        this.executor = executor; this.timeoutMillis = timeoutMillis;
    }
    private boolean allowed() {
        try { return !closed && guard != null && guard.active(); }
        catch (RuntimeException invalid) { return false; }
    }
    public synchronized boolean start(final Callable<T> work) {
        if (!allowed()) { close(); return false; }
        if (current != null) return false;
        final Attempt<T> attempt = new Attempt<T>(this, ui, executor);
        attempt.prepare(work);
        current = attempt;
        attempt.schedule(timeoutMillis);
        try { executor.execute(attempt.task); }
        catch (RejectedExecutionException busy) {
            attempt.stopWork();
            publish(attempt, null, new IOException("连接任务繁忙，请稍后重试"));
        }
        return true;
    }
    private synchronized void publish(Attempt<T> attempt, T value, Exception error) {
        if (current != attempt || closed || attempt.queued) return;
        attempt.queued = true; attempt.value = value; attempt.error = error;
        attempt.cancelDeadline();
        boolean posted;
        try { posted = ui.post(attempt.delivery); }
        catch (RuntimeException rejected) { posted = false; }
        if (!posted) close();
    }
    private synchronized void deliver(Attempt<T> attempt) {
        if (current != attempt) return;
        if (!allowed()) { close(); return; }
        T value = attempt.value; Exception error = attempt.error;
        current = null; attempt.release();
        callback.complete(value, error);
    }
    public synchronized void close() {
        if (closed) return;
        closed = true; guard = null; callback = null;
        Attempt<T> attempt = current; current = null;
        if (attempt != null) { attempt.release(); attempt.stopWork(); }
    }
    public synchronized boolean busy() { return current != null; }
    private static final class Attempt<T> {
        final WeakReference<AccountTask<T>> owner;
        final Ui ui;
        final ExecutorService executor;
        final RequestCancellation.Scope scope = new RequestCancellation.Scope();
        final Runnable delivery;
        FutureTask<Void> task;
        ScheduledFuture<?> deadline;
        T value;
        Exception error;
        boolean queued;
        Attempt(AccountTask<T> owner, Ui ui, ExecutorService executor) {
            this.owner = new WeakReference<AccountTask<T>>(owner); this.ui = ui; this.executor = executor;
            delivery = new Runnable() {
                public void run() { AccountTask<T> active = Attempt.this.owner.get(); if (active != null) active.deliver(Attempt.this); }
            };
        }
        void prepare(final Callable<T> work) {
            task = new FutureTask<Void>(new Callable<Void>() {
                public Void call() {
                    T result = null; Exception error = null;
                    try { result = scope.call(work); RequestCancellation.check(); }
                    catch (Exception failed) { error = failed; }
                    finish(result, error); return null;
                }
            });
        }
        void schedule(long timeoutMillis) {
            deadline = CLOCK.schedule(new Runnable() { public void run() { timeout(); } }, timeoutMillis, TimeUnit.MILLISECONDS);
        }
        void finish(T value, Exception error) {
            AccountTask<T> active = owner.get(); if (active != null) active.publish(this, value, error);
        }
        void timeout() {
            AccountTask<T> active = owner.get();
            if (active == null) { stopWork(); return; }
            synchronized (active) {
                if (active.current != this || queued) return;
                // Publish timeout before interrupting, so the cancellation exception cannot win.
                active.publish(this, null, new IOException("连接超时，请稍后重试"));
                stopWork();
            }
        }
        void cancelDeadline() {
            if (deadline != null) {
                deadline.cancel(false);
                if (deadline instanceof Runnable) CLOCK.remove((Runnable) deadline);
                deadline = null;
            }
        }
        void release() { cancelDeadline(); ui.remove(delivery); value = null; error = null; owner.clear(); }
        void stopWork() {
            scope.cancel();
            if (task != null) { task.cancel(true); if (executor instanceof ThreadPoolExecutor) ((ThreadPoolExecutor) executor).remove(task); }
        }
    }
}
