package com.pilipala.marcomovie;

import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Real accepted loopback sockets, bounded lanes and host cancellation scopes; no SMS/site calls. */
public final class GoldLoginConnectionsChecks {
    static int checks;
    static void check(boolean value, String label) { if (!value) throw new AssertionError(label); checks++; }
    static final class Pair implements AutoCloseable {
        final Socket client, server;
        Pair() throws Exception {
            try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
                client = new Socket("127.0.0.1", listener.getLocalPort()); server = listener.accept();
            }
        }
        public void close() { try { client.close(); server.close(); } catch (IOException ignored) { } }
    }
    static ThreadPoolExecutor pool(int count, int queue) {
        return new ThreadPoolExecutor(count, count, 30, TimeUnit.SECONDS,
                new ArrayBlockingQueue<Runnable>(queue), r -> { Thread t = new Thread(r, "gold-fixture"); t.setDaemon(true); return t; });
    }
    public static void main(String[] args) throws Exception {
        ThreadPoolExecutor pool = pool(2, 4);
        ScheduledThreadPoolExecutor timers = new ScheduledThreadPoolExecutor(1);
        timers.setRemoveOnCancelPolicy(true);
        List<Pair> sockets = new ArrayList<>();
        GoldLoginConnections session = new GoldLoginConnections(pool, timers, 10000);
        CountDownLatch started = new CountDownLatch(2), ended = new CountDownLatch(2);
        AtomicInteger handlers = new AtomicInteger(); List<RequestScope> scopes = Collections.synchronizedList(new ArrayList<>());
        try {
            for (int i = 0; i < 6; i++) {
                Pair pair = new Pair(); sockets.add(pair);
                check(session.accept(pair.server, socket -> {
                    handlers.incrementAndGet(); scopes.add(RequestScope.current()); started.countDown();
                    try { socket.getInputStream().read(); } finally { ended.countDown(); }
                }), "within-budget connection admitted");
            }
            check(started.await(2, TimeUnit.SECONDS), "exactly two active request slots occupied");
            Pair overloaded = new Pair(); sockets.add(overloaded);
            check(!session.accept(overloaded.server, socket -> handlers.incrementAndGet()) && overloaded.server.isClosed(),
                    "overload closes socket instead of creating unbounded thread");
            check(pool.getPoolSize() == 2 && pool.getQueue().size() == 4 && session.pendingCount() == 6,
                    "request and queue budget visible at saturation");
            session.close();
            check(ended.await(2, TimeUnit.SECONDS), "session close unblocks active socket reads");
            check(handlers.get() == 2 && scopes.size() == 2, "queued old requests never run after close");
            for (RequestScope scope : scopes) check(scope != null && scope.cancelled, "close publishes host cancellation scope");
            for (Pair pair : sockets) check(pair.server.isClosed(), "all accepted and rejected sockets closed");
            check(session.pendingCount() == 0 && pool.getQueue().isEmpty() && timers.getQueue().isEmpty(),
                    "close clears client ownership, queued futures and timers");
            Pair late = new Pair(); sockets.add(late);
            check(!session.accept(late.server, socket -> { }) && late.server.isClosed(), "closed QR rejects late accept race");

            GoldLoginConnections replacement = new GoldLoginConnections(pool, timers, 10000);
            Pair good = new Pair(); sockets.add(good); CountDownLatch served = new CountDownLatch(1);
            check(replacement.accept(good.server, socket -> { socket.getOutputStream().write(42); served.countDown(); }),
                    "new QR reuses available bounded lane");
            session.close(); good.client.setSoTimeout(2000);
            check(served.await(2, TimeUnit.SECONDS) && good.client.getInputStream().read() == 42,
                    "old QR repeated close cannot cancel replacement QR");
            replacement.close();

            GoldLoginConnections expiring = new GoldLoginConnections(pool, timers, 80);
            Pair slow = new Pair(); sockets.add(slow); CountDownLatch waiting = new CountDownLatch(1), timedOut = new CountDownLatch(1);
            AtomicReference<RequestScope> timedScope = new AtomicReference<>();
            expiring.accept(slow.server, socket -> {
                timedScope.set(RequestScope.current()); waiting.countDown();
                try { socket.getInputStream().read(); } finally { timedOut.countDown(); }
            });
            check(waiting.await(2, TimeUnit.SECONDS) && timedOut.await(2, TimeUnit.SECONDS)
                    && slow.server.isClosed() && timedScope.get().cancelled, "absolute request deadline closes slow socket and scope");
            expiring.close();
            globalBudget();
        } finally {
            session.close(); for (Pair pair : sockets) pair.close(); pool.shutdownNow(); timers.shutdownNow();
        }
        System.out.println("ALL PASS GoldLoginConnectionsChecks: " + checks + "; loopback sockets and real executors, no upstream traffic");
    }
    static void globalBudget() throws Exception {
        GoldLoginConnections first = new GoldLoginConnections(), second = new GoldLoginConnections();
        List<Pair> pairs = new ArrayList<>(); CountDownLatch started = new CountDownLatch(2);
        try {
            for (int i = 0; i < 6; i++) {
                Pair pair = new Pair(); pairs.add(pair);
                (i % 2 == 0 ? first : second).accept(pair.server, socket -> { started.countDown(); socket.getInputStream().read(); });
            }
            check(started.await(2, TimeUnit.SECONDS), "shared global lane has active requests");
            Pair extra = new Pair(); pairs.add(extra);
            check(!second.accept(extra.server, socket -> { }) && extra.server.isClosed(), "rapid QR replacement cannot multiply process request budget");
        } finally { first.close(); second.close(); for (Pair pair : pairs) pair.close(); }
    }
}
