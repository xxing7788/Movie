package com.pilipala.marcomovie;

import java.lang.ref.WeakReference;
import java.util.*;

/** Activity-owned request coalescing. Old completions cannot consume a replacement request. */
final class ArtworkRequestRegistry<T> {
    static final class Flight<T> {
        final String key;
        private final List<WeakReference<T>> targets = new ArrayList<>();
        Flight(String key) { this.key = key; }
    }
    static final class Registration<T> {
        final Flight<T> flight;
        final boolean start;
        Registration(Flight<T> flight, boolean start) { this.flight = flight; this.start = start; }
    }
    private final Map<String, Flight<T>> pending = new HashMap<>();
    private final Map<T, String> bindings = new WeakHashMap<>();

    synchronized void bind(T target, String key) {
        if (target == null) return;
        String previous = bindings.put(target, key);
        if (previous == null || previous.equals(key)) return;
        Flight<T> old = pending.get(previous);
        if (old != null) for (Iterator<WeakReference<T>> it = old.targets.iterator(); it.hasNext();) {
            T value = it.next().get(); if (value == null || value == target) it.remove();
        }
    }
    synchronized boolean isBound(T target, String key) { return key.equals(bindings.get(target)); }

    /** Revoke only this view, not a producer shared by neighboring posters. */
    synchronized boolean unbind(T target) {
        String previous = bindings.remove(target);
        if (previous == null) return false;
        Flight<T> flight = pending.get(previous);
        if (flight != null) for (Iterator<WeakReference<T>> it = flight.targets.iterator(); it.hasNext();) {
            T value = it.next().get();
            if (value == null || value == target) it.remove();
        }
        return true;
    }

    synchronized Registration<T> register(String key, T target) {
        bind(target, key);
        Flight<T> flight = pending.get(key);
        boolean start = flight == null;
        if (start) { flight = new Flight<>(key); pending.put(key, flight); }
        boolean present = false;
        for (Iterator<WeakReference<T>> it = flight.targets.iterator(); it.hasNext();) {
            T previous = it.next().get();
            if (previous == null) it.remove();
            else if (previous == target) present = true;
        }
        if (target != null && !present) flight.targets.add(new WeakReference<>(target));
        return new Registration<>(flight, start);
    }

    synchronized List<T> complete(Flight<T> flight) {
        if (pending.get(flight.key) != flight) return Collections.emptyList();
        pending.remove(flight.key);
        List<T> result = new ArrayList<>();
        for (WeakReference<T> target : flight.targets) {
            T value = target.get(); if (value != null) result.add(value);
        }
        flight.targets.clear();
        return result;
    }

    synchronized void release(Flight<T> flight) {
        if (pending.get(flight.key) == flight) pending.remove(flight.key);
        flight.targets.clear();
    }
    synchronized void clear() {
        for (Flight<T> flight : pending.values()) flight.targets.clear();
        pending.clear();
        bindings.clear();
    }
    synchronized int pendingCount() { return pending.size(); }
}
