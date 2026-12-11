package com.pilipala.marcomovie;

import android.net.Uri;
import androidx.media3.common.C;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.HttpDataSource;
import androidx.media3.datasource.TransferListener;
import java.io.IOException;
import java.util.*;
import org.json.JSONArray;
import org.json.JSONObject;

/** Production routing/policies with synthetic source metadata and controlled transport replies. */
public final class PlaybackReliabilityChecks {
    private static int checks;
    private static void check(boolean result, String label) {
        if (!result) throw new AssertionError(label);
        checks++;
        System.out.println("PASS " + label);
    }

    private static Cms.Episode episode(String name) {
        Cms.Episode episode = new Cms.Episode();
        episode.name = name;
        episode.url = "https://catalog.example.invalid/watch";
        return episode;
    }

    private static Cms.Line line(String... labels) {
        Cms.Line line = new Cms.Line();
        for (String label : labels) line.episodes.add(episode(label));
        return line;
    }

    private static void alternatives() throws Exception {
        Cms.Site site = new Cms.Site();
        site.api = "https://catalog.example.invalid/t4";
        site.key = "synthetic";
        site.headers.put("Authorization", "synthetic-source");
        Cms.Episode original = episode("第5集");
        original.headers.put("User-Agent", "Synthetic-Client");
        JSONObject wire = new JSONObject()
                .put("format", "hls")
                .put("headers", new JSONObject().put("Referer", "https://catalog.example.invalid/"))
                .put("header", "{\"Authorization\":\"synthetic-primary\"}")
                .put("url", new JSONArray()
                        .put(JSONObject.NULL)
                        .put(new JSONObject().put("url", "no-media"))
                        .put(new JSONObject().put("url", "//primary.example.invalid/stream")
                                .put("format", "mpd")
                                .put("headers", new JSONObject().put("authorization", "synthetic-option-a")))
                        .put(new JSONObject().put("playUrl", "https://secondary.example.invalid/movie.mkv|Referer=https://secondary.example.invalid/")
                                .put("mimeType", "video/x-matroska")
                                .put("header", "{\"Cookie\":\"synthetic=secondary\"}")));
        Cms.Episode ready = MediaOptions.episode(site, original, wire);
        check(ready.url.equals("https://primary.example.invalid/stream"),
                "provider relative-scheme URL and object array skip invalid rows");
        check("synthetic-option-a".equals(ready.headers.get("authorization"))
                        && "Synthetic-Client".equals(ready.headers.get("User-Agent"))
                        && "https://catalog.example.invalid/".equals(ready.headers.get("Referer")),
                "actual first candidate uses its own header and both header aliases");
        check("application/dash+xml".equals(MediaOptions.mime(ready.media)), "first candidate's DASH hint overrides generic HLS");
        JSONArray quality = ready.media.getJSONArray("qualities");
        JSONObject second = quality.getJSONObject(1);
        PlaybackController.applyCandidateHeaders(site, ready, second);
        check(quality.length() == 2 && !ready.headers.containsKey("authorization")
                        && !ready.headers.containsKey("Authorization") && "synthetic=secondary".equals(ready.headers.get("Cookie")),
                "switching CDN preserves its explicit cookie without inheriting API/first-option authorization");
        check("https://secondary.example.invalid/".equals(ready.headers.get("Referer"))
                        && "video/x-matroska".equals(MediaOptions.mime(ready.media)),
                "alternate keeps its inline header and its own MIME");
        PlaybackController.applyCandidateHeaders(site, ready, new JSONObject()
                .put("url", "https://third.example.invalid/unknown"));
        check(MediaOptions.mime(ready.media) == null && !ready.headers.containsKey("Cookie"),
                "unknown alternate is sniffable rather than inheriting wrong MIME or cookie");
        check(MediaOptions.hasPlaybackAddress("webview://https://example.invalid/watch")
                && MediaOptions.hasPlaybackAddress("magnet:?xt=urn:btih:synthetic")
                && !MediaOptions.hasPlaybackAddress("relative-id"), "normalization agrees with WebView and magnet entry points");
        JSONObject live = new JSONObject().put("_qualityIdx", 2).put("qualities", new JSONArray()
                .put(new JSONObject().put("url", "https://live.example.invalid/first"))
                .put(new JSONObject().put("url", "https://live.example.invalid/second"))
                .put(new JSONObject().put("url", "https://live.example.invalid/third")));
        JSONObject next = MediaOptions.nextQuality(live, true);
        check(next != null && next.optInt("_nextIndex", -1) == 0, "live fallback from the last line tries preceding routes");
        MediaOptions.advanceQuality(live, next, true);
        next = MediaOptions.nextQuality(live, true);
        check(next != null && next.optInt("_nextIndex", -1) == 1, "fallback rotates once through other live routes");
        MediaOptions.advanceQuality(live, next, true);
        check(MediaOptions.nextQuality(live, true) == null, "live fallback cannot cycle indefinitely");
    }

