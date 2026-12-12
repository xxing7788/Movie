package com.pilipala.marcomovie;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.SequenceInputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Loopback HLS proxy with real-time 64 KiB MPEG-TS sync detection (strips fake PNG/GIF/JPEG
 * disguise headers without full-segment buffering), nested playlist/key URI rewriting, and opt-in
 * heuristic discontinuity ad-block stripping.
 */
public final class HlsStreamProxy {
    static final int PROBE_LIMIT = 64 * 1024;
    static final int TS_PACKET_SIZE = 188;
    private static final int MAX_SESSIONS = 64;
    private static final int MAX_RECENT_SEGMENT_PREFIXES = 256;
    private static final Pattern URI_ATTR = Pattern.compile("URI=\"([^\"]+)\"");
    private static final Pattern EXTINF_DURATION =
            Pattern.compile("^#EXTINF:([0-9]+(?:\\.[0-9]+)?)");

    static final class Session {
        final String id;
        final Map<String, String> headers;
        final boolean stripAds;
        final ConcurrentHashMap<Integer, String> idToUrl = new ConcurrentHashMap<>();
        final ConcurrentHashMap<String, Integer> urlToId = new ConcurrentHashMap<>();
        final AtomicInteger nextId = new AtomicInteger(0);
        // Only transformed segments need a mapping; Media3 retries the most recent ones.
        private final Map<Integer, Integer> segmentPrefixes = new LinkedHashMap<>(32, 0.75f, true);
        HlsVodPrefetch prefetch;
        boolean prefetchRemoteOnly;
        Runnable accountCleanup;

        Session(String id, Map<String, String> headers, boolean stripAds) {
            this.id = id;
            this.headers =
                    headers == null
                            ? Collections.emptyMap()
                            : GoldMediaContext.immutableHeaders(headers);
            this.stripAds = stripAds;
        }

        void close() {
            GoldMediaContext context = GoldMediaContext.fromHeaders(headers);
            if (context != null && accountCleanup != null) context.offClose(accountCleanup);
            if (prefetch != null) prefetch.close();
        }

        synchronized int registerUrl(String url) {
            Integer existing = urlToId.get(url);
            if (existing != null) return existing;
            int assigned = nextId.getAndIncrement();
            // Publish the reverse mapping before another playlist can return this id.
            idToUrl.put(assigned, url);
            urlToId.put(url, assigned);
            return assigned;
        }

        String resolveId(int index) {
            return idToUrl.get(index);
        }

        synchronized void rememberPrefix(int index, int offset) {
            if (offset == 0) segmentPrefixes.remove(index);
            else segmentPrefixes.put(index, offset);
            if (segmentPrefixes.size() > MAX_RECENT_SEGMENT_PREFIXES)
                segmentPrefixes.remove(segmentPrefixes.keySet().iterator().next());
        }

        synchronized int prefixFor(int index) {
            Integer prefix = segmentPrefixes.get(index);
            return prefix == null ? 0 : prefix;
        }
    }

    private static final Map<String, Session> SESSIONS =
            Collections.synchronizedMap(
                    new LinkedHashMap<String, Session>(32, 0.75f, true) {
                        @Override
                        protected boolean removeEldestEntry(Map.Entry<String, Session> eldest) {
                            if (size() <= MAX_SESSIONS) return false;
                            eldest.getValue().close();
                            return true;
                        }
                    });

    private HlsStreamProxy() {}

    /** Route classification only, not authentication; LocalProxy still validates its capability. */
    static boolean isListenerHlsRoute(String address) {
        try {
            URI uri = new URI(address);
            return "http".equalsIgnoreCase(uri.getScheme()) && uri.getUserInfo() == null
                    && ProxyAddress.isLoopbackHost(uri.getHost()) && uri.getPort() == ProxyAddress.port
                    && ("/hls".equals(uri.getPath()) || "/seg".equals(uri.getPath()));
        } catch (Exception invalid) { return false; }
    }

    public static boolean looksLikeHls(String url, String declaredMime) {
        if (declaredMime != null && declaredMime.toLowerCase(Locale.ROOT).contains("mpegurl")) {
            return true;
        }
        if (url == null || !Cms.isHttp(url)) return false;
        String lower = url.toLowerCase(Locale.ROOT);
        if (ProxyAddress.isLoopbackHost(safeHost(url))
                && (lower.contains("/hls?") || lower.contains("/seg?"))) {
            return false;
        }
        String path = lower.split("[?#]", 2)[0];
        return path.endsWith(".m3u8")
                || path.endsWith(".m3u")
                || lower.contains(".m3u8?")
                || lower.contains(".m3u8&");
    }

