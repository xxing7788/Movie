package com.pilipala.marcomovie;

import java.io.Closeable;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.json.JSONObject;

/**
 * Persistent 256 KiB block-aligned HTTP Range disk cache for direct VOD streams.
 *
 * <p>Stores blocks on disk under {@code <cacheDir>/media-cache/<sha256>/b_<index>.bin} with
 * bounded LRU eviction, full HTTP 206 Range serving, and automatic 416 non-Range fallback for
 * upstream servers that reject partial requests.
 */
public final class MediaDiskCache {
    public static final int BLOCK_SIZE = 256 * 1024;
    private static final int MAX_SESSIONS = 64;
    private static volatile MediaDiskCache shared;

    static final class Session {
        final String id;
        final String url;
        final Map<String, String> headers;
        final String cacheKey;
        Runnable accountCleanup;

        Session(String id, String url, Map<String, String> headers, String cacheKey) {
            this.id = id;
            this.url = url;
            this.headers =
                    headers == null
                            ? Collections.emptyMap()
                            : GoldMediaContext.immutableHeaders(headers);
            this.cacheKey = cacheKey;
        }
        void close() {
            GoldMediaContext context = GoldMediaContext.fromHeaders(headers);
            if (context != null && accountCleanup != null) context.offClose(accountCleanup);
        }
    }

    static final class Meta {
        long contentLength = -1L;
        String contentType = "application/octet-stream";
        boolean rangeSupported = true;
        // Only on a fresh probe, never persisted in the JSON metadata.
        byte[] firstBlock;
    }

    private final File rootDir;
    private volatile long maxBytes;
    private int blocksSinceTrim;
    private final Map<String, Session> sessions =
            Collections.synchronizedMap(
                    new LinkedHashMap<String, Session>(32, 0.75f, true) {
                        @Override
                        protected boolean removeEldestEntry(Map.Entry<String, Session> eldest) {
                            if (size() <= MAX_SESSIONS) return false;
                            eldest.getValue().close(); return true;
                        }
                    });

    public MediaDiskCache(File rootDir, long maxBytes) {
        this.rootDir = rootDir;
        this.maxBytes = Math.max(0L, maxBytes);
        if (this.rootDir != null && !this.rootDir.exists()) {
            this.rootDir.mkdirs();
        }
    }

    public static MediaDiskCache getInstance(File cacheDir, int maxMb) {
        long cap = Math.max(0L, (long) maxMb) * 1024L * 1024L;
        MediaDiskCache existing = shared;
        if (existing != null) {
            existing.setMaxBytes(cap);
            return existing;
        }
        synchronized (MediaDiskCache.class) {
            if (shared == null) {
                shared = new MediaDiskCache(new File(cacheDir, "media-cache"), cap);
            } else {
                shared.setMaxBytes(cap);
            }
            return shared;
        }
    }

    static MediaDiskCache currentInstance() {
        return shared;
    }

    public void setMaxBytes(long bytes) {
        this.maxBytes = Math.max(0L, bytes);
    }

    public long getMaxBytes() {
        return maxBytes;
    }

    static boolean hasSourceRange(Map<String, String> headers) {
        if (headers != null) for (String name : headers.keySet())
            if ("Range".equalsIgnoreCase(name) || "If-Range".equalsIgnoreCase(name)) return true;
        return false;
    }

    public static boolean isCacheableDirectUrl(String url, String declaredMime) {
        if (!canRelayRaw(url, declaredMime)) return false;
        // An opaque URL may return an adaptive manifest, redirect or share page.
        // Caching it at /kcache/<id> destroys the manifest's relative URL base.
        if (declaredMime != null) {
            String mime = declaredMime.toLowerCase(Locale.ROOT);
            if (mime.startsWith("video/") || mime.startsWith("audio/")
                    || mime.equals("application/mp4") || mime.equals("application/x-matroska")
                    || mime.equals("application/ogg")) return true;
        }
        String path = url.split("[?#]", 2)[0].toLowerCase(Locale.ROOT);
        return path.matches(".*\\.(mp4|m4v|mkv|mov|flv|webm|avi|wmv|asf|mpg|mpeg|m2ts|mts|ts|vob|3gp|mp3|m4a|aac|flac|wav|ogg|opus)$");
    }

