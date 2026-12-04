package com.pilipala.marcomovie;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;

/** Identity-checked metadata single flight. Listener registration and terminal
 * removal use the same lock, unlike putIfAbsent()+later-list-add. Producers own
 * public lookup inputs only; UI delegates are detached on page clear/terminal. */
final class MetadataFlights<T> {
    private final Map<String, Flight> flights = new LinkedHashMap<>();
    private final int maxFlights, maxListeners;
    MetadataFlights() { this(36, 128); }
    MetadataFlights(int maxFlights, int maxListeners) {
        if (maxFlights < 1 || maxListeners < 1) throw new IllegalArgumentException("Positive metadata budgets required");
        this.maxFlights = maxFlights; this.maxListeners = maxListeners;
    }

    Flight register(String key, MetadataUiScope.Listener<T> listener) {
        if (key == null || !listener.active()) { listener.close(); return null; }
        Flight flight;
        boolean rejected;
        synchronized (this) {
            flight = flights.get(key);
            if (flight == null && flights.size() < maxFlights) { flight = new Flight(key); flights.put(key, flight); }
            rejected = flight == null || flight.listeners.size() >= maxListeners;
            if (!rejected) flight.listeners.add(listener);
        }
        if (rejected) { listener.close(); return null; }
        Flight owned = flight;
        listener.onClose(() -> owned.detach(listener));
        return flight;
    }

    final class Flight {
        final String key;
        final List<MetadataUiScope.Listener<T>> listeners = new ArrayList<>();
        FutureTask<Void> task;
        boolean started, closed;
        Flight(String key) { this.key = key; }
        boolean current() { synchronized (MetadataFlights.this) { return !closed && flights.get(key) == this; } }

        boolean start(ExecutorService executor, Runnable producer) {
            FutureTask<Void> candidate = RequestScope.newTask(executor, () -> { producer.run(); return null; }, done -> ended());
            RuntimeException failure = null;
            synchronized (MetadataFlights.this) {
                if (!current() || started) return false;
                started = true; task = candidate;
                try { executor.execute(candidate); }
                catch (RuntimeException rejected) { failure = rejected; }
            }
            if (failure != null) { candidate.cancel(true); return false; }
            return true;
        }

        void partial(T value) {
            List<MetadataUiScope.Listener<T>> waiting;
            synchronized (MetadataFlights.this) { if (!current()) return; waiting = new ArrayList<>(listeners); }
            for (MetadataUiScope.Listener<T> listener : waiting) listener.partial(value);
        }

        void finish(T value, boolean deliver, Runnable cacheWrite) {
            List<MetadataUiScope.Listener<T>> waiting;
            synchronized (MetadataFlights.this) {
                if (!current()) return;
                if (cacheWrite != null) try { cacheWrite.run(); } catch (RuntimeException ignored) { /* Optional cache. */ }
                closed = true; flights.remove(key); waiting = new ArrayList<>(listeners); listeners.clear(); task = null;
            }
            for (MetadataUiScope.Listener<T> listener : waiting) listener.finish(value, deliver);
        }

        private void ended() { finish(null, false, null); }

        private void detach(MetadataUiScope.Listener<T> listener) {
            FutureTask<Void> cancel = null;
            synchronized (MetadataFlights.this) {
                listeners.remove(listener);
                if (!closed && listeners.isEmpty()) {
                    closed = true;
                    if (flights.get(key) == this) flights.remove(key);
                    cancel = task; task = null;
                }
            }
            if (cancel != null) cancel.cancel(true);
        }
    }

    synchronized int size() { return flights.size(); }
    synchronized int listeners() { int count = 0; for (Flight flight : flights.values()) count += flight.listeners.size(); return count; }
}
