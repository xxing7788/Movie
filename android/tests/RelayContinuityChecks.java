package com.pilipala.marcomovie;

import com.sun.net.httpserver.HttpServer;
import java.io.*;
import java.net.InetSocketAddress;
import org.json.JSONArray;
import org.json.JSONObject;
import androidx.media3.common.C;
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy.LoadErrorInfo;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Real loopback responses: measure upstream GET count and the arrival of bytes, not decoder state. */
public final class RelayContinuityChecks {
    private static final AtomicInteger failures = new AtomicInteger();
    private static void check(boolean ok, String message) {
        if (!ok) { failures.incrementAndGet(); System.err.println("FAIL: " + message); }
    }

    private static void routing(File root) throws Exception {
        Cms.Site site = new Cms.Site();
        site.key = "synthetic";
        site.api = "https://catalog.example.invalid";
        Cms.Episode original = new Cms.Episode();
        original.url = site.api + "/watch";
        String base = "https://media.example.invalid";
        JSONObject entry = new JSONObject().put("playUrl", base + "/file").put("format", "hls")
                .put("headers", new JSONObject().put("Referer", site.api));
        Cms.Episode resolved = MediaOptions.episode(site, original, new JSONObject().put("url", entry));
        check(site.api.equals(resolved.headers.get("Referer"))
                && "application/x-mpegURL".equals(MediaOptions.mime(resolved.media)), "single object headers and MIME");
        JSONArray choices = new JSONArray().put(base + "/one.mp4|Authorization=only-first")
                .put(base + "/two.mp4");
        resolved = MediaOptions.episode(site, original, new JSONObject().put("url", choices));
        JSONObject next = MediaOptions.nextQuality(resolved.media, false);
        check("only-first".equals(resolved.headers.get("Authorization")) && next != null
                && !next.getJSONObject("headers").has("Authorization"), "isolate same-host inline headers");
        check(MediaDiskCache.hasSourceRange(Collections.singletonMap("rAnGe", "bytes=5-"))
                && MediaDiskCache.hasSourceRange(Collections.singletonMap("IF-RANGE", "fixture"))
                && !MediaDiskCache.hasSourceRange(Collections.emptyMap()), "source range guard");
        MediaDiskCache instance = MediaDiskCache.getInstance(root, 1);
        String owned = instance.register(base + "/file.mp4", Collections.emptyMap());
        String path = MoviePlayer.ownedRelayPath(owned, owned);
        String id = path.substring("/kcache/".length());
        check(instance.getSession(id) != null, "session registered");
        MediaDiskCache.release(base + path);
        check(instance.getSession(id) != null, "external path cannot close session");
        MediaDiskCache.release(owned);
        MediaDiskCache.release(owned);
        check(instance.getSession(id) == null, "idempotent session removal");
        String playlist = ProxyAddress.base() + "/hls?sid=fixture";
        String segment = ProxyAddress.base() + "/seg?sid=fixture";
        check("/hls".equals(MoviePlayer.ownedRelayPath(playlist, playlist))
                && !"/hls".equals(MoviePlayer.ownedRelayPath(segment, segment))
                && MoviePlayer.ownedRelayPath(null, playlist).isEmpty()
                && MoviePlayer.ownedRelayPath(owned, playlist).isEmpty(), "only the owned playlist bypasses probing as HLS");
        check("loopback".equals(MoviePlayer.briefUrl(playlist))
                && "remote".equals(MoviePlayer.briefUrl(base + "/sensitive/path?key=opaque")), "redacted diagnostics");
        check(PlaybackHealth.recoverLive("live", true, false, true, true)
                && !PlaybackHealth.recoverLive("live", true, true, true, true)
                && !PlaybackHealth.recoverLive("live", true, false, false, true)
                && !PlaybackHealth.recoverLive("live", true, false, true, false)
                && !PlaybackHealth.recoverLive("vod", false, false, true, true), "live EOF excludes replay, pause, background and VOD");
        for (boolean live : new boolean[]{true, false}) {
            MoviePlayer.ResilientLoadErrorPolicy policy = new MoviePlayer.ResilientLoadErrorPolicy(live);
            int limit = live ? 4 : 6;
            check(policy.getRetryDelayMsFor(new LoadErrorInfo(null, null, new IOException(), limit)) > 0
                    && policy.getRetryDelayMsFor(new LoadErrorInfo(null, null, new IOException(), limit+1)) == C.TIME_UNSET,
                    "finite retry budget live=" + live);
        }
    }