    private static String safeHost(String url) {
        try {
            return new URI(url).getHost();
        } catch (Exception ignored) {
            return "";
        }
    }

    public static String register(
            String playlistUrl, Map<String, String> headers, boolean stripAds) {
        return register(playlistUrl, headers, stripAds, false);
    }

    static String register(String playlistUrl, Map<String, String> headers, boolean stripAds, boolean prefetch) {
        return register(playlistUrl, headers, stripAds, prefetch, false);
    }

    static String registerStream(String address, Map<String,String> headers) {
        return register(address, headers, false, false, true);
    }

    private static String register(String playlistUrl, Map<String,String> headers, boolean stripAds, boolean prefetch, boolean raw) {
        LocalProxy.hlsRouteHandler = HlsStreamProxy::handle;
        String sid = UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        Session session = new Session(sid, headers, stripAds);
        if (prefetch) {
            session.prefetchRemoteOnly = HlsPrefetchPolicy.ordinaryRemote(playlistUrl);
            session.prefetch = new HlsVodPrefetch(address -> prefetchSegment(session, address));
        }
        int rootId = session.registerUrl(playlistUrl);
        SESSIONS.put(sid, session);
        GoldMediaContext context = GoldMediaContext.fromHeaders(session.headers);
        if (context != null) {
            session.accountCleanup = () -> { Session removed = SESSIONS.remove(sid); if (removed != null) removed.close(); };
            context.onClose(session.accountCleanup);
        }
        return buildLocalUrl(raw ? "/seg" : "/hls", sid, rootId, raw);
    }

    static void release(String address) {
        if (!isListenerHlsRoute(address)) return;
        try {
            String query = new URI(address).getRawQuery();
            if (query == null) return;
            for (String pair : query.split("&")) if (pair.startsWith("sid=")) {
                Session removed = SESSIONS.remove(pair.substring(4));
                if (removed != null) removed.close();
                break;
            }
        } catch (Exception ignored) { }
    }

    /** Only a single clear, finite rendition can share one ordered look-ahead window. */
    static void registerPrefetchPlaylist(Session session, String identity, String rewritten) {
        if (session.prefetch == null) return;
        boolean finite = false;
        String[] lines = rewritten.split("\n");
        for (String line : lines) {
            String t = line.trim();
            if (t.equals("#EXT-X-ENDLIST")) finite = true;
            for (String unsupported : new String[]{"#EXT-X-STREAM-INF:", "#EXT-X-MEDIA:",
                    "#EXT-X-I-FRAME", "#EXT-X-BYTERANGE:", "#EXT-X-MAP:", "#EXT-X-KEY:",
                    "#EXT-X-SESSION-KEY:", "#EXT-X-PART", "#EXT-X-PRELOAD-HINT:",
                    "#EXT-X-SKIP:", "#EXT-X-GAP", "#EXT-X-PLAYLIST-TYPE:EVENT"}) {
                if (t.startsWith(unsupported)) { session.prefetch.disable(); return; }
            }
        }
        if (!finite) { session.prefetch.disable(); return; }
        List<String> ordered = new ArrayList<>();
        java.util.Set<String> barriers = new java.util.HashSet<>();
        boolean media = false;
        double duration = 0;
        for (String line : lines) {
            String t = line.trim();
            if (t.startsWith("#EXTINF:")) {
                media = true;
                try { duration = Double.parseDouble(t.substring(8).split(",", 2)[0]); }
                catch (Exception invalid) { session.prefetch.disable(); return; }
            } else if (!t.isEmpty() && !t.startsWith("#")) {
                if (media) {
                    try {
                        String query = new URI(t).getRawQuery();
                        for (String pair : query.split("&")) if (pair.startsWith("t=")) {
                            String remote = session.resolveId(Integer.parseInt(pair.substring(2)));
                            if (remote == null) { session.prefetch.disable(); return; }
                            // Retain the original transport policy even after manifest redirects.
                            if (session.prefetchRemoteOnly && !HlsPrefetchPolicy.ordinaryRemote(remote)) {
                                session.prefetch.disable(); return;
                            }
                            ordered.add(remote);
                            // Do not hold a large/unknown response open across a long segment.
                            if (!(duration > 0 && duration <= 8)) barriers.add(remote);
                        }
                    } catch (Exception invalid) { session.prefetch.disable(); return; }
                }
                media = false;
            }
        }
        session.prefetch.playlist(identity, ordered, barriers);
    }

