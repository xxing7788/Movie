package com.pilipala.marcomovie;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.net.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import com.sun.net.httpserver.HttpServer;

/** Real HTTP response bodies and cache bytes, never media hardware or a TV. */
public final class PlaybackRepairChecks {
    static int passed;
    static void check(boolean ok, String name) {
        if (!ok) throw new AssertionError(name);
        passed++;
    }
    static void expectIo(IoWork work, String name) throws Exception {
        boolean thrown = false;
        try { work.run(); } catch (IOException expected) { thrown = true; }
        check(thrown, name);
    }
    interface IoWork { void run() throws Exception; }
    public static void main(String[] args) throws Exception {
        if (args.length > 0 && "cache".equals(args[0])) { cache(); return; }
        PlaybackHealth health = new PlaybackHealth(0);
        check(!health.timedOut(0, true, 0), "initial grace");
        check(!health.timedOut(44999, true, 0), "before timeout");
        check(health.timedOut(45000, true, 0), "stationary times out");
        check(!health.timedOut(50000, false, 0), "pause does not time out");
        check(!health.timedOut(200000, false, 0), "background does not time out");
        check(!health.timedOut(200001, true, 0), "foreground gets grace");
        check(!health.timedOut(244999, true, 120000), "seek resets grace");
        check(!health.timedOut(289998, true, 120000), "seek gets full grace");
        check(health.timedOut(289999, true, 120000), "stuck seek times out");
        List<String> routes = new ArrayList<>();
        HlsStreamProxy.rewritePlaylist("#EXTM3U\n#EXT-X-MEDIA:TYPE=AUDIO,URI=\"audio?id=1\"\n"
                + "#EXT-X-KEY:METHOD=AES-128,URI=\"key\"\nenc.ts\n"
                + "#EXT-X-KEY:METHOD=NONE\nplain.ts\n", "https://example.invalid/root/main", false,
                (url, playlist, raw) -> { routes.add(url + "|" + playlist + "|" + raw); return url; });
        check(routes.contains("https://example.invalid/root/audio?id=1|true|false"), "extensionless audio playlist");
        check(routes.contains("https://example.invalid/root/enc.ts|false|true"), "encrypted segment stays raw");
        check(routes.contains("https://example.invalid/root/plain.ts|false|false"), "METHOD=NONE restores TS probing");
        cache();
        System.out.println("PASS PlaybackRepairChecks (" + passed + " checks)");
    }
    static void cache() throws Exception {
        java.lang.reflect.Method exactRead = MediaDiskCache.class.getDeclaredMethod(
                "readExactUpTo", InputStream.class, int.class);
        exactRead.setAccessible(true);
        expectIo(() -> {
            try { exactRead.invoke(null, new ByteArrayInputStream(new byte[17]), 256); }
            catch (java.lang.reflect.InvocationTargetException wrapped) {
                if (wrapped.getCause() instanceof IOException) throw (IOException)wrapped.getCause();
                throw wrapped;
            }
        }, "reject short in-memory media body");
        int b = MediaDiskCache.BLOCK_SIZE;
        byte[] payload = new byte[b * 24 + 137];
        for (int i = 0; i < payload.length; i++) payload[i] = (byte)(i * 31 + (i >> 16));
        AtomicInteger hits = new AtomicInteger(), mode = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
        server.createContext("/movie", ex -> {
            hits.incrementAndGet();
            String r = ex.getRequestHeaders().getFirst("Range");
            long[] range = MediaDiskCache.parseRangeHeader(r, payload.length);
            int start = range == null ? 0 : (int)range[0];
            int end = range == null ? payload.length - 1 : (int)range[1];
            if (mode.get() == 3) end = Math.min(end, start + 65535);
            // mode 1: valid headers but an abruptly truncated response; mode 2: wrong offset.
            if (r != null) {
                int rs = mode.get() == 2 ? start + 1 : start;
                ex.getResponseHeaders().set("Content-Range", "bytes " + rs + "-" + end + "/" + payload.length);
            }
            ex.getResponseHeaders().set("Content-Type", "video/mp4");
            ex.sendResponseHeaders(r == null ? 200 : 206, end - start + 1);
            try (OutputStream out = ex.getResponseBody()) {
                int length = mode.get() == 1 ? Math.min(17, end - start + 1) : end - start + 1;
                out.write(payload, start, length);
            } catch (IOException ignored) {} finally { ex.close(); }
        });
        server.start();
        File root = Files.createTempDirectory("mm-playback-repair-").toFile();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/movie";
            MediaDiskCache cache = new MediaDiskCache(root, b * 4L);
            MediaDiskCache.Meta meta = new MediaDiskCache.Meta();
            meta.contentLength = payload.length;
            MediaDiskCache.Session session = new MediaDiskCache.Session("s", url, Collections.emptyMap(), "content");
            File entry = new File(root, session.cacheKey); entry.mkdirs();
            mode.set(1);
            expectIo(() -> cache.getOrFetchBlock(session, entry, meta, 0), "reject truncated body");
            check(!new File(entry,"b_0.bin").exists(), "never persist truncated body");
            mode.set(2);
            expectIo(() -> cache.getOrFetchBlock(session, entry, meta, 0), "reject mismatched Content-Range");
            check(!new File(entry,"b_0.bin").exists(), "never persist wrong range");
            mode.set(0);
            Files.write(new File(entry,"b_0.bin").toPath(), new byte[] {1,2,3});
            byte[] first = cache.getOrFetchBlock(session, entry, meta, 0);
            check(Arrays.equals(first, Arrays.copyOfRange(payload,0,b)), "refetch old poisoned cache");
            int before = hits.get();
            byte[] again = cache.getOrFetchBlock(session, entry, meta, 0);
            check(Arrays.equals(again,first) && hits.get() == before, "replay uses complete cached block");
            byte[] last = cache.getOrFetchBlock(session, entry, meta, 24);
            check(Arrays.equals(last, Arrays.copyOfRange(payload,24*b,payload.length)), "short final block is valid");
            mode.set(3);
            byte[] clamped = cache.getOrFetchBlock(session, entry, meta, 23);
            check(Arrays.equals(clamped, Arrays.copyOfRange(payload,23*b,24*b)), "chain server-clamped partial ranges");
            mode.set(0);
            // A long-running response has not reached EOF, but quota must still be enforced.
            for (int i=1; i<=20; i++) {
                byte[] data = cache.getOrFetchBlock(session, entry, meta, i);
                check(Arrays.equals(data,Arrays.copyOfRange(payload,i*b,(i+1)*b)), "range content " + i);
                check(cache.totalCachedBytes() <= b*4L + b*16L, "bounded in-flight cache " + i);
            }
            cache.trimIfNeeded();
            check(cache.totalCachedBytes() <= b*4L, "exact cache cap after trim");
            Map<String,String> h1 = new LinkedHashMap<>(); h1.put("Authorization","account-one");
            Map<String,String> h2 = new LinkedHashMap<>(); h2.put("Authorization","account-two");
            String local1 = cache.register(url,h1), local2 = cache.register(url,h2);
            String id1 = local1.split("/kcache/")[1].split("\\?")[0];
            String id2 = local2.split("/kcache/")[1].split("\\?")[0];
            check(!cache.getSession(id1).cacheKey.equals(cache.getSession(id2).cacheKey), "account cache isolation");
        } finally {
            server.stop(0);
            try (java.util.stream.Stream<java.nio.file.Path> paths = Files.walk(root.toPath())) {
                paths.sorted(Comparator.reverseOrder()).forEach(path -> { try { Files.deleteIfExists(path); } catch(IOException e) {} });
            }
        }
    }
}