    /** Keep the native-account relay available even where a file type is not declared. */
    static boolean canRelayRaw(String url, String declaredMime) {
        if (url == null || !Cms.isHttp(url)) return false;
        if (HlsStreamProxy.looksLikeHls(url, declaredMime)) return false;
        if (declaredMime != null) {
            String mime = declaredMime.toLowerCase(Locale.ROOT);
            if (mime.contains("dash") || mime.contains("ms-sstr")) return false;
        }
        try {
            URI u = new URI(url);
            if (ProxyAddress.isLoopbackHost(u.getHost())) return false;
        } catch (Exception ignored) {
            return false;
        }
        String lower = url.split("[?#]", 2)[0].toLowerCase(Locale.ROOT);
        if (lower.endsWith(".mpd") || lower.endsWith(".m3u8") || lower.endsWith(".m3u")
                || lower.contains(".ism/manifest") || lower.contains(".isml/manifest")
                || lower.endsWith(".ism") || lower.endsWith(".isml")) {
            return false;
        }
        return true;
    }

    public String register(String url, Map<String, String> headers) {
        LocalProxy.diskCacheRouteHandler =
                (path, method, queryParams, reqHeaders, out) ->
                        MediaDiskCache.handleRoute(path, method, reqHeaders, out);
        String sid = UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        // A signed URL alone is not an authorization/content identity. Never mix accounts.
        StringBuilder identity = new StringBuilder("v2\n").append(url);
        if (headers != null) {
            java.util.TreeMap<String, String> normalized = new java.util.TreeMap<>();
            for (Map.Entry<String, String> h : headers.entrySet())
                if (h.getKey() != null && h.getValue() != null)
                    normalized.put(h.getKey().toLowerCase(Locale.ROOT), h.getValue());
            for (Map.Entry<String, String> h : normalized.entrySet())
                identity.append('\n').append(h.getKey()).append(':').append(h.getValue());
        }
        GoldMediaContext context = GoldMediaContext.fromHeaders(headers);
        if (context != null) identity.append("\ngold-account:").append(context.cachePartition);
        String key = sha256(identity.toString());
        Session session = new Session(sid, url, headers, key);
        sessions.put(sid, session);
        if (context != null) {
            session.accountCleanup = () -> { Session removed = sessions.remove(sid); if (removed != null) removed.close(); };
            context.onClose(session.accountCleanup);
        }
        String tok = ProxyAddress.token;
        StringBuilder sb = new StringBuilder(ProxyAddress.base()).append("/kcache/").append(sid);
        if (tok != null && !tok.isEmpty()) {
            sb.append("?_mm_token=").append(tok);
        }
        return sb.toString();
    }

    static void release(String address) {
        MediaDiskCache cache = currentInstance();
        if (cache == null || address == null) return;
        try {
            URI uri = new URI(address);
            if (!"http".equalsIgnoreCase(uri.getScheme()) || uri.getUserInfo() != null
                    || !ProxyAddress.isLoopbackHost(uri.getHost()) || uri.getPort() != ProxyAddress.port
                    || !uri.getRawPath().matches("/kcache/[a-f0-9]{16}")) return;
            Session removed = cache.sessions.remove(uri.getRawPath().substring("/kcache/".length()));
            if (removed != null) removed.close();
        } catch (java.net.URISyntaxException ignored) { }
    }

    Session getSession(String sid) {
        return sid == null ? null : sessions.get(sid);
    }

    static boolean handleRoute(
            String path, String method, Map<String, String> requestHeaders, OutputStream out)
            throws IOException {
        MediaDiskCache cache = currentInstance();
        if (cache == null) {
            LocalProxy.simple(out, 404, "Disk cache unavailable");
            return false;
        }
        return cache.handle(path, method, requestHeaders, out);
    }

