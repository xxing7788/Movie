package com.pilipala.marcomovie;

import java.net.Socket;
import java.util.*;
import java.util.concurrent.*;

/** Per-QR connection ownership over a process-wide bounded lane; no Activity references. */
final class GoldLoginConnections implements AutoCloseable {
    static final int WORKERS = 2, QUEUE_LIMIT = 4;
    static final long DEADLINE_MS = 35000;
    private static final ThreadPoolExecutor WORK = workers();
    private static ThreadPoolExecutor workers() {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(WORKERS, WORKERS, 30, TimeUnit.SECONDS,
                new ArrayBlockingQueue<Runnable>(QUEUE_LIMIT), r -> {
                    Thread thread = new Thread(r, "gold-login-request"); thread.setDaemon(true); return thread;
                });
        pool.allowCoreThreadTimeOut(true); return pool;
    }
    private static final ScheduledThreadPoolExecutor DEADLINES = deadlines();
    private static ScheduledThreadPoolExecutor deadlines() {
        ScheduledThreadPoolExecutor pool = new ScheduledThreadPoolExecutor(1, r -> {
            Thread thread = new Thread(r, "gold-login-deadline"); thread.setDaemon(true); return thread;
        });
        pool.setRemoveOnCancelPolicy(true); return pool;
    }
    interface Handler { void serve(Socket socket) throws Exception; }
    private final Set<Client> clients = new HashSet<>();
    private final ThreadPoolExecutor executor;
    private final ScheduledExecutorService timers;
    private final long deadlineMs;
    private boolean closed;

    GoldLoginConnections() { this(WORK, DEADLINES, DEADLINE_MS); }
    GoldLoginConnections(ThreadPoolExecutor executor, ScheduledExecutorService timers, long deadlineMs) {
        this.executor = executor; this.timers = timers; this.deadlineMs = deadlineMs;
    }
    boolean accept(Socket socket, Handler handler) {
        Client client = new Client(socket, new RequestScope(), handler);
        synchronized (this) {
            if (closed) { client.cancel(true); return false; }
            clients.add(client);
        }
        try {
            client.deadline(timers.schedule(() -> client.cancel(true), deadlineMs, TimeUnit.MILLISECONDS));
            executor.purge(); executor.execute(client);
            if (client.isCancelled()) executor.remove(client);
            return !client.isCancelled();
        } catch (RejectedExecutionException overloaded) { client.cancel(true); return false; }
    }
    @Override public void close() {
        List<Client> pending;
        synchronized (this) { closed = true; pending = new ArrayList<>(clients); }
        for (Client client : pending) client.cancel(true);
        executor.purge();
    }
    synchronized int pendingCount() { return clients.size(); }

    private final class Client extends FutureTask<Void> {
        final Socket socket;
        final RequestScope scope;
        private Future<?> timeout;
        Client(Socket socket, RequestScope scope, Handler handler) {
            super(() -> scope.call(() -> { handler.serve(socket); return null; }));
            this.socket = socket; this.scope = scope;
        }
        synchronized void deadline(Future<?> task) {
            if (isDone()) task.cancel(false); else timeout = task;
        }
        @Override public boolean cancel(boolean interrupt) {
            if (isDone()) return false;
            scope.cancelled = true;
            try { return super.cancel(interrupt); }
            finally { if (isCancelled()) scope.cancel(); }
        }
        @Override protected void done() {
            synchronized (this) { if (timeout != null) timeout.cancel(false); timeout = null; }
            try { socket.close(); } catch (Exception ignored) { }
            synchronized (GoldLoginConnections.this) { clients.remove(this); }
            executor.remove(this);
        }
    }
}
