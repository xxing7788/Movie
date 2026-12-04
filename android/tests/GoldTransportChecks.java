package com.pilipala.marcomovie;

import com.sun.net.httpserver.HttpServer;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.zip.GZIPOutputStream;
import okhttp3.*;
import org.json.JSONObject;

/** Local HTTP only. Any non-loopback proxy route is denied before DNS/connection. */
public final class GoldTransportChecks {
    static int checks;
    static void check(boolean value, String label) { if (!value) throw new AssertionError(label); checks++; }
    static String read(GoldHttpTransport transport, String url) throws Exception {
        try (GoldHttpTransport.Reply response = transport.execute(url, "GET", null, Collections.emptyMap(), () -> true)) {
            return Cms.read(response.body(), 65536);
        }
    }
    static void respond(com.sun.net.httpserver.HttpExchange exchange, int code, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8); exchange.sendResponseHeaders(code, bytes.length);
        exchange.getResponseBody().write(bytes); exchange.close();
    }
    public static void main(String[] args) throws Exception {
        java.net.CookieManager global = new java.net.CookieManager(); java.net.CookieHandler.setDefault(global);
        Class.forName("com.pilipala.marcomovie.GoldEngine");
        check(java.net.CookieHandler.getDefault() == global, "Gold must not replace the process CookieHandler");
        if (args.length > 0) return;
        ProxySelector.setDefault(new ProxySelector() {
            public List<Proxy> select(URI uri) {
                if ("127.0.0.1".equals(uri.getHost()) || "localhost".equals(uri.getHost())) return Collections.singletonList(Proxy.NO_PROXY);
                throw new IllegalStateException("Test denies non-loopback route");
            }
            public void connectFailed(URI uri, SocketAddress address, IOException failure) { }
        });
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        HttpServer other = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger redirects = new AtomicInteger(), html = new AtomicInteger(), post = new AtomicInteger(), target = new AtomicInteger();
        AtomicReference<String> forwardedAuth = new AtomicReference<>(), forwardedDevice = new AtomicReference<>();
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        String elsewhere = "http://127.0.0.1:" + other.getAddress().getPort();
        server.createContext("/echo", e -> respond(e, 200, String.valueOf(e.getRequestHeaders().getFirst("Cookie"))));
        server.createContext("/set", e -> { e.getResponseHeaders().add("Set-Cookie", "waf=synthetic; Path=/"); respond(e, 200, "ok"); });
        server.createContext("/challenge", e -> { redirects.incrementAndGet(); e.getResponseHeaders().add("Set-Cookie", "waf=challenge; Path=/"); e.getResponseHeaders().add("Location", "/echo"); respond(e, 307, "redirect"); });
        server.createContext("/external", e -> { e.getResponseHeaders().add("Location", elsewhere + "/target"); respond(e, 302, "redirect"); });
        other.createContext("/target", e -> { target.incrementAndGet(); forwardedAuth.set(e.getRequestHeaders().getFirst("authorization")); forwardedDevice.set(e.getRequestHeaders().getFirst("deviceId")); respond(e, 200, "ok"); });
        server.createContext("/html", e -> {
            html.incrementAndGet(); String cookie = e.getRequestHeaders().getFirst("Cookie");
            if (cookie != null && cookie.contains("html_waf=passed")) respond(e, 200, "{\"code\":200}");
            else { e.getResponseHeaders().add("Set-Cookie", "html_waf=passed; Path=/"); respond(e, 200, "<p>synthetic challenge</p>"); }
        });
        server.createContext("/post", e -> { post.incrementAndGet(); e.getResponseHeaders().add("Location", elsewhere + "/target"); respond(e, 307, "{\"code\":200}"); });
        server.createContext("/lost-post", e -> { post.incrementAndGet(); e.close(); });
        server.createContext("/gzip", e -> {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (GZIPOutputStream zipped = new GZIPOutputStream(bytes)) { zipped.write("{\"code\":200,\"data\":\"synthetic\"}".getBytes(StandardCharsets.UTF_8)); }
            e.getResponseHeaders().add("Content-Encoding", "gzip"); e.sendResponseHeaders(200, bytes.size()); e.getResponseBody().write(bytes.toByteArray()); e.close();
        });
        server.start(); other.start();
        MainActivity activity = GoldAccountBoundaryChecks.activity(new GoldReloginChecks.PrefsFixture());
        try {
            GoldHttpTransport first = new GoldHttpTransport(), second = new GoldHttpTransport();
            read(first, base + "/set");
            check(read(first, base + "/echo").contains("waf=synthetic"), "same profile retains challenge cookie");
            check(!read(second, base + "/echo").contains("waf="), "new profile does not inherit another profile cookie");
            check(read(second, base + "/challenge").contains("waf=challenge") && redirects.get() == 1,
                    "307 GET challenge captures intermediate Set-Cookie before following redirect");
            check(global.getCookieStore().getCookies().isEmpty(), "Gold cookies never enter the process cookie store");
            HttpCookie foreign = new HttpCookie("global_only", "synthetic"); foreign.setPath("/"); global.getCookieStore().add(new URI(base), foreign);
            check(!read(first, base + "/echo").contains("global_only"), "Gold request does not inherit unrelated global cookies");
            JSONObject result = (JSONObject) GoldAccountBoundaryChecks.request(base + "/html", Collections.emptyMap());
            check(result.optInt("code") == 200 && html.get() == 2, "actual Gold JSON GET retries HTML challenge once using its own cookie jar");
            result = (JSONObject) GoldAccountBoundaryChecks.request(base + "/gzip", Collections.singletonMap("Accept-Encoding", "gzip"));
            check(result.optString("data").equals("synthetic"), "actual Gold JSON path still decodes explicit gzip response");
            Map<String,String> auth = new HashMap<>(); auth.put("authorization", "synthetic-token"); auth.put("deviceId", "synthetic-device");
            try (GoldHttpTransport.Reply response = first.execute(base + "/external", "GET", null, auth, () -> true)) {
                check(response.code() == 200 && forwardedAuth.get() == null && forwardedDevice.get() == null,
                        "cross-origin redirect strips token and device headers");
            }
            int targetBefore = target.get(); boolean failed = false;
            try { GoldAccountBoundaryChecks.request(base + "/post", Collections.emptyMap(), "POST"); }
            catch (IOException expected) { failed = true; }
            check(failed && post.get() == 1 && target.get() == targetBefore, "redirected POST cannot replay SMS/login or falsely report accepted response");
            post.set(0); failed = false;
            try { GoldAccountBoundaryChecks.request(base + "/lost-post", Collections.emptyMap(), "POST"); }
            catch (IOException expected) { failed = true; }
            check(failed && post.get() == 1, "lost POST response is not automatically retried by transport");
            RequestScope scope = new RequestScope(); scope.call(() -> read(first, base + "/echo"));
            check(scope.cancelListeners.isEmpty() && scope.connections.isEmpty(), "completed response unregisters cancellation hook");
            cookieLimits();
        } finally { GoldAccountBoundaryChecks.detach(activity); server.stop(0); other.stop(0); }
        System.out.println("ALL PASS GoldTransportChecks: " + checks + "; loopback only, synthetic cookies/account state");
    }
    static void cookieLimits() {
        GoldHttpTransport.CookieStore jar = new GoldHttpTransport.CookieStore();
        HttpUrl http = HttpUrl.get("http://fixture.invalid/a"), https = HttpUrl.get("https://fixture.invalid/private/a");
        List<Cookie> cookies = new ArrayList<>();
        for (int i = 0; i < 140; i++) cookies.add(new Cookie.Builder().name("synthetic" + i).value("value").hostOnlyDomain("fixture.invalid").build());
        jar.save(cookies); check(jar.count() == 128 && jar.bytes() <= GoldHttpTransport.CookieStore.MAX_BYTES, "cookie entry and payload budgets enforced");
        StringBuilder huge = new StringBuilder(); for (int i = 0; i < 5000; i++) huge.append('x');
        jar.save(Collections.singletonList(new Cookie.Builder().name("huge").value(huge.toString()).hostOnlyDomain("fixture.invalid").build()));
        check(jar.count() == 128, "oversized individual cookie rejected");
        GoldHttpTransport.CookieStore isolated = new GoldHttpTransport.CookieStore();
        isolated.save(Arrays.asList(new Cookie.Builder().name("secure").value("synthetic").hostOnlyDomain("fixture.invalid").path("/private").secure().build(),
                new Cookie.Builder().name("other").value("synthetic").hostOnlyDomain("other.invalid").build()));
        check(isolated.load(http).isEmpty() && isolated.load(https).size() == 1, "cookie host/path/secure rules preserved");
        isolated.save(Collections.singletonList(new Cookie.Builder().name("secure").value("deleted").hostOnlyDomain("fixture.invalid").path("/private").expiresAt(0).build()));
        check(isolated.load(https).isEmpty(), "expired cookie removes prior value");
    }
}