    private static HlsVodPrefetch.Response prefetchSegment(Session session, String address) throws IOException {
        HttpURLConnection conn = openUpstream(address, session.headers, null);
        boolean handedOff = false;
        try {
            int code = conn.getResponseCode();
            // Preserve errors for the real request; never repeat speculative 401/403/429 requests.
            if (code >= 400) return new HlsVodPrefetch.Response(code, null, new byte[0]);
            // Publish headers first. The prefetch job either fills a bounded buffer while the
            // real player consumes its prefix or hands off the same unbuffered response.
            HlsVodPrefetch.Response response = new HlsVodPrefetch.Response(code, conn.getContentType(),
                    parseContentLength(conn), conn.getHeaderField("Content-Range"), conn);
            handedOff = true;
            return response;
        } finally { if (!handedOff) { RequestScope.detach(conn); conn.disconnect(); } }
    }

    private static final class SegmentBody {
        final HttpURLConnection connection;
        final HlsVodPrefetch.Response cached;
        final int code;
        final String mime, contentRange;
        final long length;
        SegmentBody(HttpURLConnection connection, HlsVodPrefetch.Response cached) throws IOException {
            this.connection = connection; this.cached = cached;
            code = cached != null ? cached.code : connection.getResponseCode();
            mime = cached != null ? cached.mime : connection.getContentType();
            contentRange = cached != null ? cached.contentRange : connection.getHeaderField("Content-Range");
            length = cached != null ? cached.length : parseContentLength(connection);
        }
        InputStream open() throws IOException { return cached != null ? cached.open() : connection.getInputStream(); }

    }

    static String buildLocalUrl(String route, String sid, int targetId, boolean raw) {
        StringBuilder sb =
                new StringBuilder(ProxyAddress.base())
                        .append(route)
                        .append("?sid=")
                        .append(sid)
                        .append("&t=")
                        .append(targetId);
        if (raw) sb.append("&raw=1");
        String tok = ProxyAddress.token;
        if (tok != null && !tok.isEmpty()) {
            sb.append("&_mm_token=").append(tok);
        }
        return sb.toString();
    }

    /**
     * Locates the first MPEG-TS sync byte ({@code 0x47}) aligned on a 188-byte packet stride.
     * Returns {@code 0} if the buffer already begins with TS packets or if no valid TS sync stride
     * is present (e.g., fMP4 / AAC / WebVTT segments).
     */
    public static int findTsSyncOffset(byte[] buf, int length) {
        if (buf == null || length <= 0) return 0;
        int limit = Math.min(buf.length, Math.min(length, PROBE_LIMIT));
        if (limit >= TS_PACKET_SIZE * 2 + 1) {
            int maxStart = limit - TS_PACKET_SIZE * 2 - 1;
            for (int i = 0; i <= maxStart; i++) {
                if ((buf[i] & 0xFF) == 0x47
                        && (buf[i + TS_PACKET_SIZE] & 0xFF) == 0x47
                        && (buf[i + TS_PACKET_SIZE * 2] & 0xFF) == 0x47) {
                    return i;
                }
            }
        }
        if (limit >= TS_PACKET_SIZE + 1) {
            int maxStart = limit - TS_PACKET_SIZE - 1;
            for (int i = 0; i <= maxStart; i++) {
                if ((buf[i] & 0xFF) == 0x47 && (buf[i + TS_PACKET_SIZE] & 0xFF) == 0x47) {
                    return i;
                }
            }
        }
        return 0;
    }

