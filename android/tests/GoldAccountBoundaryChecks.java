package com.pilipala.marcomovie;

import com.sun.net.httpserver.HttpServer;
import java.io.*;
import java.lang.reflect.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Real Gold HTTP/request flow over loopback. All HTTPS is denied in-process before connection. */
public final class GoldAccountBoundaryChecks {
    static int checks;
    static final AtomicInteger blockedHttps = new AtomicInteger();
    static void check(boolean value, String name) {
        if (!value) throw new AssertionError(name);
        checks++;
    }
    static MainActivity activity(GoldReloginChecks.PrefsFixture fixture) throws Exception {
        Class<?> type = Class.forName("sun.misc.Unsafe");
        Field field = type.getDeclaredField("theUnsafe"); field.setAccessible(true);
        MainActivity result = (MainActivity) type.getMethod("allocateInstance", Class.class)
                .invoke(field.get(null), MainActivity.class);
        result.prefs = fixture.prefs;
        GoldEngine.attach(result);
        return result;
    }
    static void detach(MainActivity activity) throws Exception {
        // Compatibility is for executing these same regressions against the old real GoldEngine.
        try { GoldEngine.class.getDeclaredMethod("detach", MainActivity.class).invoke(null, activity); }
        catch (NoSuchMethodException baseline) {
            Field host = GoldEngine.class.getDeclaredField("host"); host.setAccessible(true); host.set(null, null);
        }
    }
    @SuppressWarnings("unchecked")
    static Map<String,String> headers() throws Exception {
        Method method = GoldEngine.class.getDeclaredMethod("requestHeaders", String.class, String.class, long.class);
        method.setAccessible(true);
        return (Map<String,String>) method.invoke(null, "/anonymous/v2/video/episode/url", "synthetic-sign", 1L);
    }
    static Object request(String address, Map<String,String> headers) throws Exception {
        return request(address, headers, "GET");
    }
    static Object request(String address, Map<String,String> headers, String verb) throws Exception {
        Method method = GoldEngine.class.getDeclaredMethod("request", String.class, String.class, String.class, Map.class);
        method.setAccessible(true);
        try { return method.invoke(null, address, verb, null, headers); }
        catch (InvocationTargetException failed) {
            Throwable cause = failed.getCause();
            if (cause instanceof Exception) throw (Exception) cause;
            throw failed;
        }
    }
    static final class Delayed implements AutoCloseable {
        final CountDownLatch received = new CountDownLatch(1), release = new CountDownLatch(1);
        final AtomicInteger count = new AtomicInteger();
        final HttpServer server;
        Delayed(int code) throws Exception {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/fixture", exchange -> {
                count.incrementAndGet(); received.countDown();
                try {
                    if (!release.await(5, TimeUnit.SECONDS)) throw new IOException("fixture release timed out");
                    byte[] body = (code == 401 ? "<p>synthetic unauthorized</p>" : "{\"code\":200}")
                            .getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(code, body.length);
                    exchange.getResponseBody().write(body);
                } catch (Exception ignored) { /* Client may have cancelled this synthetic socket. */ }
                finally { exchange.close(); }
            });
            server.start();
        }
        String url() { return "http://127.0.0.1:" + server.getAddress().getPort() + "/fixture"; }
        public void close() { release.countDown(); server.stop(0); }
    }
    static Thread requestThread(Delayed response, Map<String,String> headers, RequestScope scope,
            AtomicReference<Throwable> outcome) {
        Thread thread = new Thread(() -> {
            try {
                if (scope == null) request(response.url(), headers);
                else scope.call(() -> request(response.url(), headers));
            } catch (Throwable expected) { outcome.set(expected); }
        }, "gold-boundary-fixture");
        thread.setDaemon(true); thread.start(); return thread;
    }
    static GoldReloginChecks.PrefsFixture store() {
        GoldReloginChecks.PrefsFixture fixture = new GoldReloginChecks.PrefsFixture();
        fixture.values.put(Prefs.GOLD_TOKEN, "synthetic-same-token");
        fixture.values.put(Prefs.GOLD_DEVICE, "synthetic-device");
        return fixture;
    }
    static void crossProfile() throws Exception {
        GoldReloginChecks.PrefsFixture first = store(), second = store();
        MainActivity old = activity(first), replacement = null;
        try (Delayed response = new Delayed(401)) {
            AtomicReference<Throwable> outcome = new AtomicReference<>();
            Thread thread = requestThread(response, headers(), null, outcome);
            check(response.received.await(3, TimeUnit.SECONDS), "old-profile request reached loopback");
            replacement = activity(second); response.release.countDown(); thread.join(4000);
            check(!thread.isAlive() && outcome.get() != null, "old request completes with explicit failure");
            check(!second.prefs.getBoolean(Prefs.GOLD_AUTH_EXPIRED, false),
                    "old-profile response cannot expire same-token replacement profile");
            check(!first.prefs.getBoolean(Prefs.GOLD_AUTH_EXPIRED, false), "displaced profile is not mutated by response");
            check(response.count.get() == 1, "stale profile does not issue a retry with new credentials");
            detach(old);
            if (replacement.goldAccountBinding != null)
                check(GoldEngine.accountCurrent(replacement.goldAccountBinding), "old Activity destruction preserves new binding");
        } finally { if (replacement != null) detach(replacement); else detach(old); }
    }
    static void sameTokenRelogin() throws Exception {
        GoldReloginChecks.PrefsFixture fixture = store(); MainActivity activity = activity(fixture);
        try (Delayed response = new Delayed(401)) {
            AtomicReference<Throwable> outcome = new AtomicReference<>();
            Thread thread = requestThread(response, headers(), null, outcome);
            check(response.received.await(3, TimeUnit.SECONDS), "pre-login request reached loopback");
            GoldEngine.saveToken("synthetic-same-token");
            response.release.countDown(); thread.join(4000);
            check(!thread.isAlive() && outcome.get() != null, "old same-token response completes");
            check(!fixture.prefs.getBoolean(Prefs.GOLD_AUTH_EXPIRED, true),
                    "same-text re-login cannot be expired by earlier request");
        } finally { detach(activity); }
    }
    static void requestScope() throws Exception {
        MainActivity activity = activity(store());
        try (Delayed response = new Delayed(200)) {
            RequestScope scope = new RequestScope(); AtomicReference<Throwable> outcome = new AtomicReference<>();
            Thread thread = requestThread(response, headers(), scope, outcome);
            check(response.received.await(3, TimeUnit.SECONDS), "scoped Gold request reached loopback");
            try { check(scope.connections.size() + scope.cancelListeners.size() == 1, "Gold HTTP must attach its socket to the host cancellation scope"); }
            finally { scope.cancel(); response.release.countDown(); thread.join(4000); }
            check(!thread.isAlive() && outcome.get() != null, "cancelled response cannot return as success");
            check(scope.connections.isEmpty() && scope.cancelListeners.isEmpty() && response.count.get() == 1,
                    "cancel detaches Gold socket and never starts a fallback request");
        } finally { detach(activity); }
    }
    static void staleEngine() throws Exception {
        MainActivity first = activity(store());
        Cms.Site site = new Cms.Site(); site.key = GoldEngine.KEY; site.api = GoldEngine.PREFIX;
        MainActivity second = activity(store());
        // The old Activity may enqueue initialization only AFTER its replacement binds.
        GoldEngine engine = new GoldEngine(site, first.goldAccountBinding);
        try {
            int failed = 0;
            for (int i = 0; i < 5; i++) try {
                if (i == 0) engine.home();
                else if (i == 1) engine.search("synthetic", 1);
                else if (i == 2) engine.category("1", 1);
                else if (i == 3) engine.detail("synthetic");
                else engine.player("", "1|0|synthetic");
            } catch (IOException expected) { failed++; }
            check(failed == 5 && blockedHttps.get() == 0,
                    "old source methods reject profile switch before opening any provider connection");
            try { new GoldEngine(site, null).search("synthetic", 1); }
            catch (IOException expected) { failed++; }
            check(failed == 6 && blockedHttps.get() == 0,
                    "missing source binding cannot silently borrow current profile authorization");
        } finally { detach(first); detach(second); }
    }
    static void staleQr() throws Exception {
        MainActivity first = activity(store()); GoldAccountRepository.Binding old = first.goldAccountBinding;
        MainActivity second = activity(store());
        Field field = GoldLoginServer.class.getDeclaredField("SESSION"); field.setAccessible(true);
        GoldLoginSession session = (GoldLoginSession) field.get(null); long id = session.begin();
        String nonce = "synthetic-qr-nonce";
        Method serve = GoldLoginServer.class.getDeclaredMethod("serve", Socket.class, long.class, String.class,
                GoldAccountRepository.Binding.class); serve.setAccessible(true);
        try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
             Socket client = new Socket("127.0.0.1", listener.getLocalPort())) {
            Thread thread = new Thread(() -> {
                try { serve.invoke(null, listener.accept(), id, nonce, old); }
                catch (Exception failure) { throw new RuntimeException(failure); }
            }); thread.setDaemon(true); thread.start();
            client.setSoTimeout(3000);
            client.getOutputStream().write(("POST /login HTTP/1.1\r\nHost: localhost\r\nX-Gold-Login-Session: "
                    + nonce + "\r\nContent-Length: 2\r\n\r\n{}").getBytes(StandardCharsets.UTF_8));
            ByteArrayOutputStream result = new ByteArrayOutputStream(); byte[] bytes = new byte[1024]; int n;
            while ((n = client.getInputStream().read(bytes)) != -1) result.write(bytes, 0, n);
            thread.join(3000);
            check(result.toString("UTF-8").contains("\"code\":410") && blockedHttps.get() == 0,
                    "valid QR nonce from displaced account is rejected before any SMS/login provider request");
        } finally { session.invalidate(); detach(first); detach(second); }
    }
    static void responseLimit() throws Exception {
        MainActivity activity = activity(store());
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger received = new AtomicInteger();
        server.createContext("/oversized", exchange -> {
            received.incrementAndGet();
            byte[] start = "{\"code\":200,\"data\":\"".getBytes(StandardCharsets.UTF_8);
            int payload = Cms.MAX_JSON + 1;
            try {
                exchange.sendResponseHeaders(200, (long) start.length + payload + 2);
                OutputStream output = exchange.getResponseBody(); output.write(start);
                byte[] chunk = new byte[8192]; Arrays.fill(chunk, (byte) 'a');
                for (int left = payload; left > 0; left -= Math.min(left, chunk.length))
                    output.write(chunk, 0, Math.min(left, chunk.length));
                output.write(new byte[] {'"', '}'});
            } catch (IOException cancelled) { /* Bounded reader closes early. */ }
            finally { exchange.close(); }
        });
        server.start();
        try {
            boolean bounded = false;
            try { request("http://127.0.0.1:" + server.getAddress().getPort() + "/oversized", headers(), "POST"); }
            catch (IOException expected) { bounded = expected.getMessage().contains("大小限制"); }
            check(bounded && received.get() == 1, "Gold decompressed API response obeys shared size limit without POST replay");
        } finally { server.stop(0); detach(activity); }
    }
    public static void main(String[] args) throws Exception {
        ProxySelector.setDefault(new ProxySelector() {
            public List<java.net.Proxy> select(URI uri) {
                if ("127.0.0.1".equals(uri.getHost()) || "localhost".equals(uri.getHost())) return Collections.singletonList(java.net.Proxy.NO_PROXY);
                blockedHttps.incrementAndGet(); throw new IllegalStateException("Test denies non-loopback routes");
            }
            public void connectFailed(URI uri, SocketAddress target, IOException error) { }
        });
        URL.setURLStreamHandlerFactory(protocol -> !"https".equals(protocol) ? null : new URLStreamHandler() {
            protected URLConnection openConnection(URL url) throws IOException {
                blockedHttps.incrementAndGet(); throw new IOException("Test denies all provider HTTPS");
            }
        });
        String mode = args.length == 0 ? "all" : args[0];
        if (mode.equals("all") || mode.equals("profile")) crossProfile();
        if (mode.equals("all") || mode.equals("same-token")) sameTokenRelogin();
        if (mode.equals("all") || mode.equals("scope")) requestScope();
        if (mode.equals("all")) { staleEngine(); staleQr(); responseLimit(); }
        check(blockedHttps.get() == 0, "no real provider connections attempted");
        System.out.println("ALL PASS GoldAccountBoundaryChecks: " + checks + "; real HTTP over loopback, provider HTTPS denied");
    }
}