    boolean handle(String path, String method, Map<String, String> requestHeaders, OutputStream out)
            throws IOException {
        if (path == null || !path.startsWith("/kcache/")) {
            LocalProxy.simple(out, 404, "Not found");
            return false;
        }
        String sid = path.substring("/kcache/".length());
        int slash = sid.indexOf('/');
        if (slash >= 0) sid = sid.substring(0, slash);
        Session session = getSession(sid);
        if (session == null) {
            LocalProxy.simple(out, 404, "Cache session expired");
            return false;
        }
        String rangeHeader = requestHeaders != null ? requestHeaders.get("range") : null;
        return serveSession(session, method, rangeHeader, out);
    }

    boolean serveSession(Session session, String method, String rangeHeader, OutputStream out)
            throws IOException {
        GoldMediaContext context = GoldMediaContext.fromHeaders(session.headers);
        if (context != null) context.check();
        File entryDir = new File(rootDir, session.cacheKey);
        if (!entryDir.exists()) entryDir.mkdirs();

        Meta meta = loadMeta(entryDir);
        if (meta == null) {
            HttpURLConnection probe = openUpstream(session.url, session.headers,
                    "bytes=0-" + (BLOCK_SIZE - 1));
            try {
                int code = probe.getResponseCode();
                // A 200 is already the full body, even when Accept-Ranges advertises bytes.
                // A second GET can exhaust a signed URL. Never infer support from the header.
                if (code != 206 && code != 416) return writePassthrough(probe, method, out);
                if (code == 206) meta = probeUpstream(probe, entryDir);
            } finally {
                disconnect(probe);
            }
        }
        touchMeta(entryDir);

        if (meta == null || meta.contentLength <= 0 || !meta.rangeSupported) {
            return passthroughStream(session, method, rangeHeader, out);
        }

        long total = meta.contentLength;
        long start = 0L;
        long end = total - 1L;
        boolean isPartial = false;
        if (rangeHeader != null && !rangeHeader.trim().isEmpty()) {
            long[] parsed = parseRangeHeader(rangeHeader, total);
            if (parsed == null) {
                String resp =
                        "HTTP/1.1 416 Range Not Satisfiable\r\n"
                                + "Content-Range: bytes */"
                                + total
                                + "\r\nConnection: close\r\nContent-Length: 0\r\n\r\n";
                out.write(resp.getBytes(StandardCharsets.ISO_8859_1));
                out.flush();
                return false;
            }
            start = parsed[0];
            end = parsed[1];
            isPartial = true;
        }

        if (start >= BLOCK_SIZE) meta.firstBlock = null;
        long length = (end - start) + 1L;
        StringBuilder head =
                new StringBuilder("HTTP/1.1 ")
                        .append(isPartial ? "206 Partial Content" : "200 OK")
                        .append("\r\nConnection: close\r\nAccept-Ranges: bytes\r\nContent-Type: ")
                        .append(
                                LocalProxy.safe(meta.contentType)
                                        ? meta.contentType
                                        : "application/octet-stream")
                        .append("\r\nContent-Length: ")
                        .append(length)
                        .append("\r\n");
        if (isPartial) {
            head.append("Content-Range: bytes ")
                    .append(start)
                    .append('-')
                    .append(end)
                    .append('/')
                    .append(total)
                    .append("\r\n");
        }
        head.append("\r\n");
        out.write(head.toString().getBytes(StandardCharsets.ISO_8859_1));
        if ("HEAD".equals(method)) {
            out.flush();
            return false;
        }

        long pos = start;
        try (FullResponse fallback = new FullResponse()) {
            while (pos <= end) {
                long blockIndex = pos / BLOCK_SIZE;
                int offsetInBlock = (int) (pos % BLOCK_SIZE);
                byte[] block = getOrFetchBlock(session, entryDir, meta, blockIndex, fallback);
                if (block == null || offsetInBlock >= block.length)
                    throw new java.io.EOFException("Missing media cache block");
                int toWrite = (int) Math.min(block.length - offsetInBlock, end - pos + 1);
                out.write(block, offsetInBlock, toWrite);
                out.flush();
                pos += toWrite;
                if (fallback.body != null) {
                    // The CDN stopped supporting ranges. Consume the same response to the
                    // requested end, rather than downloading the growing prefix for every block.
                    copyExact(fallback.body, out, end - pos + 1);
                    break;
                }
            }
        }
        out.flush();
        trimIfNeeded();
        return false;
    }