    static String resolveUrl(String baseUrl, String relative) {
        if (relative == null) return "";
        String trimmed = relative.trim();
        if (trimmed.isEmpty()) return "";
        if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) return trimmed;
        try {
            return new URL(new URL(baseUrl), trimmed).toString();
        } catch (Exception ignored) {
            return trimmed;
        }
    }

    interface LinkRewriter {
        String rewrite(String resolvedUrl, boolean playlist, boolean raw);
    }

    static String rewritePlaylist(
            String content, String baseUrl, boolean stripAds, LinkRewriter rewriter) {
        if (content == null) return "";
        String[] rawLines = content.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1);
        List<String> lines = new ArrayList<>(rawLines.length);
        Collections.addAll(lines, rawLines);
        if (stripAds) {
            lines = stripDiscontinuityAds(lines, baseUrl);
        }
        StringBuilder out = new StringBuilder(content.length() + 512);
        boolean nextIsVariantPlaylist = false;
        boolean nextIsByteRange = false;
        boolean encryptedSegments = false;
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            String trimmed = line.trim();
            if (i > 0) out.append('\n');
            if (trimmed.isEmpty()) {
                out.append(line);
                continue;
            }
            if (trimmed.startsWith("#")) {
                if (trimmed.startsWith("#EXT-X-KEY:"))
                    encryptedSegments = !(trimmed.contains("METHOD=NONE,")
                            || trimmed.endsWith("METHOD=NONE"));
                if (trimmed.startsWith("#EXT-X-STREAM-INF")) {
                    nextIsVariantPlaylist = true;
                }
                if (trimmed.startsWith("#EXT-X-BYTERANGE:")) nextIsByteRange = true;
                if (trimmed.contains("URI=\"")) {
                    boolean isMediaPlaylistTag =
                            trimmed.startsWith("#EXT-X-MEDIA")
                                    || trimmed.startsWith("#EXT-X-I-FRAME-STREAM-INF");
                    Matcher m = URI_ATTR.matcher(line);
                    StringBuffer sb = new StringBuffer();
                    while (m.find()) {
                        String resolved = resolveUrl(baseUrl, m.group(1));
                        // Audio/subtitle rendition playlists need not have a .m3u8 suffix.
                        boolean isPlaylist = isMediaPlaylistTag;
                        String replacement =
                                Cms.isHttp(resolved)
                                        ? rewriter.rewrite(resolved, isPlaylist, !isPlaylist)
                                        : m.group(1);
                        m.appendReplacement(
                                sb, Matcher.quoteReplacement("URI=\"" + replacement + "\""));
                    }
                    m.appendTail(sb);
                    out.append(sb);
                } else {
                    out.append(line);
                }
            } else {
                String resolved = resolveUrl(baseUrl, trimmed);
                if (Cms.isHttp(resolved)) {
                    boolean isPlaylist =
                            nextIsVariantPlaylist
                                    || resolved.split("[?#]", 2)[0]
                                            .toLowerCase(Locale.ROOT)
                                            .endsWith(".m3u8");
                    // Byte-range coordinates are declared upstream; don't confuse them with
                    // a player's retry into a transformed segment (even if the URL is reused).
                    out.append(rewriter.rewrite(resolved, isPlaylist,
                            (encryptedSegments || nextIsByteRange) && !isPlaylist));
                } else {
                    out.append(line);
                }
                nextIsVariantPlaylist = false;
                nextIsByteRange = false;
            }
        }
        return out.toString();
    }

    private static final class SegmentBlock {
        final List<String> lines = new ArrayList<>();
        int segmentCount;
        double durationSec;
        boolean adUrlHint;
        String hostPathPrefix = "";
    }

    /**
     * Conservative VOD discontinuity ad-block filter. Only removes bounded short blocks (<= 60s,
     * <= 20 segments) separated by {@code #EXT-X-DISCONTINUITY} whose host/directory prefix differs
     * from the dominant feature-film blocks or whose segment URLs match explicit ad markers. Never
     * removes more than 40% of total playlist duration.
     */
    static List<String> stripDiscontinuityAds(List<String> lines, String baseUrl) {
        boolean isVod = false;
        boolean hasDiscontinuity = false;
        for (String line : lines) {
            String t = line.trim();
            if ("#EXT-X-ENDLIST".equals(t) || "#EXT-X-PLAYLIST-TYPE:VOD".equals(t)) {
                isVod = true;
            } else if ("#EXT-X-DISCONTINUITY".equals(t)) {
                hasDiscontinuity = true;
            }
        }
        if (!isVod || !hasDiscontinuity) return lines;

        List<String> header = new ArrayList<>();
        List<String> footer = new ArrayList<>();
        List<SegmentBlock> blocks = new ArrayList<>();
        SegmentBlock current = null;
        boolean inFooter = false;
        double pendingDuration = 0.0;

        for (String line : lines) {
            String t = line.trim();
            if ("#EXT-X-ENDLIST".equals(t)) {
                inFooter = true;
                footer.add(line);
                continue;
            }
            if (inFooter) {
                footer.add(line);
                continue;
            }
            if ("#EXT-X-DISCONTINUITY".equals(t)) {
                current = new SegmentBlock();
                blocks.add(current);
                pendingDuration = 0.0;
                continue;
            }
            boolean isSegmentMeta =
                    t.startsWith("#EXTINF:")
                            || t.startsWith("#EXT-X-BYTERANGE:")
                            || t.startsWith("#EXT-X-PROGRAM-DATE-TIME:");
            if (current == null && (isSegmentMeta || (!t.isEmpty() && !t.startsWith("#")))) {
                current = new SegmentBlock();
                blocks.add(current);
            }
            if (current == null) {
                header.add(line);
                continue;
            }
            current.lines.add(line);
            if (t.startsWith("#EXTINF:")) {
                Matcher m = EXTINF_DURATION.matcher(t);
                if (m.find()) {
                    try {
                        pendingDuration = Double.parseDouble(m.group(1));
                    } catch (NumberFormatException ignored) {
                        pendingDuration = 0.0;
                    }
                }
            } else if (!t.isEmpty() && !t.startsWith("#")) {
                current.segmentCount++;
                current.durationSec += pendingDuration;
                pendingDuration = 0.0;
                String resolved = resolveUrl(baseUrl, t);
                if (current.hostPathPrefix.isEmpty()) {
                    current.hostPathPrefix = urlPrefixSignature(resolved);
                }
                String lower = resolved.toLowerCase(Locale.ROOT);
                if (lower.contains("/ad/")
                        || lower.contains("/ads/")
                        || lower.contains("adjump")
                        || lower.contains("advert")
                        || lower.contains("_ad_")
                        || lower.contains("-ad-")) {
                    current.adUrlHint = true;
                }
            }
        }
        if (blocks.size() < 2) return lines;

        Map<String, Double> prefixDurations = new LinkedHashMap<>();
        double totalDuration = 0.0;
        for (SegmentBlock b : blocks) {
            totalDuration += b.durationSec;
            if (!b.hostPathPrefix.isEmpty()) {
                Double prev = prefixDurations.get(b.hostPathPrefix);
                prefixDurations.put(b.hostPathPrefix, (prev == null ? 0.0 : prev) + b.durationSec);
            }
        }
        if (totalDuration <= 0.0) return lines;

        String dominantPrefix = "";
        double dominantDuration = -1.0;
        for (Map.Entry<String, Double> entry : prefixDurations.entrySet()) {
            if (entry.getValue() > dominantDuration) {
                dominantDuration = entry.getValue();
                dominantPrefix = entry.getKey();
            }
        }

        List<SegmentBlock> kept = new ArrayList<>();
        double removedDuration = 0.0;
        for (int i = 0; i < blocks.size(); i++) {
            SegmentBlock b = blocks.get(i);
            boolean shortBlock =
                    b.segmentCount > 0 && b.segmentCount <= 20 && b.durationSec <= 60.0;
            boolean foreignPrefix =
                    !dominantPrefix.isEmpty()
                            && !b.hostPathPrefix.isEmpty()
                            && !dominantPrefix.equals(b.hostPathPrefix);
            boolean likelyAd = shortBlock && (b.adUrlHint || (i > 0 && foreignPrefix));
            if (likelyAd) {
                removedDuration += b.durationSec;
            } else {
                kept.add(b);
            }
        }
        if (kept.isEmpty() || removedDuration <= 0.0 || removedDuration > totalDuration * 0.40) {
            return lines;
        }
        List<String> rebuilt = new ArrayList<>(lines.size());
        rebuilt.addAll(header);
        for (int i = 0; i < kept.size(); i++) {
            if (i > 0) rebuilt.add("#EXT-X-DISCONTINUITY");
            rebuilt.addAll(kept.get(i).lines);
        }
        rebuilt.addAll(footer);
        return rebuilt;
    }

    private static String urlPrefixSignature(String url) {
        try {
            URI u = new URI(url);
            String host = u.getHost() == null ? "" : u.getHost().toLowerCase(Locale.ROOT);
            String path = u.getPath() == null ? "/" : u.getPath();
            int slash = path.lastIndexOf('/');
            String dir = slash > 0 ? path.substring(0, slash) : "/";
            return host + dir;
        } catch (Exception ignored) {
            return "";
        }
    }

    static boolean handle(
            String path,
            String method,
            Map<String, String> queryParams,
            Map<String, String> requestHeaders,
            OutputStream out)
            throws IOException {
        String sid = queryParams.get("sid");
        String targetStr = queryParams.get("t");
        if (sid == null || targetStr == null) {
            LocalProxy.simple(out, 400, "Missing HLS session parameters");
            return false;
        }
        Session session = SESSIONS.get(sid);
        if (session == null) {
            LocalProxy.simple(out, 404, "HLS session expired");
            return false;
        }
        GoldMediaContext context = GoldMediaContext.fromHeaders(session.headers);
        if (context != null) context.check();
        int targetId;
        try {
            targetId = Integer.parseInt(targetStr);
        } catch (NumberFormatException invalid) {
            LocalProxy.simple(out, 400, "Invalid HLS target");
            return false;
        }
        String targetUrl = session.resolveId(targetId);
        if (targetUrl == null || !Cms.isHttp(targetUrl)) {
            LocalProxy.simple(out, 404, "HLS target not found");
            return false;
        }
        if ("/hls".equals(path)) {
            return servePlaylist(session, targetUrl, method, out);
        }
        boolean raw = "1".equals(queryParams.get("raw"));
        return serveSegment(session, targetId, targetUrl, method, raw, requestHeaders, out);
    }

    private static boolean servePlaylist(
            Session session, String targetUrl, String method, OutputStream out) throws IOException {
        HttpURLConnection conn = openUpstream(targetUrl, session.headers, null);
        try {
            int code = conn.getResponseCode();
            String finalUrl = conn.getURL() != null ? conn.getURL().toString() : targetUrl;
            if (code >= 400) {
                LocalProxy.simple(out, code, "Upstream playlist HTTP " + code);
                return false;
            }
            byte[] rawBytes = readAllBounded(conn.getInputStream(), 8 * 1024 * 1024);
            String text = new String(rawBytes, StandardCharsets.UTF_8);
            String rewritten =
                    rewritePlaylist(
                            text,
                            finalUrl,
                            session.stripAds,
                            (resolved, isPlaylist, isRaw) -> {
                                int id = session.registerUrl(resolved);
                                return buildLocalUrl(
                                        isPlaylist ? "/hls" : "/seg", session.id, id, isRaw);
                            });
            if (session.prefetch != null && conn.getHeaderField("Set-Cookie") != null) session.prefetch.disable();
            registerPrefetchPlaylist(session, finalUrl, rewritten);
            byte[] payload = rewritten.getBytes(StandardCharsets.UTF_8);
            String headers =
                    "HTTP/1.1 200 OK\r\n"
                            + "Content-Type: application/vnd.apple.mpegurl; charset=utf-8\r\n"
                            + "Cache-Control: no-store\r\n"
                            + "Connection: close\r\n"
                            + "Content-Length: "
                            + payload.length
                            + "\r\n\r\n";
            out.write(headers.getBytes(StandardCharsets.ISO_8859_1));
            if (!"HEAD".equals(method)) {
                out.write(payload);
            }
            out.flush();
            return false;
        } finally {
            RequestScope.detach(conn);
            conn.disconnect();
        }
    }

    private static boolean serveSegment(
            Session session,
            int targetId,
            String targetUrl,
            String method,
            boolean raw,
            Map<String, String> requestHeaders,
            OutputStream out)
            throws IOException {
        String range = requestHeaders != null ? requestHeaders.get("range") : null;
        int previousPrefix = raw || range == null ? 0 : session.prefixFor(targetId);
        SegmentResume resume = previousPrefix == 0 ? null : SegmentResume.parse(range, previousPrefix);
        if (previousPrefix > 0 && resume == null) {
            LocalProxy.simple(out, 400, "Invalid HLS resume range");
            return false;
        }
        HlsVodPrefetch.Response cached = session.prefetch != null && "GET".equals(method) && range == null && !raw
                ? session.prefetch.take(targetUrl) : null;
        HttpURLConnection connection = cached == null ? openUpstream(targetUrl, session.headers,
                resume == null ? range : resume.upstreamRange()) : null;
        // Also disconnect if response-header acquisition itself fails.
        try {
            SegmentBody body = new SegmentBody(connection, cached);
            int code = body.code;
            if (resume != null && code == 416) {
                String total = resume.unsatisfied(body.contentRange);
                String response = "HTTP/1.1 416 Range Not Satisfiable\r\nConnection: close\r\n"
                        + (total == null ? "" : "Content-Range: " + total + "\r\n")
                        + "Content-Length: 0\r\n\r\n";
                out.write(response.getBytes(StandardCharsets.US_ASCII));
                out.flush();
                return false;
            }
            if (code >= 400) {
                LocalProxy.simple(out, code, "Upstream segment HTTP " + code);
                return false;
            }
            String contentType = body.mime;
            long upstreamLength = body.length;
            String contentRange = body.contentRange;
            int discard = 0;
            if (resume != null) {
                contentType = "video/mp2t";
                if (code == 206) {
                    contentRange = resume.toPlayerRange(contentRange, upstreamLength);
                    if (contentRange == null) {
                        LocalProxy.simple(out, 502, "Invalid upstream HLS resume range");
                        return false;
                    }
                } else if (code == 200 && contentRange == null
                        && (upstreamLength < 0 || upstreamLength > previousPrefix)) {
                    // Servers may ignore Range: send the same complete *virtual* segment so
                    // Media3 can discard its already-read bytes locally, as for any HTTP 200.
                    discard = previousPrefix;
                } else {
                    LocalProxy.simple(out, 502, "Invalid upstream HLS resume response");
                    return false;
                }
            }
            if ("HEAD".equals(method)) {
                StringBuilder head =
                        new StringBuilder("HTTP/1.1 ")
                                .append(code)
                                .append(code == 206 ? " Partial Content" : " OK")
                                .append("\r\nConnection: close\r\nContent-Type: ")
                                .append(
                                        contentType != null && LocalProxy.safe(contentType)
                                                ? contentType
                                                : "video/mp2t")
                                .append("\r\n");
                if (contentRange != null && LocalProxy.safe(contentRange)) {
                    head.append("Content-Range: ").append(contentRange).append("\r\n");
                }
                if (upstreamLength >= 0) {
                    head.append("Content-Length: ").append(upstreamLength - discard).append("\r\n");
                }
                head.append("\r\n");
                out.write(head.toString().getBytes(StandardCharsets.ISO_8859_1));
                out.flush();
                return false;
            }

            String lowerPath = targetUrl.split("[?#]", 2)[0].toLowerCase(Locale.ROOT);
            boolean skipProbe =
                    raw
                            || range != null
                            || code != 200
                            || lowerPath.endsWith(".m4s")
                            || lowerPath.endsWith(".mp4")
                            || lowerPath.endsWith(".key")
                            || lowerPath.endsWith(".vtt");

            try (InputStream upstream = body.open()) {
                InputStream bodyStream = upstream;
                int strippedOffset = discard;
                if (!skipProbe) {
                    byte[] probe = new byte[PROBE_LIMIT];
                    int filled = readProbePrefix(upstream, probe);
                    strippedOffset = findTsSyncOffset(probe, filled);
                    ByteArrayInputStream prefixStream =
                            new ByteArrayInputStream(
                                    probe, strippedOffset, Math.max(0, filled - strippedOffset));
                    bodyStream = new SequenceInputStream(prefixStream, upstream);
                    session.rememberPrefix(targetId, strippedOffset);
                } else if (discard > 0) {
                    discardPrefix(upstream, discard);
                }

                String responseMime =
                        strippedOffset > 0
                                ? "video/mp2t"
                                : (contentType != null && LocalProxy.safe(contentType)
                                        ? contentType
                                        : "video/mp2t");
                long finalLength =
                        upstreamLength >= 0 ? Math.max(0L, upstreamLength - strippedOffset) : -1L;
                StringBuilder head =
                        new StringBuilder("HTTP/1.1 ")
                                .append(code)
                                .append(code == 206 ? " Partial Content" : " OK")
                                .append("\r\nConnection: close\r\nContent-Type: ")
                                .append(responseMime)
                                .append("\r\n");
                if (contentRange != null && strippedOffset == 0 && LocalProxy.safe(contentRange)) {
                    head.append("Content-Range: ").append(contentRange).append("\r\n");
                }
                if (finalLength >= 0) {
                    head.append("Content-Length: ").append(finalLength).append("\r\n\r\n");
                } else {
                    head.append("Transfer-Encoding: chunked\r\n\r\n");
                }
                out.write(head.toString().getBytes(StandardCharsets.ISO_8859_1));

                byte[] buf = new byte[64 * 1024];
                int n;
                if (finalLength >= 0) {
                    long remaining = finalLength;
                    while (remaining > 0
                            && (n = bodyStream.read(buf, 0, (int) Math.min(buf.length, remaining)))
                                    != -1) {
                        if (n > 0) {
                            out.write(buf, 0, n);
                            // LocalProxy wraps the socket in a 64KiB buffer. Do not
                            // leave playable bytes there while waiting for upstream's next read.
                            out.flush();
                            remaining -= n;
                        }
                    }
                } else {
                    while ((n = bodyStream.read(buf)) != -1) {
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
                out.flush();
                return false;
            }
        } finally {
            if (cached != null) cached.close();
            if (connection != null) { RequestScope.detach(connection); connection.disconnect(); }
        }
    }

    private static final class SegmentResume {
        private static final Pattern REQUEST = Pattern.compile("bytes=([0-9]+)-([0-9]*)", Pattern.CASE_INSENSITIVE);
        private static final Pattern PARTIAL = Pattern.compile("bytes ([0-9]+)-([0-9]+)/(\\*|[0-9]+)", Pattern.CASE_INSENSITIVE);
        private static final Pattern UNSATISFIED = Pattern.compile("bytes \\*/([0-9]+)", Pattern.CASE_INSENSITIVE);
        final long start, end;
        final int prefix;

        SegmentResume(long start, long end, int prefix) { this.start = start; this.end = end; this.prefix = prefix; }

        static SegmentResume parse(String value, int prefix) {
            Matcher m = REQUEST.matcher(value.trim());
            if (!m.matches()) return null;
            try {
                long start = Long.parseLong(m.group(1));
                long end = m.group(2).isEmpty() ? -1 : Long.parseLong(m.group(2));
                if (start > Long.MAX_VALUE - prefix || end > Long.MAX_VALUE - prefix || (end >= 0 && end < start))
                    return null;
                return new SegmentResume(start + prefix, end < 0 ? -1 : end + prefix, prefix);
            } catch (NumberFormatException invalid) { return null; }
        }

        String upstreamRange() { return "bytes=" + start + "-" + (end < 0 ? "" : Long.toString(end)); }

        String toPlayerRange(String value, long length) {
            if (value == null) return null;
            Matcher m = PARTIAL.matcher(value.trim());
            if (!m.matches()) return null;
            try {
                long first = Long.parseLong(m.group(1));
                long last = Long.parseLong(m.group(2));
                if (first != start || last < first || (end >= 0 && last > end)
                        || (length >= 0 && length != last - first + 1)) return null;
                String playerTotal = m.group(3);
                if (!"*".equals(playerTotal)) {
                    long total = Long.parseLong(playerTotal);
                    if (total <= last) return null;
                    playerTotal = Long.toString(total - prefix);
                }
                return "bytes " + (first - prefix) + "-" + (last - prefix) + "/" + playerTotal;
            } catch (NumberFormatException invalid) { return null; }
        }

        String unsatisfied(String value) {
            if (value == null) return null;
            Matcher m = UNSATISFIED.matcher(value.trim());
            if (!m.matches()) return null;
            try {
                long total = Long.parseLong(m.group(1));
                return total >= prefix ? "bytes */" + (total - prefix) : null;
            } catch (NumberFormatException invalid) { return null; }
        }
    }

    private static void discardPrefix(InputStream in, int remaining) throws IOException {
        byte[] buffer = new byte[Math.min(remaining, 4096)];
        while (remaining > 0) {
            int n = in.read(buffer, 0, Math.min(buffer.length, remaining));
            if (n < 0 || (n == 0 && in.read() < 0)) throw new java.io.EOFException("Short HLS disguise prefix");
            remaining -= n == 0 ? 1 : n;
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
        GoldMediaContext context = GoldMediaContext.fromHeaders(headers);
        if (context != null) context.check();
        HttpURLConnection conn = GoldMediaContext.open(url, headers);
        RequestScope.attach(conn);
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(25000);
        conn.setInstanceFollowRedirects(true);
        boolean hasUa = false;
        for (Map.Entry<String, String> entry : PlaybackRequestHeaders.forAddress(url, headers).entrySet()) {
            String k = entry.getKey();
            String v = entry.getValue();
            if (k == null || v == null || k.equalsIgnoreCase("Host")) continue;
            if (k.equalsIgnoreCase("User-Agent")) hasUa = true;
            conn.setRequestProperty(k, v);
        }
        if (!hasUa) {
            conn.setRequestProperty("User-Agent", "MarcoMovie/0.2.0");
        }
        if (range != null && !range.isEmpty()) {
            conn.setRequestProperty("Range", range);
        }
        return conn;
    }

    /** Forward a confirmed TS prefix immediately; a slow tail must not delay every segment's headers. */
    static int readProbePrefix(InputStream in, byte[] dst) throws IOException {
        int total = 0, searchFrom = 0;
        int limit = Math.min(dst.length, PROBE_LIMIT);
        while (total < limit) {
            int n = in.read(dst, total, Math.min(4096, limit - total));
            if (n < 0) break;
            if (n == 0) {
                int value = in.read();
                if (value < 0) break;
                dst[total++] = (byte) value;
            } else total += n;
            // Require three sync bytes before an early exit. Keep two-packet fallback
            // only in findTsSyncOffset() after EOF/limit for very small complete segments.
            for (int i = searchFrom; i + 2 * TS_PACKET_SIZE < total; i++) {
                if ((dst[i] & 255) == 0x47 && (dst[i + TS_PACKET_SIZE] & 255) == 0x47
                        && (dst[i + 2 * TS_PACKET_SIZE] & 255) == 0x47) return total;
            }
            searchFrom = Math.max(0, total - 2 * TS_PACKET_SIZE);
        }
        return total;
    }

    private static byte[] readAllBounded(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(8192);
        byte[] buf = new byte[8192];
        int n;
        int total = 0;
        while ((n = in.read(buf)) != -1) {
            total += n;
            if (total > maxBytes) throw new IOException("HLS playlist too large");
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }
}