    private static void episodesAndHealth() {
        Cms.Line selected = line("第1集", "第5集");
        Cms.Episode five = selected.episodes.get(1);
        Cms.Line reordered = line("EP05", "EP01");
        check(HistoryResumeMatcher.sameEpisodeOnLine(reordered, selected, five) == reordered.episodes.get(0),
                "normalizes the same episode instead of reusing index on an alternate line");
        check(HistoryResumeMatcher.sameEpisodeOnLine(line("第1集", "第6集"), selected, five) == null,
                "missing episode never substitutes adjacent episode or first episode");
        check(HistoryResumeMatcher.sameEpisodeOnLine(line("S01E05", "S02E05"), selected, five) == null,
                "ambiguous seasons never auto-select");
        Cms.Line seasons = line("S01E05", "S02E05");
        check(HistoryResumeMatcher.sameEpisodeOnLine(seasons, line("第2季 第5集"), episode("第2季 第5集"))
                        == seasons.episodes.get(1), "known season excludes earlier season");
        Cms.Line single = line("蓝光");
        check(HistoryResumeMatcher.sameEpisodeOnLine(single, line("正片"), episode("正片")) == single.episodes.get(0),
                "single-film qualities can still fall back");
        check(PlaybackHealth.recoveryPosition(1, 1000, 15000) == 15000
                && PlaybackHealth.recoveryPosition(8000, 9000, 0) == 8000,
                "recovery retains an active seek but never resumes from obsolete previous progress");
        String a = String.join("", Collections.nCopies(64, "a"));
        String b = String.join("", Collections.nCopies(64, "b"));
        String cat = "http://127.0.0.1:41999/" + a + "/" + b + "/spider/pomo/3/";
        check(PlaybackHealth.isTorrentStartup(cat + "stream?fixture=1", true)
                && !PlaybackHealth.isTorrentStartup(cat + "stream?fixture=1", false)
                && !PlaybackHealth.isTorrentStartup(cat + "api?fixture=1", true)
                && !PlaybackHealth.isTorrentStartup("https://remote.invalid/spider/pomo/3/stream", true),
                "only owned torrent relay routes get longer startup budget, not generic CatPaw HTTP");
        check(PlaybackHealth.isTorrentStartup("http://127.0.0.1:41999/stream/00000000-0000-0000-0000-000000000001/a.mkv", false),
                "local P2P session receives the same startup grace");
        PlaybackHealth health = new PlaybackHealth(0);
        check(!health.timedOut(0, true, 0, false, true)
                && !health.timedOut(60000, true, 0, false, true)
                && health.timedOut(90000, true, 0, false, true), "watchdog allows but bounds torrent preparation");
        check(!health.timedOut(65000, true, 0, true, true)
                && health.timedOut(110000, true, 0, true, true),
                "after preparing, a fresh regular 45-second stall deadline begins");
    }

