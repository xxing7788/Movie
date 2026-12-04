package com.pilipala.marcomovie;

import android.net.Uri;
import androidx.media3.common.C;
import androidx.media3.datasource.*;
import androidx.media3.datasource.okhttp.OkHttpDataSource;
import com.sun.net.httpserver.HttpServer;
import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import okhttp3.OkHttpClient;

/** Pinned, real Media3/OkHttp wire requests against a strict synthetic range server. */
public final class ChunkedRangeHeaderChecks {
    static int checks;
    static void check(boolean ok, String label) {
        if (!ok) throw new AssertionError(label);
        checks++;
    }
    static final long TOTAL = 40L * 1024 * 1024 * 1024;
    static final String REGRESSION = "resumed Media3 OkHttp request must carry exactly one Range header";

    public static void main(String[] args) throws Exception {
        boolean before = args.length > 0 && args[0].equals("--before");
        List<List<String>> seen = Collections.synchronizedList(new ArrayList<>());
        List<String> contexts = Collections.synchronizedList(new ArrayList<>());
        ExecutorService workers = Executors.newCachedThreadPool();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(workers);
        server.createContext("/progressive", ex -> {
            List<String> values = ex.getRequestHeaders().get("Range");
            seen.add(values == null ? Collections.emptyList() : new ArrayList<>(values));
            contexts.add(ex.getRequestHeaders().getFirst("X-Synthetic-Context"));
            String range = values != null && values.size() == 1 ? values.get(0) : "";
            if (!range.matches("bytes=[0-9]+-")) {
                ex.getResponseHeaders().set("Content-Range", "bytes */" + TOTAL);
                ex.sendResponseHeaders(416, -1); ex.close(); return;
            }
            long start = Long.parseLong(range.substring(6, range.length() - 1));
            int length = (int) Math.min(1024, TOTAL - start);
            ex.getResponseHeaders().set("Content-Type", "video/mp4");
            ex.getResponseHeaders().set("Content-Range", "bytes " + start + "-" + (start + length - 1) + "/" + TOTAL);
            byte[] bytes = new byte[length];
            for (int i = 0; i < length; i++) bytes[i] = (byte) ((start + i) % 251);
            ex.sendResponseHeaders(206, length);
            try (OutputStream out = ex.getResponseBody()) { out.write(bytes); }
            finally { ex.close(); }
        });
        server.start();
        OkHttpClient client = new OkHttpClient.Builder().proxy(Proxy.NO_PROXY)
                .connectTimeout(3, TimeUnit.SECONDS).readTimeout(3, TimeUnit.SECONDS).build();
        try {
            Uri uri = Uri.parse("http://127.0.0.1:" + server.getAddress().getPort() + "/progressive");
            for (long start : new long[]{981940, 1048783, 0, 39L * 1024 * 1024 * 1024}) {
                for (boolean stale : new boolean[]{false, true}) {
                    Map<String,String> headers = new LinkedHashMap<>();
                    if (stale) headers.put("rAnGe", "bytes=2-3");
                    headers.put("X-Synthetic-Context", "retained");
                    DataSpec spec = new DataSpec.Builder().setUri(uri).setPosition(start)
                            .setHttpRequestHeaders(headers).build();
                    DataSource inner = new OkHttpDataSource.Factory(client).createDataSource();
                    DataSource source = before ? inner : new MoviePlayer.ChunkedProxyDataSource(inner);
                    int initial = seen.size();
                    try {
                        if (before) {
                            java.lang.reflect.Method method = Class.forName("com.pilipala.marcomovie.ChunkedRangeBefore")
                                    .getMethod("buildChunkSpec", DataSpec.class, long.class);
                            spec = (DataSpec) method.invoke(null, spec, start);
                        }
                        long available;
                        try { available = source.open(spec); }
                        catch (HttpDataSource.InvalidResponseCodeException failure) {
                            if (failure.responseCode == 416) {
                                List<String> rejected = seen.get(seen.size() - 1);
                                check(rejected.size() == 2 && rejected.get(0).equals("bytes=" + start + "-")
                                        && rejected.get(0).equals(rejected.get(1)), "strict server rejected the two identical range fields");
                                System.out.println("SYNTHETIC observed duplicate Range fields: " + rejected.size());
                            }
                            check(failure.responseCode != 416, REGRESSION); throw failure;
                        }
                        check(available == TOTAL - start, "full remaining length survives partial server replies");
                        byte[] bytes = new byte[2500]; int count = 0;
                        while (count < bytes.length) {
                            int n = source.read(bytes, count, bytes.length - count);
                            if (n < 0) break;
                            count += n;
                        }
                        check(count == bytes.length, "three chunks remain continuous");
                        boolean intact = true;
                        for (int i = 0; i < count; i++) if (bytes[i] != (byte)((start + i) % 251)) intact = false;
                        check(intact, "seek and chunk boundaries preserve exact bytes");
                        for (int i = initial; i < seen.size(); i++) {
                            check(seen.get(i).size() == 1 && seen.get(i).get(0).matches("bytes=[0-9]+-"), REGRESSION);
                            check("retained".equals(contexts.get(i)), "unrelated media context survives every chunk");
                        }
                        check(seen.get(initial).get(0).equals("bytes=" + start + "-"), "wire range starts at requested byte, not stale header");
                    } finally { source.close(); }
                }
            }
            System.out.println("ALL PASS ChunkedRangeHeaderChecks: " + checks + "; actual pinned Media3/OkHttp, synthetic loopback only");
        } finally {
            client.dispatcher().executorService().shutdownNow(); client.connectionPool().evictAll();
            server.stop(0); workers.shutdownNow();
        }
    }
}