    private static void stalePrefetch() throws Exception {
        for (int status : new int[]{408, 502, 504, 401, 403, 429, 200}) {
            try (HlsVodPrefetch jobs = new HlsVodPrefetch(
                    address -> new HlsVodPrefetch.Response(status, null, new byte[0]))) {
                jobs.playlist("test", Arrays.asList("a", "b"));
                jobs.take("a");
                // Await actual completion (not a fixed sleep) so this is a stale response,
                // never a failure of an already claimed request.
                java.lang.reflect.Field field = HlsVodPrefetch.class.getDeclaredField("jobs");
                field.setAccessible(true);
                Object job;
                synchronized (jobs) { job = ((Map<?,?>) field.get(jobs)).get("b"); }
                java.lang.reflect.Field task = job.getClass().getDeclaredField("task");
                task.setAccessible(true);
                ((java.util.concurrent.Future<?>) task.get(job)).get(3, TimeUnit.SECONDS);
                HlsVodPrefetch.Response response = jobs.take("b");
                boolean stale = status == 408 || status == 502 || status == 504;
                check(stale ? response == null : response != null && response.code == status,
                        "speculative response policy " + status);
                if (response != null) response.close();
            }
        }
    }

    public static void main(String[] args) throws Exception {
        int block = MediaDiskCache.BLOCK_SIZE;
        byte[] payload = new byte[block * 4 + 123];
        new Random(111).nextBytes(payload);
        AtomicInteger hits = new AtomicInteger();
        CountDownLatch prefix = new CountDownLatch(1);
        CountDownLatch chunkPrefix = new CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            String mode = ex.getRequestURI().getPath();
            int hit = hits.incrementAndGet();
            String range = ex.getRequestHeaders().getFirst("Range");
            try {
                if (mode.equals("/denied") || (mode.equals("/once") && hit > 1)) {
                    ex.sendResponseHeaders(403, -1); return;
                }
                if (mode.equals("/reject") && hit > 1 && range != null) {
                    ex.sendResponseHeaders(416, -1); return;
                }
                if (mode.equals("/advertised")) ex.getResponseHeaders().set("Accept-Ranges", "bytes");
                if ((mode.equals("/change") || mode.equals("/reject")) && hit == 1) {
                    ex.getResponseHeaders().set("Content-Range", "bytes 0-" + (block-1) + "/" + payload.length);
                    ex.sendResponseHeaders(206, block);
                    ex.getResponseBody().write(payload, 0, block);
                    return;
                }
                if (mode.equals("/nocache")) {
                    if (hit != 1) { ex.sendResponseHeaders(403, -1); return; }
                    ex.getResponseHeaders().set("Content-Range", "bytes 0-1023/1024");
                    ex.sendResponseHeaders(206, 1024);
                    ex.getResponseBody().write(payload, 0, 1024);
                    return;
                }
                if (mode.equals("/chunks")) {
                    ex.sendResponseHeaders(200, 0);
                    OutputStream chunks = ex.getResponseBody();
                    chunks.write(payload, 0, 1024);
                    chunks.flush();
                    try {
                        check(chunkPrefix.await(2, TimeUnit.SECONDS), "chunked prefix buffered until slow tail");
                    } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                    chunks.write(payload, 1024, 1024);
                    return;
                }
                ex.sendResponseHeaders(200, payload.length);
                OutputStream body = ex.getResponseBody();
                if (mode.equals("/slow")) {
                    body.write(payload, 0, 1024);
                    body.flush();
                    try {
                        check(prefix.await(2, TimeUnit.SECONDS), "prefix buffered until slow tail");
                    } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                    body.write(payload, 1024, payload.length - 1024);
                } else body.write(payload);
            } catch (IOException clientClosed) {
                // An old implementation discards its probe response.
            } finally { ex.close(); }
        });
        server.start();
        File root = Files.createTempDirectory("movie-relay-test-").toFile();
        MediaDiskCache cache = new MediaDiskCache(root, block * 16L);
        try {
            for (String mode : Arrays.asList("advertised", "once", "change", "reject", "denied", "slow")) {
                hits.set(0);
                String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/" + mode;
                MediaDiskCache.Session session = new MediaDiskCache.Session(mode, url, Collections.emptyMap(), mode);
                ByteArrayOutputStream wire = new ByteArrayOutputStream() {
                    @Override public synchronized void write(byte[] data, int from, int len) {
                        super.write(data, from, len);
                        if (mode.equals("slow") && size() >= 1024) prefix.countDown();
                    }
                };
                boolean switched = mode.equals("change") || mode.equals("reject");
                int start = switched ? block - 17 : 0;
                int end = switched ? payload.length - 87 : payload.length - 1;
                String requested = switched ? "bytes=" + start + "-" + end : "bytes=0-";
                try (BufferedOutputStream socket = new BufferedOutputStream(wire, 65536)) {
                    cache.serveSession(session, "GET", requested, socket);
                }
                String response = wire.toString("ISO-8859-1");
                int offset = response.indexOf("\r\n\r\n") + 4;
                if (mode.equals("denied")) check(response.startsWith("HTTP/1.1 403"), "propagate rejection");
                else {
                    check(response.startsWith(switched ? "HTTP/1.1 206" : "HTTP/1.1 200"), mode + " response status");
                    check(Arrays.equals(Arrays.copyOfRange(wire.toByteArray(), offset, wire.size()),
                            Arrays.copyOfRange(payload, start, end + 1)), mode + " exact body");
                }
                int expected = switched ? (mode.equals("reject") ? 3 : 2) : 1;
                System.out.println(mode + ": " + hits.get() + " upstream request(s)");
                check(hits.get() == expected, mode + " expected " + expected);
            }
            cache.setMaxBytes(0);
            for (String mode : Arrays.asList("nocache", "chunks")) {
                hits.set(0);
                String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/" + mode;
                MediaDiskCache.Session session = new MediaDiskCache.Session(mode, url, Collections.emptyMap(), mode);
                ByteArrayOutputStream wire = new ByteArrayOutputStream() {
                    @Override public synchronized void write(byte[] data, int from, int len) {
                        super.write(data, from, len);
                        if (mode.equals("chunks") && size() >= 1024) chunkPrefix.countDown();
                    }
                };
                try (BufferedOutputStream socket = new BufferedOutputStream(wire, 65536)) {
                    cache.serveSession(session, "GET", "bytes=0-", socket);
                }
                String response = wire.toString("ISO-8859-1");
                if (mode.equals("chunks")) {
                    check(response.contains("Transfer-Encoding: chunked") && response.endsWith("0\r\n\r\n"),
                            "complete chunked framing");
                } else {
                    int offset = response.indexOf("\r\n\r\n") + 4;
                    check(Arrays.equals(Arrays.copyOfRange(wire.toByteArray(), offset, wire.size()),
                            Arrays.copyOf(payload, 1024)), "cache write optional: use probe bytes directly");
                }
                check(hits.get() == 1, mode + " one upstream request");
            }
            routing(root);
            stalePrefetch();
        } finally { server.stop(0); cache.clear(); root.delete(); }
        if (failures.get() != 0) throw new AssertionError(failures + " failures");
        System.out.println("PASS RelayContinuityChecks");
    }
}
