package com.pilipala.marcomovie;

import java.util.*;
import java.util.concurrent.*;

/** Owns queued initialization and fully configured players before/after UI publication.
 * Running native initialization is NOT interrupted or released concurrently with its JNI calls.
 * Invalidation revokes callbacks and pending publication; active release stays after history save.
 */
final class PlaybackSession<T> {
    interface Release<T> { void release(T player); }
    interface Errors { void failed(RuntimeException error); }
    interface UiQueue { boolean post(Runnable action); }
    interface Gate { boolean allowed(); }

    private final Release<T> releaser;
    private final Errors errors;
    private final Set<Prepared> owned = Collections.newSetFromMap(new IdentityHashMap<Prepared, Boolean>());
    private Token current;
    private Prepared active;

    PlaybackSession(Release<T> releaser, Errors errors) { this.releaser = releaser; this.errors = errors; }

    Token begin() {
        invalidate();
        synchronized (this) { current = new Token(); return current; }
    }

    void invalidate() {
        List<Prepared> pending = new ArrayList<>();
        List<Token.Initializer> queued = new ArrayList<>();
        synchronized (this) {
            if (current == null) return;
            current.closed = true;
            queued.addAll(current.initializers);
            for (Prepared resource : owned) if (resource != active) pending.add(resource);
            current = null;
        }
        for (Token.Initializer init : queued) init.cancel(false);
        for (Prepared resource : pending) resource.close();
    }

    boolean releaseOwned(T player) {
        Prepared resource;
        synchronized (this) {
            resource = active;
            if (resource == null || resource.player != player) return false;
        }
        resource.close();
        return true;
    }

    void releaseActive() {
        Prepared resource;
        synchronized (this) { resource = active; }
        if (resource != null) resource.close();
    }

    int ownedCount() { synchronized (this) { return owned.size(); } }

    final class Token {
        private boolean closed;
        private final Set<Initializer> initializers = new HashSet<>();
        boolean current() { synchronized (PlaybackSession.this) { return !closed && current == this; } }

        Future<?> submit(ExecutorService executor, Runnable work) {
            Initializer init = new Initializer(work);
            synchronized (PlaybackSession.this) {
                if (!current()) { init.cancel(false); return init; }
                initializers.add(init);
            }
            if (executor instanceof ThreadPoolExecutor) ((ThreadPoolExecutor) executor).purge();
            try { executor.execute(init); }
            catch (RuntimeException rejected) { init.cancel(false); throw rejected; }
            return init;
        }

        /** This method always consumes the configured player, even if posting is rejected. */
        void publish(UiQueue ui, T player, Gate gate, Runnable attach) {
            Prepared prepared = new Prepared(this, player);
            synchronized (PlaybackSession.this) {
                if (current()) owned.add(prepared);
            }
            if (!current()) { prepared.close(); return; }
            try {
                boolean posted = ui.post(() -> {
                    try {
                        if (!current() || !gate.allowed() || !prepared.adopt()) { prepared.close(); return; }
                        attach.run();
                    } catch (RuntimeException | Error failure) {
                        prepared.close();
                        throw failure;
                    }
                });
                if (!posted) prepared.close();
            } catch (RuntimeException | Error failure) {
                prepared.close();
                throw failure;
            }
        }

        private final class Initializer extends FutureTask<Void> {
            private boolean started;
            Initializer(Runnable work) { super(work, null); }
            @Override public void run() {
                synchronized (PlaybackSession.this) {
                    if (!current()) { cancel(false); return; }
                    started = true;
                }
                super.run();
                // Keep execute(Runnable)'s fatal-error behavior rather than silently hiding OOM.
                try { get(); }
                catch (ExecutionException failure) {
                    Throwable cause = failure.getCause();
                    if (cause instanceof Error) throw (Error) cause;
                    if (cause instanceof RuntimeException) throw (RuntimeException) cause;
                    throw new RuntimeException(cause);
                } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
                catch (CancellationException cancelled) { /* Only not-yet-started work is cancelled. */ }
            }
            @Override public boolean cancel(boolean interrupt) {
                synchronized (PlaybackSession.this) {
                    // A native constructor/configuration call may not be interrupt-safe.
                    return !started && super.cancel(false);
                }
            }
            @Override protected void done() {
                synchronized (PlaybackSession.this) { initializers.remove(this); }
            }
        }
    }

    private final class Prepared {
        final Token token;
        final T player;
        boolean closed;
        Prepared(Token token, T player) { this.token = token; this.player = player; }
        boolean adopt() {
            synchronized (PlaybackSession.this) {
                if (closed || !token.current() || !owned.contains(this) || active != null) return false;
                active = this;
                return true;
            }
        }
        void close() {
            synchronized (PlaybackSession.this) {
                if (closed) return;
                closed = true;
                owned.remove(this);
                if (active == this) active = null;
            }
            try { releaser.release(player); }
            catch (RuntimeException failure) {
                try { if (errors != null) errors.failed(failure); }
                catch (RuntimeException ignored) { /* Release remaining resources too. */ }
            }
        }
    }
}
