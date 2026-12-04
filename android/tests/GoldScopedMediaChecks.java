package com.pilipala.marcomovie;

import com.sun.net.httpserver.HttpServer;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.json.JSONObject;

/** Actual HLS/cache/probe and cookie client over loopback, without real accounts or decoders. */
public final class GoldScopedMediaChecks {
    static int checks;
    static void check(boolean value, String label) { if (!value) throw new AssertionError(label); checks++; }
    static byte[] ts() { byte[] value = new byte[188 * 16]; for (int i = 0; i < 16; i++) value[i * 188] = 0x47; return value; }
    static byte[] bytes(InputStream input) throws IOException { ByteArrayOutputStream out = new ByteArrayOutputStream(); byte[] b = new byte[8192]; int n; while ((n = input.read(b)) != -1) out.write(b, 0, n); return out.toByteArray(); }
    static byte[] fetch(String address, String range) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(address).openConnection(java.net.Proxy.NO_PROXY);
        connection.setConnectTimeout(2000); connection.setReadTimeout(3000);
        if (range != null) connection.setRequestProperty("Range", range);
        try { return bytes(connection.getInputStream()); } finally { connection.disconnect(); }
    }
    static Map<String,String> headers(MainActivity a, String url) throws Exception {
        JSONObject wire = new JSONObject().put("url", url); GoldEngine.bindMedia(wire, a.goldAccountBinding);
        Cms.Site site = new Cms.Site(); site.key = GoldEngine.KEY; site.api = GoldEngine.PREFIX;
        Cms.Episode resolved = MediaOptions.episode(site, new Cms.Episode(), wire);
        return GoldMediaContext.bindHeaders(resolved.headers, resolved.media);
    }
    static String sid(String address) { String path = URI.create(address).getPath(); return path.substring(path.lastIndexOf('/') + 1); }
    public static void main(String[] args) throws Exception {
        CookieManager processCookies = new CookieManager(); CookieHandler.setDefault(processCookies);
        byte[] payload = new byte[700000]; for (int i = 0; i < payload.length; i++) payload[i] = (byte) (i % 251);
        payload[4]='f'; payload[5]='t'; payload[6]='y'; payload[7]='p';
        AtomicInteger fileReads = new AtomicInteger(), secretHeaders = new AtomicInteger();
        CountDownLatch slowStarted = new CountDownLatch(1), tail = new CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api", e -> {
            String profile = "private".equals(e.getRequestURI().getQuery()) ? "private" : "public";
            e.getResponseHeaders().add("Set-Cookie", "gold_media=" + profile + "; Path=/");
            GoldTransportChecks.respond(e, 200, "{\"code\":200}");
        });
        server.createContext("/", e -> {
            for (String key : e.getRequestHeaders().keySet()) if (key.toLowerCase(Locale.ROOT).contains("gold") || key.startsWith("_")) secretHeaders.incrementAndGet();
            String cookie = e.getRequestHeaders().getFirst("Cookie");
            if (cookie == null || !cookie.contains("gold_media=")) { GoldTransportChecks.respond(e, 401, "cookie missing"); return; }
            String path = e.getRequestURI().getPath();
            if (path.equals("/slow.m3u8")) { GoldTransportChecks.respond(e,200,"#EXTM3U\n#EXT-X-TARGETDURATION:4\n#EXTINF:4,\nslow.ts\n#EXT-X-ENDLIST\n"); return; }
            if (path.equals("/slow.ts")) {
                byte[] data=ts(); e.sendResponseHeaders(200,data.length);
                try {
                    e.getResponseBody().write(data,0,188*4); e.getResponseBody().flush(); slowStarted.countDown();
                    tail.await(8,TimeUnit.SECONDS); e.getResponseBody().write(data,188*4,data.length-188*4);
                } catch (Exception cancelled) { } finally { e.close(); } return;
            }
            if (path.equals("/movie.m3u8")) {
                e.getResponseHeaders().add("Set-Cookie", "media_refresh=ok; Path=/");
                GoldTransportChecks.respond(e, 200, "#EXTM3U\n#EXT-X-TARGETDURATION:4\n#EXT-X-KEY:METHOD=AES-128,URI=\"secret.key\"\n#EXTINF:4,\nclip.ts\n#EXT-X-ENDLIST\n"); return;
            }
            byte[] data = path.equals("/clip.ts") ? ts() : path.equals("/secret.key") ? new byte[] {1,2,3,4,5,6,7,8} : payload;
            if (path.equals("/file.mp4") && cookie.contains("gold_media=private")) {
                data = payload.clone(); for (int i=0;i<data.length;i++) data[i]^=0x55;
            }
            if (path.equals("/clip.ts") && !cookie.contains("media_refresh=ok")) { GoldTransportChecks.respond(e, 403, "refresh cookie missing"); return; }
            if (path.equals("/file.mp4")) fileReads.incrementAndGet();
            int start = 0, end = data.length - 1; String range = e.getRequestHeaders().getFirst("Range");
            if (range != null) {
                String[] interval = range.substring(6).split("-", -1); start = Integer.parseInt(interval[0]);
                if (interval.length > 1 && !interval[1].isEmpty()) end = Math.min(end, Integer.parseInt(interval[1]));
                e.getResponseHeaders().add("Content-Range", "bytes " + start + "-" + end + "/" + data.length);
            }
            e.getResponseHeaders().add("Accept-Ranges", "bytes");
            e.getResponseHeaders().add("Content-Type", path.endsWith(".mp4") ? "video/mp4" : "application/octet-stream");
            e.sendResponseHeaders(range == null ? 200 : 206, end - start + 1);
            try { e.getResponseBody().write(data, start, end - start + 1); } catch (IOException cancelled) { } finally { e.close(); }
        });
        server.start(); String base = "http://127.0.0.1:" + server.getAddress().getPort();
        GoldReloginChecks.PrefsFixture publicPrefs = new GoldReloginChecks.PrefsFixture();
        publicPrefs.values.put(Prefs.GOLD_TOKEN, "synthetic-token"); publicPrefs.values.put(Prefs.GOLD_DEVICE, "synthetic-device");
        MainActivity activity = GoldAccountBoundaryChecks.activity(publicPrefs), replacement = null;
        LocalProxy proxy = new LocalProxy(null, new Cms.Config()); List<String> hls = new ArrayList<>();
        try {
            GoldAccountBoundaryChecks.request(base + "/api", Collections.emptyMap());
            Map<String,String> scoped = headers(activity, base + "/movie.m3u8"); GoldMediaContext context = GoldMediaContext.fromHeaders(scoped);
            check(context != null && scoped.isEmpty(), "media identity travels as private map metadata, not a wire header");
            String playlist = HlsStreamProxy.register(base + "/movie.m3u8", scoped, false); hls.add(playlist);
            String rewritten = new String(fetch(playlist, null), StandardCharsets.UTF_8);
            String segment = null, key = null;
            for (String line : rewritten.split("\n")) {
                if (line.startsWith("#EXT-X-KEY:")) { int at = line.indexOf("URI=\""); key = line.substring(at + 5, line.indexOf('"', at + 5)); }
                if (!line.isEmpty() && !line.startsWith("#")) segment = line;
            }
            check(segment != null && Arrays.equals(fetch(segment, null), ts()), "rewritten HLS segment receives updated same-profile cookie and exact media bytes");
            check(key != null && Arrays.equals(fetch(key, null), new byte[] {1,2,3,4,5,6,7,8}), "HLS key URL receives scoped cookie without changing opaque bytes");
            String raw = HlsStreamProxy.registerStream(base + "/file.mp4", scoped); hls.add(raw);
            check(Arrays.equals(fetch(raw, "bytes=1024-4095"), Arrays.copyOfRange(payload,1024,4096)), "native raw media relay preserves real seek Range and response bytes");
            MediaDiskCache cache = MediaDiskCache.getInstance(Files.createTempDirectory("gold-media-cache").toFile(), 16);
            String cached = cache.register(base + "/file.mp4", scoped); String publicKey = cache.getSession(sid(cached)).cacheKey;
            byte[] range = fetch(cached, "bytes=8192-12287"); int afterFirst = fileReads.get();
            check(Arrays.equals(range, Arrays.copyOfRange(payload,8192,12288)), "authenticated block cache preserves requested byte range");
            check(Arrays.equals(fetch(cached, "bytes=8192-12287"), range) && fileReads.get() == afterFirst, "same-account media cache still serves hits without a second upstream request");
            OkHttpClient mediaClient = context.client(new OkHttpClient(), base + "/file.mp4");
            try (Response response = mediaClient.newCall(new Request.Builder().url(base + "/file.mp4").header("Range","bytes=3-12").build()).execute()) {
                check(response.code() == 206 && Arrays.equals(response.body().bytes(), Arrays.copyOfRange(payload,3,13)), "direct Exo media client retains scoped cookies and exact ranges");
            }
            String mime = MediaContentProbe.probe(new URL(base + "/file.mp4"), scoped, "Synthetic", new RequestScope());
            check("video/mp4".equals(mime), "bounded probe receives scoped cookie and recognizes real media prefix");
            check(secretHeaders.get() == 0 && CookieHandler.getDefault() == processCookies && processCookies.getCookieStore().getCookies().isEmpty(),
                    "context IDs and cookies do not leak through reserved headers or global store");
            String slowPlaylist=HlsStreamProxy.register(base+"/slow.m3u8",scoped,false);hls.add(slowPlaylist);
            String slowSegment=null;for(String line:new String(fetch(slowPlaylist,null),StandardCharsets.UTF_8).split("\n"))if(!line.isEmpty()&&!line.startsWith("#"))slowSegment=line;
            final String slowAddress=slowSegment;CompletableFuture<Integer> firstByte=new CompletableFuture<>();
            ExecutorService reader=Executors.newSingleThreadExecutor();
            try {
                Future<byte[]> streamed=reader.submit(()->{
                    HttpURLConnection connection=(HttpURLConnection)new URL(slowAddress).openConnection(java.net.Proxy.NO_PROXY);connection.setReadTimeout(5000);
                    try(InputStream input=connection.getInputStream()){
                        int value=input.read();firstByte.complete(value);ByteArrayOutputStream data=new ByteArrayOutputStream();if(value>=0)data.write(value);data.write(bytes(input));return data.toByteArray();
                    }finally{connection.disconnect();}
                });
                check(slowStarted.await(2,TimeUnit.SECONDS)&&firstByte.get(1500,TimeUnit.MILLISECONDS)>=0,"scoped HLS forwards confirmed media prefix before slow upstream tail");
                tail.countDown();check(Arrays.equals(streamed.get(3,TimeUnit.SECONDS),ts()),"scoped streaming completes with exact bytes after tail resumes");
            }finally{tail.countDown();reader.shutdownNow();}

            GoldEngine.saveToken(activity.goldAccountBinding, "synthetic-token");
            check(!context.valid(), "same-token re-login invalidates previous media revision");
            boolean rejected = false; try { fetch(playlist, null); } catch (IOException expected) { rejected = true; }
            check(rejected && cache.getSession(sid(cached)) == null, "re-login removes old HLS and cached routes");
            Map<String,String> fresh = headers(activity, base + "/file.mp4");
            String reused = cache.register(base + "/file.mp4", fresh);
            check(cache.getSession(sid(reused)).cacheKey.equals(publicKey), "same account/device retains its cache partition across re-login");

            GoldReloginChecks.PrefsFixture privatePrefs = new GoldReloginChecks.PrefsFixture();
            privatePrefs.values.putAll(publicPrefs.values);
            replacement = GoldAccountBoundaryChecks.activity(privatePrefs); GoldEngine.detach(replacement); replacement.privateMode = true; GoldEngine.attach(replacement);
            GoldAccountBoundaryChecks.request(base + "/api?private", Collections.emptyMap());
            Map<String,String> privateHeaders = headers(replacement, base + "/file.mp4");
            String privateCached = cache.register(base + "/file.mp4", privateHeaders);
            check(!cache.getSession(sid(privateCached)).cacheKey.equals(publicKey), "public/private cache partitions differ even when token/device values match");
            check(cache.getSession(sid(reused)) == null, "profile replacement revokes earlier cached playback route");
            byte[] privateBytes=Arrays.copyOfRange(payload,0,16); for(int i=0;i<privateBytes.length;i++)privateBytes[i]^=0x55;
            check(Arrays.equals(fetch(privateCached,"bytes=0-15"), privateBytes), "private profile loads its own bytes rather than public cache contents");
            JSONObject foreign = new JSONObject().put("url",base + "/file.mp4").put(GoldMediaContext.OPTION, GoldMediaContext.fromHeaders(privateHeaders).id);
            Cms.Site other = new Cms.Site(); other.key = "not-gold"; other.api = "https://fixture.invalid/api";
            check(!MediaOptions.episode(other, new Cms.Episode(), foreign).media.has(GoldMediaContext.OPTION), "other sources cannot select Gold's reserved account context");
        } finally {
            for (String address : hls) HlsStreamProxy.release(address);
            tail.countDown();proxy.close(); server.stop(0); GoldAccountBoundaryChecks.detach(activity); if (replacement != null) GoldAccountBoundaryChecks.detach(replacement);
        }
        atomicCookieCommit();
        System.out.println("ALL PASS GoldScopedMediaChecks: " + checks + "; actual HLS/cache/probe, loopback synthetic only");
    }
    static void atomicCookieCommit() throws Exception {
        GoldAccountRepository repository = new GoldAccountRepository(); GoldReloginChecks.PrefsFixture prefs = new GoldReloginChecks.PrefsFixture();
        GoldAccountRepository.Binding binding = repository.bind(prefs.prefs); GoldHttpTransport.Current old = repository.guard(repository.snapshot(binding));
        CountDownLatch inside = new CountDownLatch(1), release = new CountDownLatch(1), loginStarted = new CountDownLatch(1);
        AtomicInteger writes = new AtomicInteger(); AtomicReference<Throwable> error = new AtomicReference<>();
        Thread response = new Thread(() -> old.commit(() -> { inside.countDown(); try { release.await(); writes.incrementAndGet(); } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); } }));
        Thread login = new Thread(() -> { loginStarted.countDown(); try { repository.save(binding,"synthetic-token"); } catch (Exception failed) { error.set(failed); } });
        try {
            response.start(); check(inside.await(2,TimeUnit.SECONDS), "cookie response enters repository-guarded commit"); login.start(); loginStarted.await(2,TimeUnit.SECONDS);
            long end = System.nanoTime()+TimeUnit.SECONDS.toNanos(2);
            while (login.getState()!=Thread.State.BLOCKED && System.nanoTime()<end) Thread.sleep(1);
            check(login.getState()==Thread.State.BLOCKED, "account revision cannot change between cookie permission check and write");
        } finally { release.countDown(); response.join(2000); login.join(2000); }
        old.commit(writes::incrementAndGet);
        check(error.get()==null && writes.get()==1, "delayed old-revision cookie response cannot overwrite after new login");
        repository.detach(binding);
    }
}
