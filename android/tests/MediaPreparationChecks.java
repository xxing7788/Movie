package com.pilipala.marcomovie;

import com.pilipala.catpaw.CatPawHost;
import com.sun.net.httpserver.HttpServer;
import java.lang.reflect.Field;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONObject;

/** Real bounded HTTP probes plus the exact preparation policy, no real source/account/device. */
public final class MediaPreparationChecks {
    static int checks;
    static void check(boolean ok, String label) {
        if (!ok) throw new AssertionError(label);
        checks++; System.out.println("PASS " + label);
    }
    static String repeat(char c) { char[] chars = new char[64]; Arrays.fill(chars, c); return new String(chars); }
    static boolean fast(String declared, boolean known, boolean owned) {
        return MediaPreparationPolicy.fastPath(false, false, declared, false, false, known, true, owned);
    }
    static String classify(String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        return MediaContentProbe.classify(bytes, bytes.length, "application/dash+xml");
    }

    public static void main(String[] args) throws Exception {
        check(!fast(null, false, true), "opaque owned proxy must probe instead of treating DASH as MP4");
        check(!fast(null, true, true), "original MKV display filename cannot suppress proxy probing");
        check(!fast("video/mp4", true, true), "owned proxy can override incorrect MP4 declaration using actual bytes");
        check(!fast(MediaContentProbe.HLS, false, true), "opaque declared HLS proxy also validates actual container bytes");
        check(fast(null, true, false), "external signed cloud file retains no-probe fast path");
        check(fast("video/mp4", false, false), "external explicitly declared media retains fast path");
        check(MediaPreparationPolicy.fastPath(false, true, null, false, false, false, true, true),
                "live playback keeps original startup behavior");
        check(MediaPreparationPolicy.fastPath(false, false, null, true, false, false, true, true),
                "explicit m3u8 path already routes to HLS without a duplicate probe");
        check(MediaPreparationPolicy.fastPath(false, false, null, false, true, false, true, true),
                "explicit mpd path already routes to DASH without a duplicate probe");
        check(!MediaPreparationPolicy.fastPath(true, false, "audio/mpeg", false, false, true, true, true),
                "disguised iso/mp3 retains positive prefix detection");
        check(!MediaPreparationPolicy.fastPath(false, false, null, false, false, false, false, false),
                "ordinary ambiguous external address still uses existing bounded probe");
        for (String invalid : Arrays.asList("application/json", "text/html", "text/plain", "image/png",
                "application/octet-stream", "binary/octet-stream"))
            check(MediaOptions.mime(new JSONObject().put("mimeType", invalid)) == null,
                    "non-media declaration cannot disable detection: " + invalid);
        check(MediaContentProbe.DASH.equals(MediaOptions.mime(new JSONObject().put("mimeType", "text/plain")
                .put("format", "dash"))), "generic higher-priority hint cannot hide a valid DASH format");
        check(MediaContentProbe.HLS.equals(MediaOptions.mime(new JSONObject().put("type", "application/mpegurl"))),
                "application/mpegurl alias uses canonical Media3 HLS MIME");
        check(MediaContentProbe.DASH.equals(MediaOptions.mime(new JSONObject().put("mimeType", "APPLICATION/DASH+XML; charset=utf-8"))),
                "DASH MIME parameters/case normalize correctly");
        check("video/mp4".equals(MediaOptions.mime(new JSONObject().put("type", "video/mp4"))),
                "real container metadata is retained");
        check(MediaContentProbe.DASH.equals(classify("\ufeff<?xml version=\"1.0\"?>\n<!--ok-->\n<dash:MPD xmlns:dash=\"urn:mpeg:dash:schema:mpd:2011\">")),
                "namespaced MPD with BOM/declaration/comments is recognized");
        check(classify("<html><body><dash:MPD>error</dash:MPD></body></html>") == null,
                "HTML containing an MPD string is never classified as DASH");

        Field endpoint = CatPawHost.class.getDeclaredField("endpoint"); endpoint.setAccessible(true);
        Object oldEndpoint = endpoint.get(null); int oldPort = ProxyAddress.port; String oldToken = ProxyAddress.token;
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger calls = new AtomicInteger(), correctRange = new AtomicInteger(), originLeak = new AtomicInteger();
        String secret = repeat('a'), bundle = repeat('b');
        server.createContext("/", exchange -> {
            calls.incrementAndGet();
            if ("bytes=0-511".equals(exchange.getRequestHeaders().getFirst("Range"))) correctRange.incrementAndGet();
            if (exchange.getRequestHeaders().getFirst("Origin") != null) originLeak.incrementAndGet();
            String path = exchange.getRequestURI().getPath();
            String type = "application/dash+xml; charset=utf-8";
            byte[] body = ("<?xml version=\"1.0\"?><MPD xmlns=\"urn:mpeg:dash:schema:mpd:2011\">"
                    + String.join("", Collections.nCopies(600, "<Period/>")) + "</MPD>").getBytes(StandardCharsets.UTF_8);
            if (path.endsWith("/hls")) { type = "application/octet-stream"; body = "#EXTM3U\n#EXT-X-ENDLIST\n".getBytes(StandardCharsets.UTF_8); }
            if (path.endsWith("/json")) body = "{\"code\":401,\"msg\":\"synthetic\"}".getBytes(StandardCharsets.UTF_8);
            if (path.endsWith("/file")) { type = "application/x-mpegURL"; body = new byte[]{0,0,0,24,'f','t','y','p','i','s','o','m'}; }
            exchange.getResponseHeaders().set("Content-Type", type);
            exchange.sendResponseHeaders(200, body.length);
            try { exchange.getResponseBody().write(body); } catch (java.io.IOException clientClosedEarly) {}
            finally { exchange.close(); }
        });
        server.start();
        try {
            String root = "http://127.0.0.1:" + server.getAddress().getPort();
            endpoint.set(null, root + "/" + secret);
            String owned = root + "/" + secret + "/" + bundle + "/spider/biliys/3/proxy/dash";
            check(CatPawHost.ownsPlaybackAddress(owned), "current native CatPaw capability is positively identified");
            check(!CatPawHost.ownsPlaybackAddress(owned.replace(secret, repeat('c'))), "wrong CatPaw secret cannot trigger proxy policy");
            check(!CatPawHost.ownsPlaybackAddress(owned.replace(bundle, "invalid")), "wrong bundle namespace is rejected");
            check(!CatPawHost.ownsPlaybackAddress(owned.replace("127.0.0.1", "remote.invalid")), "remote address is not owned");
            check(!CatPawHost.ownsPlaybackAddress(owned.replace("/proxy/dash", "/../proxy/dash")), "dot traversal cannot trigger policy");
            Map<String,String> original = new LinkedHashMap<>(); original.put("Origin", "https://synthetic.invalid");
            original.put("Referer", "https://synthetic.invalid/"); original.put("User-Agent", "synthetic-test");
            Map<String,String> headers = PlaybackRequestHeaders.forAddress(owned, original);
            check(!headers.containsKey("Origin") && original.containsKey("Origin"), "probe shares scoped playback header handling without mutating source");
            check(MediaContentProbe.DASH.equals(MediaContentProbe.probe(new URL(owned), headers, "test", null)),
                    "real 200 MPD on extensionless native proxy routes to DASH");
            check(MediaContentProbe.HLS.equals(MediaContentProbe.probe(new URL(owned.replace("/dash", "/hls")), headers, "test", null)),
                    "same extensionless proxy family also identifies HLS");
            check(MediaContentProbe.probe(new URL(owned.replace("/dash", "/json")), headers, "test", null) == null,
                    "DASH-labelled JSON error is not accepted as playable MPD");
            check("video/mp4".equals(MediaContentProbe.probe(new URL(owned.replace("/dash", "/file")), headers, "test", null)),
                    "actual MP4 signature wins wrong HLS declaration");
            check(calls.get() == 4 && correctRange.get() == 4 && originLeak.get() == 0,
                    "exactly one bounded Range GET per probe; browser Origin never leaks");
            ProxyAddress.port = server.getAddress().getPort(); ProxyAddress.token = "synthetic-session";
            String csp = root + "/proxy?do=fixture&_mm_token=synthetic-session";
            check(ProxyAddress.ownsPlaybackAddress(csp), "authenticated CSP local proxy receives same detection policy");
            check(!ProxyAddress.ownsPlaybackAddress(csp + "&_mm_token=synthetic-session"), "duplicate CSP capability rejected");
            check(!ProxyAddress.ownsPlaybackAddress(csp.replace("synthetic-session", "wrong")), "wrong CSP capability rejected");
            check(!ProxyAddress.ownsPlaybackAddress(csp.replace("http://", "http://user@")), "userinfo address cannot claim local ownership");
            String source = new String(Files.readAllBytes(Paths.get(args[0], "android/src/main/java/com/pilipala/marcomovie/MoviePlayer.java")), StandardCharsets.UTF_8);
            check(source.contains("MediaPreparationPolicy.fastPath(")
                            && source.contains("CatPawHost.ownsPlaybackAddress(address.toString())")
                            && source.contains("ProxyAddress.ownsPlaybackAddress(address.toString())"),
                    "real preparation entry point uses tested CatPaw/CSP media routing policy");
        } finally {
            endpoint.set(null, oldEndpoint); ProxyAddress.port = oldPort; ProxyAddress.token = oldToken; server.stop(0);
        }
        System.out.println("ALL PASS MediaPreparationChecks: " + checks + " checks; synthetic HTTP only");
    }
}