    private static final class Transport implements DataSource {
        DataSpec request;
        int opens, closes, remaining;
        boolean ordinary, failFirst;
        String eof;
        public long open(DataSpec spec) throws IOException {
            request = spec;
            opens++;
            if (failFirst) throw new IOException("fixture failed after transport allocation");
            if (ordinary) return C.LENGTH_UNSET;
            if (spec.position == 0) { remaining = 4; return 4; }
            Map<String, List<String>> fields = eof == null ? Collections.emptyMap()
                    : Collections.singletonMap("Content-Range", Collections.singletonList(eof));
            throw new HttpDataSource.InvalidResponseCodeException(416, "fixture", null, fields, spec, new byte[0]);
        }
        public int read(byte[] buffer, int offset, int count) {
            int n = Math.min(remaining, count);
            remaining -= n;
            return n == 0 ? C.RESULT_END_OF_INPUT : n;
        }
        public void close() { closes++; }
        public Uri getUri() { return request == null ? null : request.uri; }
        public void addTransferListener(TransferListener listener) { }
        public Map<String, List<String>> getResponseHeaders() {
            return ordinary || request.position > 0 ? Collections.emptyMap()
                    : Collections.singletonMap("Content-Range", Collections.singletonList("bytes 0-3/*"));
        }
    }

    private static void dataSource() throws Exception {
        String opaque = "https://media.example.invalid/token?quality=1080";
        check(!MediaDiskCache.isCacheableDirectUrl(opaque, null)
                && !MediaDiskCache.isCacheableDirectUrl(opaque, "application/octet-stream"),
                "an opaque adaptive manifest cannot be hidden behind the progressive cache");
        check(MediaDiskCache.isCacheableDirectUrl(opaque, "video/mp4")
                && MediaDiskCache.isCacheableDirectUrl("https://media.example.invalid/movie.mkv?sig=fixture", null),
                "proven progressive transfers still use disk caching");
        check(!MediaDiskCache.isCacheableDirectUrl("https://media.example.invalid/movie.mp4", "application/dash+xml")
                && MediaDiskCache.canRelayRaw(opaque, null), "declared adaptive MIME overrides the suffix and native account relay remains available");
        Transport literal = new Transport();
        literal.ordinary = true;
        DataSource data = new MoviePlayer.ChunkedProxyDataSource(literal);
        DataSpec spec = new DataSpec(Uri.parse("http://127.0.0.1:37111/source/index.mpd"));
        data.open(spec);
        check(literal.request == spec && !literal.request.httpRequestHeaders.containsKey("Range"),
                "local DASH manifest does not receive a synthesized progressive Range");
        data.close();
        data = new MoviePlayer.ChunkedProxyDataSource(literal, null, () -> true);
        spec = new DataSpec(Uri.parse("http://127.0.0.1:37111/source/opaque-key"));
        data.open(spec);
        check(literal.request == spec, "known adaptive track preserves extensionless resources/requests");
        data.close();
        literal.failFirst = true;
        int closes = literal.closes;
        try { data.open(spec); throw new AssertionError("expected failed open"); }
        catch (IOException expected) { check(literal.closes == closes + 1, "failed open closes allocated upstream"); }
        data.close();
        check(literal.closes == closes + 1, "request cleanup remains single-owner");
        spec = new DataSpec(Uri.parse("http://127.0.0.1:37111/source/movie.mkv"));
        for (String value : new String[]{null, "bytes */9", "bytes */4"}) {
            Transport chunks = new Transport();
            chunks.eof = value;
            data = new MoviePlayer.ChunkedProxyDataSource(chunks);
            data.open(spec);
            byte[] output = new byte[9];
            check(data.read(output, 0, 9) == 4, "first progressive partial response remains playable");
            try {
                int read = data.read(output, 4, 5);
                check("bytes */4".equals(value) && read == C.RESULT_END_OF_INPUT, "only confirmed length may end a 416 after a partial media response");
            } catch (HttpDataSource.InvalidResponseCodeException invalid) {
                check(!"bytes */4".equals(value) && invalid.responseCode == 416, "unexplained/early 416 is not reported as successful EOF");
            } finally { data.close(); }
            check(chunks.opens == 2 && chunks.closes == 2, "each partial or rejected request closes exactly once");
        }
    }

    public static void main(String[] args) throws Exception {
        alternatives();
        episodesAndHealth();
        dataSource();
        System.out.println("ALL PASS PlaybackReliabilityChecks: " + checks + "; local deterministic cases, no TV or provider");
    }
}
