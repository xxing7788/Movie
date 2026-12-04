package com.pilipala.marcomovie;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/** Activity/page-owned metadata callbacks. Keep active callbacks alive, but revoke
 * them and remove queued UI deliveries on navigation; never rely on weak callback
 * GC (which could lose a result while its view is still visible). */
final class MetadataUiScope implements AutoCloseable {
    interface Ui { boolean post(Runnable action); void remove(Runnable action); }
    interface Guard { boolean allowed(int generation); }
    interface Callback<T> { void accept(T value) throws Exception; }
    static final int MAX_LISTENERS = 128, MAX_DELIVERIES = 256;
    private final Ui ui;
    private final Guard guard;
    private final Set<Listener<?>> listeners = Collections.newSetFromMap(new IdentityHashMap<Listener<?>, Boolean>());
    private final Set<Delivery<?>> deliveries = Collections.newSetFromMap(new IdentityHashMap<Delivery<?>, Boolean>());
    private long epoch;
    private boolean closed;

    MetadataUiScope(Ui ui, Guard guard) { this.ui = ui; this.guard = guard; }

    synchronized <T> Listener<T> listen(int generation, Callback<T> action) {
        Listener<T> listener = new Listener<>(generation, action);
        if (closed || action == null || listeners.size() >= MAX_LISTENERS || !allowed(generation)) {
            listener.closed = true; listener.action = null;
        } else listeners.add(listener);
        return listener;
    }

    private boolean allowed(int generation) {
        try { return guard.allowed(generation); }
        catch (RuntimeException invalid) { return false; }
    }

    final class Listener<T> {
        private final int generation;
        private final long expectedEpoch = epoch;
        private Callback<T> action;
        private Runnable onClose;
        private boolean closed, terminalQueued;
        Listener(int generation, Callback<T> action) { this.generation = generation; this.action = action; }
        boolean active() { synchronized (MetadataUiScope.this) { return activeLocked(); } }
        private boolean activeLocked() { return !closed && !MetadataUiScope.this.closed && expectedEpoch == epoch && allowed(generation); }
        void onClose(Runnable hook) {
            boolean run;
            synchronized (MetadataUiScope.this) { run = !activeLocked(); if (!run) onClose = hook; }
            if (run) { close(); safe(hook); }
        }
        void partial(T value) { enqueue(value, true, false); }
        void finish(T value, boolean deliver) { enqueue(value, deliver, true); }
        private void enqueue(T value, boolean deliver, boolean terminal) {
            Runnable cleanup = null;
            synchronized (MetadataUiScope.this) {
                if (!activeLocked()) cleanup = detach(this);
                else if (!terminalQueued) {
                    if (deliveries.size() >= MAX_DELIVERIES) cleanup = detach(this);
                    else {
                        terminalQueued = terminal;
                        Delivery<T> delivery = new Delivery<>(this, value, deliver, terminal);
                        deliveries.add(delivery);
                        boolean posted;
                        try { posted = ui.post(delivery); }
                        catch (RuntimeException rejected) { posted = false; }
                        if (!posted) cleanup = detach(this);
                    }
                }
            }
            safe(cleanup);
        }
        void close() {
            Runnable hook;
            synchronized (MetadataUiScope.this) { hook = detach(this); }
            safe(hook);
        }
    }

    private final class Delivery<T> implements Runnable {
        final Listener<T> listener;
        T value;
        final boolean deliver, terminal;
        Delivery(Listener<T> listener, T value, boolean deliver, boolean terminal) {
            this.listener = listener; this.value = value; this.deliver = deliver; this.terminal = terminal;
        }
        public void run() {
            Runnable hook = null;
            try {
                synchronized (MetadataUiScope.this) {
                    deliveries.remove(this);
                    if (!listener.activeLocked()) hook = detach(listener);
                    else {
                        // Serialize invocation against clear/close. Production UI
                        // callbacks are short and all registry hooks run after this lock.
                        try { if (deliver && listener.action != null) listener.action.accept(value); }
                        catch (Exception ignored) { /* One view cannot poison other listeners. */ }
                        finally { if (terminal) hook = detach(listener); }
                    }
                    value = null;
                }
            } finally { safe(hook); }
        }
    }

    /** Caller holds this scope monitor; returned registry hook runs outside it. */
    private Runnable detach(Listener<?> listener) {
        if (listener.closed) return null;
        listener.closed = true; listener.action = null; listeners.remove(listener);
        java.util.Iterator<Delivery<?>> it = deliveries.iterator();
        while (it.hasNext()) {
            Delivery<?> delivery = it.next();
            if (delivery.listener == listener) { it.remove(); delivery.value = null; ui.remove(delivery); }
        }
        Runnable hook = listener.onClose; listener.onClose = null; return hook;
    }

    void clear() { revoke(false); }
    @Override public void close() { revoke(true); }
    private void revoke(boolean permanent) {
        List<Runnable> hooks = new ArrayList<>();
        synchronized (this) {
            if (permanent) closed = true;
            epoch++;
            for (Listener<?> listener : new ArrayList<>(listeners)) {
                Runnable hook = detach(listener); if (hook != null) hooks.add(hook);
            }
        }
        for (Runnable hook : hooks) safe(hook);
    }
    private static void safe(Runnable action) { if (action != null) try { action.run(); } catch (RuntimeException ignored) { } }
    synchronized int listeners() { return listeners.size(); }
    synchronized int pendingUi() { return deliveries.size(); }
}