    byte[] getOrFetchBlock(Session session, File entryDir, Meta meta, long blockIndex)
            throws IOException {
        try (FullResponse fallback = new FullResponse()) {
            return getOrFetchBlock(session, entryDir, meta, blockIndex, fallback);
        }
    }

    private byte[] getOrFetchBlock(Session session, File entryDir, Meta meta, long blockIndex,
            FullResponse fallback) throws IOException {
        File blockFile = new File(entryDir, "b_" + blockIndex + ".bin");
        long blockStart = blockIndex * (long) BLOCK_SIZE;
        long blockEnd = Math.min(meta.contentLength - 1L, blockStart + BLOCK_SIZE - 1L);
        if (blockStart > blockEnd) return new byte[0];
        int expected = (int) (blockEnd - blockStart + 1L);
        if (blockIndex == 0 && meta.firstBlock != null) {
            byte[] first = meta.firstBlock;
            meta.firstBlock = null;
            return first;
        }
        if (blockFile.isFile() && blockFile.length() == expected) {
            try {
                byte[] cached = readFile(blockFile);
                if (cached.length == expected) {
                    blockFile.setLastModified(System.currentTimeMillis());
                    return cached;
                }
            } catch (IOException evicted) {
                // Another request may trim/clear a block between stat and open. Refetch it.
            }
        }
        byte[] data = fetchBlockBytes(session, blockStart, blockEnd, meta.contentLength, fallback);
        cacheBlock(blockFile, data);
        return data;
    }

    private static void disconnect(HttpURLConnection conn) {
        if (conn == null) return;
        RequestScope.detach(conn);
        conn.disconnect();
    }

    /** Per downstream GET, never shared with parallel seeks. */
    private static final class FullResponse implements Closeable {
        HttpURLConnection connection;
        InputStream body;

        public void close() {
            disconnect(connection);
            connection = null;
            body = null;
        }
    }

    private byte[] fetchBlockBytes(Session session, long start, long end, long total,
            FullResponse fallback) throws IOException {
        byte[] result = new byte[(int) (end - start + 1)];
        long position = start;
        while (position <= end) {
            RequestScope.checkCurrent();
            HttpURLConnection conn = openUpstream(session.url, session.headers,
                    "bytes=" + position + "-" + end);
            try {
                int code = conn.getResponseCode();
                if (code == 416) {
                    disconnect(conn);
                    conn = null;
                    conn = openUpstream(session.url, session.headers, null);
                    code = conn.getResponseCode();
                }
                int offset = (int) (position - start);
                if (code == 206) {
                    long actualEnd = validateBlockRange(conn, position, end, total);
                    readFully(conn.getInputStream(), result, offset, (int) (actualEnd - position + 1));
                    position = actualEnd + 1;
                } else if (code == 200) {
                    long len = parseContentLength(conn);
                    if ((len >= 0 && len != total) || conn.getHeaderField("Content-Range") != null)
                        throw new IOException("Mismatched full media response");
                    InputStream body = conn.getInputStream();
                    copyExact(body, null, position);
                    readFully(body, result, offset, result.length - offset);
                    fallback.body = body;
                    fallback.connection = conn;
                    conn = null; // ownership transferred to the downstream request
                    break;
                } else {
                    throw new IOException("Upstream block HTTP " + code);
                }
            } finally {
                disconnect(conn);
            }
        }
        return result;
    }

    private static long validateBlockRange(
            HttpURLConnection conn, long start, long end, long total) throws IOException {
        long[] range = LocalProxy.parseContentRange(conn.getHeaderField("Content-Range"));
        if (range == null || range[0] != start || range[1] < start
                || range[1] > end || range[2] != total)
            throw new IOException("Upstream returned mismatched byte range");
        return range[1];
    }

