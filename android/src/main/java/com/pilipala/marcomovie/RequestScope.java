package com.pilipala.marcomovie;

import java.io.InterruptedIOException;
import java.net.HttpURLConnection;
import java.util.Set;
import java.util.concurrent.*;

/** Cancellation reaches host-managed sockets, including requests made on the JS thread.
 * Third-party native networking is outside this scope and retains its own timeouts. */
final class RequestScope {
    private static final ThreadLocal<RequestScope> CURRENT = new ThreadLocal<>();
    private static final ThreadPoolExecutor CLOSER = new RequestCloseScheduler();
    final Set<HttpURLConnection> connections =
            java.util.Collections.newSetFromMap(
                    new ConcurrentHashMap<HttpURLConnection, Boolean>());
    final Set<Runnable> cancelListeners =
            java.util.Collections.newSetFromMap(new ConcurrentHashMap<Runnable, Boolean>());
    volatile boolean cancelled;

    static RequestScope current() {
        return CURRENT.get();
    }

    static void checkCurrent() throws InterruptedIOException {
        RequestScope scope = CURRENT.get();
        if (scope != null) scope.check();
        else if (Thread.currentThread().isInterrupted())
            throw new InterruptedIOException("Request cancelled");
    }

    static void onCancel(Runnable listener) {
        RequestScope scope = CURRENT.get();
        if (scope != null && listener != null) {
            scope.cancelListeners.add(listener);
            if (scope.cancelled && scope.cancelListeners.remove(listener)) {
                listener.run();
            }
        }
    }

    static void offCancel(Runnable listener) {
        RequestScope scope = CURRENT.get();
        if (scope != null && listener != null) {
            scope.cancelListeners.remove(listener);
        }
    }

    <T> T call(Callable<T> work) throws Exception {
        RequestScope previous = CURRENT.get();
        if (previous == null) {
            Thread.interrupted();
        }
        CURRENT.set(this);
        try {
            check();
            return work.call();
        } finally {
            if (previous == null) {
                CURRENT.remove();
                Thread.interrupted();
            } else {
                CURRENT.set(previous);
            }
        }
    }

    void check() throws InterruptedIOException {
        if (cancelled || Thread.currentThread().isInterrupted())
            throw new InterruptedIOException("Request cancelled");
    }

    static void attach(HttpURLConnection connection) throws InterruptedIOException {
        RequestScope scope = CURRENT.get();
        if (scope != null) {
            scope.check();
            scope.connections.add(connection);
            if (scope.cancelled) {
                scope.connections.remove(connection);
                CLOSER.execute(connection::disconnect);
                throw new InterruptedIOException("Request cancelled");
            }
        }
    }

    static void detach(HttpURLConnection connection) {
        RequestScope scope = CURRENT.get();
        if (scope != null) scope.connections.remove(connection);
    }

    static void closeConnection(HttpURLConnection connection) { CLOSER.execute(connection::disconnect); }

    void cancel() {
        cancelled = true;
        for (HttpURLConnection connection : connections)
            if (connections.remove(connection)) CLOSER.execute(connection::disconnect);
        for (Runnable listener : cancelListeners)
            if (cancelListeners.remove(listener)) {
                try {
                    listener.run();
                } catch (Exception ignored) {
                }
            }
    }

    static Future<?> submit(ExecutorService executor, Runnable work) {
        return submit(executor, work, null);
    }

    /** Cleanup also runs when queued work is canceled or rejected before its body starts. */
    static Future<?> submit(ExecutorService executor, Runnable work, Runnable completed) {
        FutureTask<Void> task = newTask(executor, () -> { work.run(); return null; }, future -> {
            if (completed != null) completed.run();
        });
        try { executor.execute(task); }
        catch (RuntimeException rejected) { task.cancel(true); throw rejected; }
        return task;
    }

    interface Finished<T> { void finished(Future<T> task); }

    /** Prepare before admission so a completion group can own/cancel the exact
     * queued FutureTask, without ExecutorCompletionService's extra wrapper. */
    static <T> FutureTask<T> newTask(ExecutorService executor, Callable<T> work, Finished<T> completed) {
        RequestScope scope = new RequestScope();
        return new FutureTask<T>(() -> scope.call(work)) {
            @Override public boolean cancel(boolean interrupt) {
                if (isDone()) return false;
                scope.cancelled = true; // Publish before interrupt/callbacks, as in submit().
                try { return super.cancel(interrupt); }
                finally { if (isCancelled()) scope.cancel(); }
            }
            @Override protected void done() {
                // A normally completed task was already dequeued. Only cancellation
                // needs removal; avoid scanning unrelated Activity queues on success.
                if (isCancelled() && executor instanceof ThreadPoolExecutor)
                    ((ThreadPoolExecutor) executor).remove(this);
                if (completed != null) {
                    try { completed.finished(this); }
                    catch (RuntimeException ignored) { /* Cleanup cannot change the result. */ }
                }
            }
        };
    }
}
