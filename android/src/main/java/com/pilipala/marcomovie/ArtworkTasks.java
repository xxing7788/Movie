package com.pilipala.marcomovie;

import java.util.IdentityHashMap;
import java.util.ArrayList;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicLong;

/** Page-owned optional jobs. Work must capture only public lookup inputs/bitmap
 * snapshots, NOT views/Activity/callbacks. Producers retain a process registry
 * flight; clear detaches its listener before canceling the exact scoped Future.
 * Completed deliveries are still revocable until the UI actually consumes them.
 */
final class ArtworkTasks implements AutoCloseable {
    private static final MetadataFlights<Object> FLIGHTS = new MetadataFlights<>(36, 1);
    private static final AtomicLong IDS = new AtomicLong();
    private final MetadataUiScope ui;
    private final Map<Object, MetadataUiScope.Listener<Object>> latest = new IdentityHashMap<>();
    private final Map<Object, Object> keys = new WeakHashMap<>();

    ArtworkTasks(MetadataUiScope.Ui ui, MetadataUiScope.Guard guard) {
        this.ui = new MetadataUiScope(ui, guard);
    }

    /** An opaque key, not the view itself, is retained by the task bookkeeping. */
    synchronized Object keyFor(Object view) {
        Object key = keys.get(view);
        if (key == null) { key = new Object(); keys.put(view, key); }
        return key;
    }

    void cancel(Object key) {
        MetadataUiScope.Listener<Object> previous;
        synchronized (this) { previous = latest.remove(key); }
        if (previous != null) previous.close();
    }

    <T> boolean submit(Object key, int generation, ExecutorService executor,
            Callable<T> work, MetadataUiScope.Callback<T> done) {
        cancel(key);
        MetadataUiScope.Listener<Object> listener = ui.listen(generation, value -> {
            @SuppressWarnings("unchecked") T typed = (T) value;
            if (done != null) done.accept(typed);
        });
        if (!listener.active()) return false;
        // Do not take the UI-scope lock while holding the latest-key monitor:
        // a UI callback can itself cancel/replace another image job.
        java.util.List<Map.Entry<Object, MetadataUiScope.Listener<Object>>> previous = new ArrayList<>();
        synchronized (this) {
            for (Map.Entry<Object, MetadataUiScope.Listener<Object>> entry : latest.entrySet())
                previous.add(new java.util.AbstractMap.SimpleImmutableEntry<>(entry));
        }
        for (Map.Entry<Object, MetadataUiScope.Listener<Object>> entry : previous)
            if (!entry.getValue().active()) forget(entry.getKey(), entry.getValue());
        synchronized (this) { latest.put(key, listener); }
        MetadataFlights<Object>.Flight flight = FLIGHTS.register(Long.toString(IDS.incrementAndGet()), listener);
        if (flight == null) { forget(key, listener); return false; }
        boolean admitted = flight.start(executor, () -> {
            Object result = null;
            try { RequestScope.checkCurrent(); result = work.call(); RequestScope.checkCurrent(); }
            catch (Throwable optionalFailure) { /* Preserve ordinary image fallback. */ }
            finally { flight.finish(result, result != null, null); }
        });
        if (!admitted) { listener.close(); forget(key, listener); }
        return admitted;
    }

    private synchronized void forget(Object key, MetadataUiScope.Listener<Object> listener) {
        if (latest.get(key) == listener) latest.remove(key);
    }
    void clear() { ui.clear(); synchronized (this) { latest.clear(); keys.clear(); } }
    @Override public void close() { ui.close(); synchronized (this) { latest.clear(); keys.clear(); } }
    int pendingUi() { return ui.pendingUi(); }
    int listeners() { return ui.listeners(); }
    static int flights() { return FLIGHTS.size(); }
}
