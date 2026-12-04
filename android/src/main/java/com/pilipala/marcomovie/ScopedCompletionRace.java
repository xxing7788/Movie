package com.pilipala.marcomovie;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.*;

/** A finite race of independently scoped calls. The exact queued Future is also
 * the cancellation/completion handle, so canceled siblings do not leave wrappers.
 * Parent cancellation closes the group and wakes its waiting caller immediately.
 */
final class ScopedCompletionRace<T> implements AutoCloseable {
    private final ExecutorService executor;
    private final int capacity;
    private final RequestScope parent;
    private final Runnable parentCancel = this::close;
    private final Set<FutureTask<T>> owned = Collections.newSetFromMap(new IdentityHashMap<FutureTask<T>, Boolean>());
    private final BlockingQueue<Future<T>> ready = new LinkedBlockingQueue<>();
    private final FutureTask<T> wake = new FutureTask<T>(() -> null);
    private boolean closed;

    ScopedCompletionRace(ExecutorService executor) { this(executor, 36); }

    ScopedCompletionRace(ExecutorService executor, int capacity) {
        if (capacity < 1) throw new IllegalArgumentException("Positive completion budget required");
        this.executor = executor;
        this.capacity = capacity;
        parent = RequestScope.current();
        if (parent != null) {
            parent.cancelListeners.add(parentCancel);
            if (parent.cancelled) close(); // Covers cancellation before registration.
        }
    }

    Future<T> submit(Callable<T> work) { return submitOn(executor,work); }

    synchronized Future<T> submitOn(ExecutorService target,Callable<T> work) {
        if (closed || (parent != null && parent.cancelled))
            throw new RejectedExecutionException("Request group closed");
        if (owned.size() + ready.size() >= capacity)
            throw new RejectedExecutionException("Completion group capacity reached");
        FutureTask<T> task = RequestScope.newTask(target, work, this::finished);
        owned.add(task);
        try { target.execute(task); }
        catch (RuntimeException rejected) {
            // Not admitted: its cleanup completion must not consume a poll that
            // belongs to another, successfully admitted endpoint.
            owned.remove(task); task.cancel(true); throw rejected;
        }
        return task;
    }

    private synchronized void finished(Future<T> task) {
        boolean admitted = owned.remove(task);
        if (admitted && !closed) ready.offer(task);
    }

    Future<T> poll(long duration, TimeUnit unit) throws InterruptedException {
        if (isClosed()) return null;
        Future<T> result = ready.poll(duration, unit);
        return isClosed() || result == wake ? null : result;
    }

    synchronized boolean isClosed() { return closed || (parent != null && parent.cancelled); }

    /** Cache publication is serialized against close; no late publication after
     * a parent cancel has returned from its group-close callback. */
    synchronized boolean commit(Runnable action) {
        if (isClosed() || Thread.currentThread().isInterrupted()) return false;
        action.run(); return true;
    }

    int pending() { synchronized (this) { return owned.size(); } }

    /** A per-item deadline may retire one child while the rest of the group
     * continues. Remove ownership BEFORE cancellation to avoid a phantom ready
     * record consuming another admitted task's completion/capacity. */
    void discard(Future<T> task) {
        boolean member;
        synchronized (this) { member=owned.remove(task);member=ready.remove(task)||member; }
        if(member)task.cancel(true);
    }

    @Override public void close() {
        List<FutureTask<T>> tasks;
        synchronized (this) {
            if (closed) return;
            closed = true; tasks = new ArrayList<>(owned); owned.clear();
        }
        if (parent != null) parent.cancelListeners.remove(parentCancel);
        // FutureTask cancellation publishes completion before invoking each
        // child's scope cancellation. Never wait for a plugin/OS call to exit.
        for (FutureTask<T> task : tasks) task.cancel(true);
        ready.clear(); ready.offer(wake);
    }
}
