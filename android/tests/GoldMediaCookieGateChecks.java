package com.pilipala.marcomovie;

import com.sun.net.httpserver.HttpServer;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.json.JSONObject;

/** Acceptance gate: API-established provider cookies must survive the actual HLS media path. */
public final class GoldMediaCookieGateChecks {
    static void reply(com.sun.net.httpserver.HttpExchange exchange, int code, String body) throws IOException {
        byte[] data = body.getBytes(StandardCharsets.UTF_8); exchange.sendResponseHeaders(code, data.length);
        exchange.getResponseBody().write(data); exchange.close();
    }
    public static void main(String[] args) throws Exception {
        CookieHandler.setDefault(new CookieManager());
        HttpServer origin = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        origin.createContext("/api", exchange -> { exchange.getResponseHeaders().add("Set-Cookie", "gold_media=synthetic; Path=/"); reply(exchange, 200, "{\"code\":200}"); });
        origin.createContext("/movie.m3u8", exchange -> {
            String cookie = exchange.getRequestHeaders().getFirst("Cookie");
            if (cookie == null || !cookie.contains("gold_media=synthetic")) reply(exchange, 401, "synthetic media cookie missing");
            else reply(exchange, 200, "#EXTM3U\n#EXT-X-TARGETDURATION:4\n#EXTINF:4,\nclip.ts\n#EXT-X-ENDLIST\n");
        });
        origin.start(); String base = "http://127.0.0.1:" + origin.getAddress().getPort();
        MainActivity activity = GoldAccountBoundaryChecks.activity(new GoldReloginChecks.PrefsFixture());
        LocalProxy proxy = new LocalProxy(null, new Cms.Config()); String local = null;
        try {
            GoldAccountBoundaryChecks.request(base + "/api", Collections.emptyMap());
            JSONObject wire = new JSONObject().put("url", base + "/movie.m3u8");
            GoldEngine.bindMedia(wire, activity.goldAccountBinding);
            Cms.Site site = new Cms.Site(); site.key = GoldEngine.KEY; site.api = GoldEngine.PREFIX;
            Cms.Episode resolved = MediaOptions.episode(site, new Cms.Episode(), wire);
            Map<String,String> headers = GoldMediaContext.bindHeaders(resolved.headers, resolved.media);
            local = HlsStreamProxy.register(resolved.url, headers, false);
            HttpURLConnection connection = (HttpURLConnection) new URL(local).openConnection(java.net.Proxy.NO_PROXY);
            connection.setReadTimeout(3000); connection.setConnectTimeout(3000);
            String manifest = "";
            try { manifest = Cms.read(connection.getInputStream(), 65536); }
            catch (IOException missing) { /* This must fail the acceptance gate, not become a passing negative control. */ }
            finally { connection.disconnect(); }
            if (!manifest.startsWith("#EXTM3U")) throw new AssertionError("API cookie migration must preserve authenticated HLS media loading");
            System.out.println("ALL PASS GoldMediaCookieGateChecks: actual HLS route retains provider cookie; loopback synthetic only");
        } finally {
            if (local != null) HlsStreamProxy.release(local);
            proxy.close(); origin.stop(0); GoldAccountBoundaryChecks.detach(activity);
        }
    }
}