    private void cacheBlock(File target, byte[] data) {
        if (maxBytes <= 0 || data.length == 0) return;
        try {
            target.getParentFile().mkdirs();
            writeAtomically(target, data);
            trimDuringPlayback();
        } catch (IOException unavailable) {
            // Cache is optional: full storage must not turn good media bytes into playback errors.
            AppLog.w("MediaDiskCache", "Cache write skipped", unavailable);
        }
    }

    private synchronized void trimDuringPlayback() {
        // A multi-GB response may never finish (seek/disconnect). Do not defer all eviction
        // until EOF. At most 4 MiB of newly written blocks between quota checks.
        if (++blocksSinceTrim >= 16) {
            blocksSinceTrim = 0;
            trimIfNeeded();
        }
    }

    private Meta probeUpstream(HttpURLConnection conn, File entryDir) throws IOException {
        long[] cr = LocalProxy.parseContentRange(conn.getHeaderField("Content-Range"));
        if (cr == null || cr[2] <= 0) return null;
        Meta meta = new Meta();
        String ct = conn.getContentType();
        if (ct != null && !ct.trim().isEmpty()) meta.contentType = ct.trim();
        long expectedEnd = Math.min(BLOCK_SIZE, cr[2]) - 1;
        long actualEnd = validateBlockRange(conn, 0, expectedEnd, cr[2]);
        meta.contentLength = cr[2];
        if (actualEnd == expectedEnd) {
            byte[] firstBlock = readExactUpTo(conn.getInputStream(), (int) (actualEnd + 1));
            meta.firstBlock = firstBlock;
            cacheBlock(new File(entryDir, "b_0.bin"), firstBlock);
        }
        saveMeta(entryDir, meta);
        return meta;
    }

    private boolean passthroughStream(
            Session session, String method, String rangeHeader, OutputStream out)
            throws IOException {
        HttpURLConnection conn = openUpstream(session.url, session.headers, rangeHeader);
        try {
            int code = conn.getResponseCode();
            if (code == 416 && rangeHeader != null) {
                disconnect(conn);
                conn = null;
                conn = openUpstream(session.url, session.headers, null);
                // A non-range 200 must remain 200; never relabel it as the requested offset.
            }
            return writePassthrough(conn, method, out);
        } finally {
            disconnect(conn);
        }
    }

