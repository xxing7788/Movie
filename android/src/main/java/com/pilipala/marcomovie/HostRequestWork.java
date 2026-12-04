package com.pilipala.marcomovie;

import java.io.InterruptedIOException;
import java.util.concurrent.*;

/** Narrow public bridge to the host's existing request lifetime. Does not expose
 * UI, accounts or native executors to plugin ABI helpers. */
public final class HostRequestWork {
    private HostRequestWork() {}
    public static void check() throws InterruptedIOException { RequestScope.checkCurrent(); }

    /** No Activity is retained by the shared/Lite-compatible Emby transport. */
    static void installSharedTransport() {
        com.pilipala.emby.RequestCancellation.installHost(new com.pilipala.emby.RequestCancellation.Host() {
            public void check() throws InterruptedIOException { HostRequestWork.check(); }
            public com.pilipala.emby.RequestCancellation.Connection bind(java.net.HttpURLConnection connection)
                    throws InterruptedIOException {
                HostRequestWork.check();
                RequestScope scope = RequestScope.current();
                RequestScope.attach(connection);
                return () -> { if (scope != null) scope.connections.remove(connection); };
            }
            public void disconnect(java.net.HttpURLConnection connection) { RequestScope.closeConnection(connection); }
        });
    }

    public static Binding bind(Runnable cancel) throws InterruptedIOException {
        java.util.Objects.requireNonNull(cancel, "cancel");
        check();
        RequestScope scope = RequestScope.current();
        Binding binding = new Binding(scope, cancel);
        if (scope != null) {
            scope.cancelListeners.add(cancel);
            if (scope.cancelled && scope.cancelListeners.remove(cancel)) cancel.run();
        }
        try { binding.check(); return binding; }
        catch (InterruptedIOException stopped) { binding.close(); throw stopped; }
    }

    /** Binding stays alive through response-body consumption, not just headers. */
    public static final class Binding implements AutoCloseable {
        private final RequestScope scope;
        private final Runnable cancel;
        private Binding(RequestScope scope, Runnable cancel) { this.scope = scope; this.cancel = cancel; }
        public void check() throws InterruptedIOException {
            if (scope != null) scope.check();
            else if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Request cancelled");
        }
        @Override public void close() { if (scope != null) scope.cancelListeners.remove(cancel); }
    }

    /** Finite child group reuses the host's exact-Future/parent-cancel protocol. */
    public static final class Group<T> implements AutoCloseable {
        private final ScopedCompletionRace<T> group;
        public Group(ExecutorService executor, int capacity) { group = new ScopedCompletionRace<>(executor, capacity); }
        public Future<T> submit(Callable<T> task) { return group.submit(task); }
        public Future<T> poll(long duration, TimeUnit unit) throws InterruptedException { return group.poll(duration, unit); }
        public boolean isClosed() { return group.isClosed(); }
        public boolean commit(Runnable publish) { return group.commit(publish); }
        @Override public void close() { group.close(); }
    }
}
