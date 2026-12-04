package com.pilipala.marcomovie;

import android.content.SharedPreferences;
import java.util.concurrent.Executor;

/** Dialog-lifetime binding; queued notifications cannot update a dismissed/destroyed view. */
final class GoldLoginObserver implements AutoCloseable {
    private final SharedPreferences prefs;
    private final Executor ui;
    private final Runnable update;
    private volatile boolean closed;
    private final SharedPreferences.OnSharedPreferenceChangeListener listener;

    GoldLoginObserver(SharedPreferences prefs, Executor ui, Runnable update) {
        this.prefs = prefs;
        this.ui = ui;
        this.update = update;
        listener = (store, key) -> {
            if (Prefs.GOLD_TOKEN.equals(key) || Prefs.GOLD_AUTH_EXPIRED.equals(key)) dispatch();
        };
        prefs.registerOnSharedPreferenceChangeListener(listener);
        dispatch(); // Register first, then read latest state: do not miss a concurrent login.
    }

    private void dispatch() {
        ui.execute(() -> { if (!closed) update.run(); });
    }

    @Override public void close() {
        closed = true;
        prefs.unregisterOnSharedPreferenceChangeListener(listener);
    }
}