    private static boolean writePassthrough(HttpURLConnection conn, String method, OutputStream out)
            throws IOException {
        int code = conn.getResponseCode();
        if (code >= 400) {
            LocalProxy.simple(out, code, "Upstream HTTP " + code);
            return false;
        }
        String ct = conn.getContentType();
        long len = parseContentLength(conn);
        String cr = conn.getHeaderField("Content-Range");
        StringBuilder head =
                new StringBuilder("HTTP/1.1 ")
                        .append(code)
                        .append(code == 206 ? " Partial Content" : " OK")
                        .append("\r\nConnection: close\r\nContent-Type: ")
                        .append(
                                ct != null && LocalProxy.safe(ct)
                                        ? ct
                                        : "application/octet-stream")
                        .append("\r\n");
        if (cr != null && LocalProxy.safe(cr)) {
            head.append("Content-Range: ").append(cr).append("\r\n");
        }
        if (len >= 0) {
            head.append("Content-Length: ").append(len).append("\r\n\r\n");
        } else {
            head.append("Transfer-Encoding: chunked\r\n\r\n");
        }
        out.write(head.toString().getBytes(StandardCharsets.ISO_8859_1));
        if (!"HEAD".equals(method)) {
            try (InputStream in = conn.getInputStream()) {
                if (len >= 0) {
                    copyExact(in, out, len);
                } else {
                    byte[] buf = new byte[64 * 1024];
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        RequestScope.checkCurrent();
                        if (n == 0) continue;
                        out.write(
                                (Integer.toHexString(n) + "\r\n")
                                        .getBytes(StandardCharsets.US_ASCII));
                        out.write(buf, 0, n);
                        out.write(new byte[] {13, 10});
                        out.flush();
                    }
                    out.write("0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                }
            }
        }
        out.flush();
        return false;
    }

    static long[] parseRangeHeader(String rangeHeader, long total) {
        if (rangeHeader == null || total <= 0) return null;
        String s = rangeHeader.trim();
        if (!s.regionMatches(true, 0, "bytes=", 0, 6)) return null;
        String spec = s.substring(6).trim();
        int comma = spec.indexOf(',');
        if (comma >= 0) spec = spec.substring(0, comma).trim();
        int dash = spec.indexOf('-');
        if (dash < 0) return null;
        String startPart = spec.substring(0, dash).trim();
        String endPart = spec.substring(dash + 1).trim();
        try {
            long start;
            long end;
            if (startPart.isEmpty()) {
                long suffix = Long.parseLong(endPart);
                if (suffix <= 0) return null;
                start = Math.max(0L, total - suffix);
                end = total - 1L;
            } else {
                start = Long.parseLong(startPart);
                end =
                        endPart.isEmpty()
                                ? total - 1L
                                : Math.min(total - 1L, Long.parseLong(endPart));
            }
            if (start < 0 || start >= total || end < start) return null;
            return new long[] {start, end};
        } catch (NumberFormatException invalid) {
            return null;
        }
    }

    public synchronized void trimIfNeeded() {
        if (rootDir == null || !rootDir.isDirectory()) return;
        File[] children = rootDir.listFiles();
        if (children == null || children.length == 0) return;
        long total = 0L;
        List<File> blocks = new ArrayList<>();
        for (File child : children) {
            if (!child.isDirectory()) continue;
            File[] files = child.listFiles();
            if (files == null) continue;
            for (File file : files) {
                total += file.length();
                if (file.getName().startsWith("b_") && file.getName().endsWith(".bin"))
                    blocks.add(file);
            }
        }
        if (total <= maxBytes) return;
        // Snapshot ages once, off the sort comparator: avoid O(n log n) filesystem calls
        // and a changing order if another seek touches the same blocks during eviction.
        Map<File, Long> ages = new java.util.HashMap<>();
        for (File block : blocks) ages.put(block, block.lastModified());
        Collections.sort(blocks, (a, b) -> Long.compare(ages.get(a), ages.get(b)));
        for (File block : blocks) {
            if (total <= maxBytes) break;
            long size = block.length();
            if (block.delete()) total -= size;
        }
        // If only metadata remains (including cache disabled), remove the empty entries.
        if (total > maxBytes) for (File dir : children) {
            if (total <= maxBytes) break;
            long size = directoryBytes(dir);
            deleteRecursive(dir);
            total -= size;
        }
    }

    public synchronized void clear() {
        if (rootDir == null || !rootDir.isDirectory()) return;
        File[] children = rootDir.listFiles();
        if (children == null) return;
        for (File child : children) {
            deleteRecursive(child);
        }
    }

    long totalCachedBytes() {
        return directoryBytes(rootDir);
    }

    private static long directoryBytes(File file) {
        if (file == null || !file.exists()) return 0L;
        if (file.isFile()) return file.length();
        File[] list = file.listFiles();
        if (list == null) return 0L;
        long sum = 0L;
        for (File item : list) sum += directoryBytes(item);
        return sum;
    }

    private static void deleteRecursive(File file) {
        if (file == null || !file.exists()) return;
        if (file.isDirectory()) {
            File[] list = file.listFiles();
            if (list != null) {
                for (File item : list) deleteRecursive(item);
            }
        }
        file.delete();
    }

    private static Meta loadMeta(File entryDir) {
        File file = new File(entryDir, "meta.json");
        if (!file.isFile()) return null;
        try {
            JSONObject obj = new JSONObject(new String(readFile(file), StandardCharsets.UTF_8));
            Meta meta = new Meta();
            meta.contentLength = obj.optLong("contentLength", -1L);
            meta.contentType = obj.optString("contentType", "application/octet-stream");
            meta.rangeSupported = obj.optBoolean("rangeSupported", true);
            return meta;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static void saveMeta(File entryDir, Meta meta) {
        try {
            JSONObject obj =
                    new JSONObject()
                            .put("contentLength", meta.contentLength)
                            .put("contentType", meta.contentType)
                            .put("rangeSupported", meta.rangeSupported);
            writeAtomically(
                    new File(entryDir, "meta.json"),
                    obj.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
        }
    }

    private static void touchMeta(File entryDir) {
        File meta = new File(entryDir, "meta.json");
        if (meta.isFile()) {
            meta.setLastModified(System.currentTimeMillis());
        }
    }

    private static long parseContentLength(HttpURLConnection conn) {
        String header = conn.getHeaderField("Content-Length");
        if (header != null) {
            try {
                return Long.parseLong(header.trim());
            } catch (NumberFormatException ignored) {
            }
        }
        int legacy = conn.getContentLength();
        return legacy >= 0 ? legacy : -1L;
    }

    private static HttpURLConnection openUpstream(
            String url, Map<String, String> headers, String range) throws IOException {
        HttpURLConnection conn = GoldMediaContext.open(url, headers);
        RequestScope.attach(conn);
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(25000);
        conn.setInstanceFollowRedirects(true);
        boolean hasUa = false;
        for (Map.Entry<String, String> entry : PlaybackRequestHeaders.forAddress(url, headers).entrySet()) {
            String k = entry.getKey();
            String v = entry.getValue();
            if (k == null || v == null || k.equalsIgnoreCase("Host")
                    || k.equalsIgnoreCase("Range") || k.equalsIgnoreCase("Accept-Encoding")) continue;
            if (k.equalsIgnoreCase("User-Agent")) hasUa = true;
            conn.setRequestProperty(k, v);
        }
        if (!hasUa) {
            conn.setRequestProperty("User-Agent", "MarcoMovie/0.2.0");
        }
        if (range != null && !range.isEmpty()) {
            conn.setRequestProperty("Range", range);
        }
        conn.setRequestProperty("Accept-Encoding", "identity");
        return conn;
    }

    private static byte[] readExactUpTo(InputStream in, int length) throws IOException {
        byte[] data = new byte[length];
        readFully(in, data, 0, length);
        return data;
    }

    private static void readFully(InputStream in, byte[] target, int offset, int length)
            throws IOException {
        while (length > 0) {
            RequestScope.checkCurrent();
            int n = in.read(target, offset, length);
            if (n <= 0) throw new java.io.EOFException("Truncated media cache block");
            length -= n;
            offset += n;
        }
    }

    private static void copyExact(InputStream in, OutputStream out, long remaining)
            throws IOException {
        if (remaining <= 0) return;
        byte[] buf = new byte[(int) Math.min(65536L, remaining)];
        while (remaining > 0) {
            RequestScope.checkCurrent();
            int n = in.read(buf, 0, (int) Math.min(buf.length, remaining));
            if (n <= 0) throw new java.io.EOFException("Truncated media stream");
            if (out != null) {
                out.write(buf, 0, n);
                out.flush();
            }
            remaining -= n;
        }
    }

    private static byte[] readFile(File file) throws IOException {
        byte[] data = new byte[(int) file.length()];
        int offset = 0;
        try (FileInputStream in = new FileInputStream(file)) {
            while (offset < data.length) {
                int n = in.read(data, offset, data.length - offset);
                if (n < 0) break;
                offset += n;
            }
        }
        if (offset == data.length) return data;
        byte[] trimmed = new byte[offset];
        System.arraycopy(data, 0, trimmed, 0, offset);
        return trimmed;
    }

    private static void writeAtomically(File target, byte[] data) throws IOException {
        File tmp =
                new File(
                        target.getParentFile(),
                        target.getName() + "." + Thread.currentThread().getId() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(data);
        }
        if (!tmp.renameTo(target)) {
            try (FileOutputStream out = new FileOutputStream(target)) {
                out.write(data);
            } finally {
                tmp.delete();
            }
        }
    }

    private static String sha256(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(String.format(Locale.ROOT, "%02x", b & 0xFF));
            }
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(input.hashCode());
        }
    }
}
