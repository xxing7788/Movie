package com.pilipala.emby;

import java.io.InterruptedIOException;
import java.net.HttpURLConnection;
import java.util.Collections;
import java.util.Set;
import java.util.concurrent.*;

/** Shared, API14-compatible cancellation. Standard host hooks also attach Emby
 * library requests to the existing page/live request scope; Lite needs no host. */
public final class RequestCancellation {
    public interface Connection { void close(); }
    public interface Host {
        void check() throws InterruptedIOException;
        Connection bind(HttpURLConnection connection) throws InterruptedIOException;
        void disconnect(HttpURLConnection connection);
    }
    private static volatile Host host;
    private static final ThreadLocal<Scope> CURRENT = new ThreadLocal<Scope>();
    // Critical socket closes cannot be dropped on saturation. Idle workers retire.
    private static final ThreadPoolExecutor CLOSE = new ThreadPoolExecutor(2, 2, 30,
            TimeUnit.SECONDS, new LinkedBlockingQueue<Runnable>(), threads("account-close"));
    static { CLOSE.allowCoreThreadTimeOut(true); }
    private RequestCancellation() {}
    public static void installHost(Host value) { host = value; }
    static ThreadFactory threads(final String name) {
        return new ThreadFactory() {
            public Thread newThread(Runnable work) {
                Thread thread = new Thread(work, name); thread.setDaemon(true); return thread;
            }
        };
    }
    public static void check() throws InterruptedIOException {
        Scope scope = CURRENT.get();
        if (scope != null) scope.check();
        else if (Thread.currentThread().isInterrupted()) throw stopped();
        Host hooks = host; if (hooks != null) hooks.check();
    }
    private static InterruptedIOException stopped() { return new InterruptedIOException("Request cancelled"); }
    private static void disconnect(final HttpURLConnection connection) {
        Host hooks = host;
        if (hooks != null) hooks.disconnect(connection);
        else CLOSE.execute(new Runnable() { public void run() { connection.disconnect(); } });
    }
    public static Connection bind(final HttpURLConnection connection) throws InterruptedIOException {
        check();
        final Scope scope = CURRENT.get();
        final Host hooks = host;
        final Connection outer = hooks == null ? null : hooks.bind(connection);
        if (scope != null) {
            scope.connections.add(connection);
            if (scope.cancelled) {
                if (scope.connections.remove(connection)) disconnect(connection);
                if (outer != null) outer.close();
                throw stopped();
            }
        }
        return new Connection() {
            public void close() {
                if (scope != null) scope.connections.remove(connection);
                if (outer != null) outer.close();
            }
        };
    }
    static final class Scope {
        private final Set<HttpURLConnection> connections = Collections.newSetFromMap(
                new ConcurrentHashMap<HttpURLConnection, Boolean>());
        private volatile boolean cancelled;
        void check() throws InterruptedIOException {
            if (cancelled || Thread.currentThread().isInterrupted()) throw stopped();
        }
        <T> T call(Callable<T> work) throws Exception {
            Scope previous = CURRENT.get();
            CURRENT.set(this);
            try { check(); T result = work.call(); check(); return result; }
            finally { if (previous == null) CURRENT.remove(); else CURRENT.set(previous); }
        }
        void cancel() {
            cancelled = true;
            for (HttpURLConnection connection : connections)
                if (connections.remove(connection)) disconnect(connection);
        }
    }
}
