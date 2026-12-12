package com.pilipala.marcomovie;

import org.json.*;
import java.net.URL;
import java.util.*;

/** Normalizes playback metadata returned by a source, without persisting signed URLs. */
final class MediaOptions {
    static Cms.Episode episode(Cms.Site site, Cms.Episode original, JSONObject result)
            throws Exception {
        Cms.Episode out = new Cms.Episode();
        out.name = original.name;
        out.media = new JSONObject(result.toString());
        if (!GoldEngine.isGold(site)) out.media.remove(GoldMediaContext.OPTION);
        if (original.name != null && !original.name.isEmpty()) {
            out.media.put("_episodeName", original.name);
        }
        if (original.media != null && original.media.has("_lineHopCount")) {
            out.media.put("_lineHopCount", original.media.optInt("_lineHopCount", 0));
        }
        JSONArray qualities = new JSONArray();
        out.url = extractPlayUrl(result.opt("url"), qualities);
        if (out.url.isEmpty()
                && !result.optString("playUrl").isEmpty()
                && Cms.isMedia(result.optString("playUrl"))) {
            out.url = ProxyAddress.rewrite(result.optString("playUrl").trim());
        }
        // Magnet sources answer a play request either with a stream or with nothing at all
        // (the bundle gave up waiting for peers). The episode itself still carries the
        // magnet, so keep it and let the built-in torrent engine take over instead of
        // reporting an unsupported protocol.
        if (out.url.isEmpty() && original != null) {
            String magnet = Cms.magnetFromUrl(original.url);
            if (magnet != null) out.url = magnet;
        }
        Map<String, String> resultHeaders = new LinkedHashMap<>();
        addHeaders(resultHeaders, result.opt("headers"));
        addHeaders(resultHeaders, result.opt("header"));
        for (String key : new String[] {"User-Agent", "UA", "ua"})
            if (!result.optString(key).isEmpty())
                put(resultHeaders, "User-Agent", result.optString(key));
        for (String key : new String[] {"Referer", "referer"})
            if (!result.optString(key).isEmpty())
                put(resultHeaders, "Referer", result.optString(key));
        // Inline credentials belong only to this URL, not even to a same-host alternative.
        out.url = stripInlineHeaders(out.url, qualities.length() == 0 ? resultHeaders : new LinkedHashMap<>());
        out.headers.putAll(baseHeaders(site, original, out.url));
        Cms.mergeHeaders(out.headers, resultHeaders);
        if (qualities.length() > 0) {
            for (int i = 0; i < qualities.length(); i++) {
                JSONObject q = qualities.optJSONObject(i);
                String rawAddress = q.optString("url", "");
                String cleanUrl = stripInlineHeaders(rawAddress, new LinkedHashMap<>());
                Map<String, String> scoped = baseHeaders(site, original, cleanUrl);
                Cms.mergeHeaders(scoped, Cms.inheritedHeaders(out.url, cleanUrl, resultHeaders));
                addHeaders(scoped, q.opt("headers"));
                addHeaders(scoped, q.opt("header"));
                stripInlineHeaders(rawAddress, scoped);
                q.put("url", cleanUrl);
                q.remove("header");
                q.put("headers", new JSONObject(scoped));
                if (i == 0 && cleanUrl.equals(out.url)) {
                    out.headers.clear();
                    out.headers.putAll(scoped);
                    applyCandidateMedia(out.media, q, false);
                }
            }
            out.media.put("qualities", qualities);
        }
        Object subtitles = result.opt("subtitles");
        if (subtitles == null) subtitles = result.opt("subs");
        if (subtitles == null) subtitles = result.opt("subt");
        if (subtitles == null) subtitles = result.opt("sub");
        if (subtitles instanceof String) {
            String text = ((String) subtitles).trim();
            try {
                subtitles =
                        text.startsWith("[")
                                ? new JSONArray(text)
                                : text.startsWith("{") ? new JSONObject(text) : text;
            } catch (JSONException ignored) {
            }
        }
        JSONArray normalized = new JSONArray();
        if (subtitles instanceof JSONArray) {
            JSONArray items = (JSONArray) subtitles;
            for (int i = 0; i < items.length(); i++) subtitle(normalized, items.opt(i), out.url);
        } else if (subtitles != null) subtitle(normalized, subtitles, out.url);
        out.media.put("subtitles", normalized);
        List<String> danmakuUrls = extractDanmakuUrls(result);
        if (!danmakuUrls.isEmpty()) {
            out.media.put("danmaku", danmakuUrls.get(0));
            JSONArray dmArr = new JSONArray();
            for (String u : danmakuUrls) dmArr.put(u);
            out.media.put("danmakuList", dmArr);
        } else {
            out.media.remove("danmaku");
            out.media.remove("danmakuList");
        }
        return out;
    }

    private static Map<String, String> baseHeaders(Cms.Site site, Cms.Episode original, String address) {
        Map<String, String> headers = Cms.inheritedHeaders(site.api, address, site.headers);
        Cms.mergeHeaders(headers, Cms.inheritedHeaders(original.url, address, original.headers));
        return headers;
    }

    private static void addHeaders(Map<String, String> target, Object value) {
        if (value instanceof String) try { value = new JSONObject((String) value); }
        catch (JSONException ignored) { return; }
        if (value instanceof JSONObject) headers(target, (JSONObject) value);
    }

    static JSONObject nextQuality(JSONObject media, boolean live) {
        JSONArray qualities = media.optJSONArray("qualities");
        if (qualities == null || qualities.length() < 2) return null;
        int count = qualities.length();
        int current = Math.max(0, Math.min(count - 1, media.optInt("_qualityIdx", 0)));
        int tried = Math.max(0, media.optInt("_qualityFallbackTried", 0));
        for (int step = 1; step < count && tried + step < count; step++) {
            int index = current + step;
            if (!live && index >= count) break;
            JSONObject candidate = qualities.optJSONObject(index % count);
            if (candidate == null) continue;
            String address = candidate.optString("url", "");
            if (hasPlaybackAddress(address) || (live && LiveQualityPolicy.isEmbyLiveUrl(address))) {
                try {
                    return new JSONObject(candidate.toString()).put("_nextIndex", index % count)
                            .put("_nextTried", tried + step);
                } catch (JSONException ignored) { return null; }
            }
        }
        return null;
    }

    static void advanceQuality(JSONObject media, JSONObject selected, boolean live) {
        try {
            media.put("_qualityIdx", selected.optInt("_nextIndex", 0));
            if (live) media.put("_qualityFallbackTried", selected.optInt("_nextTried", 0));
        } catch (JSONException ignored) { }
    }

    static void applyCandidateMedia(JSONObject media, JSONObject candidate, boolean switching) {
        String mime = mime(candidate);
        JSONObject drm = candidate.optJSONObject("drm");
        if (switching) {
            media.remove("mimeType");
            media.remove("type");
            media.remove("format");
            media.remove("drm");
        }
        try {
            if (mime != null && !mime.isEmpty()) media.put("mimeType", mime);
            if (drm != null) media.put("drm", new JSONObject(drm.toString()));
        } catch (JSONException ignored) { }
    }

    static String extractDanmakuUrl(JSONObject result) {
        List<String> urls = extractDanmakuUrls(result);
        return urls.isEmpty() ? "" : urls.get(0);
    }

    static List<String> extractDanmakuUrls(JSONObject result) {
        if (result == null) return Collections.emptyList();
        LinkedHashSet<String> urls = new LinkedHashSet<>();
        for (String key : new String[] {"danmaku", "dm", "danmu", "danmuku", "barrage"}) {
            if (result.has(key) && result.opt(key) != null && result.opt(key) != JSONObject.NULL) {
                collectDanmakuCandidates(result.opt(key), urls);
            }
        }
        JSONObject extra = result.optJSONObject("extra");
        if (extra != null) {
            for (String key : new String[] {"danmaku", "dm", "danmu", "danmuku", "barrage"}) {
                if (extra.has(key) && extra.opt(key) != null && extra.opt(key) != JSONObject.NULL) {
                    collectDanmakuCandidates(extra.opt(key), urls);
                }
            }
        }
        return new ArrayList<>(urls);
    }

    private static void collectDanmakuCandidates(Object raw, Set<String> out) {
        if (raw == null || raw == JSONObject.NULL) return;
        if (raw instanceof String) {
            String s = ((String) raw).trim();
            if (s.isEmpty()) return;
            if (s.startsWith("[")) {
                try {
                    collectDanmakuCandidates(new JSONArray(s), out);
                    return;
                } catch (JSONException ignored) {
                }
            } else if (s.startsWith("{")) {
                try {
                    collectDanmakuCandidates(new JSONObject(s), out);
                    return;
                } catch (JSONException ignored) {
                }
            }
            if (s.contains("$$$")) {
                for (String part : s.split("\\$\\$\\$")) {
                    collectDanmakuCandidates(part, out);
                }
                return;
            }
            if (s.contains("$http://") || s.contains("$https://") || s.contains("$proxy://")) {
                for (String entry : s.split("#")) {
                    int dollar = entry.indexOf('$');
                    String cand = dollar >= 0 ? entry.substring(dollar + 1).trim() : entry.trim();
                    if (!cand.isEmpty()) {
                        String rewritten = ProxyAddress.rewrite(cand);
                        if (rewritten != null && !rewritten.isEmpty()) out.add(rewritten);
                    }
                }
                return;
            }
            String rewritten = ProxyAddress.rewrite(s);
            if (rewritten != null && !rewritten.isEmpty()) out.add(rewritten);
            return;
        }
        if (raw instanceof JSONObject) {
            JSONObject obj = (JSONObject) raw;
            String u =
                    obj.optString(
                                    "url",
                                    obj.optString(
                                            "uri", obj.optString("src", obj.optString("path", ""))))
                            .trim();
            if (!u.isEmpty()) {
                collectDanmakuCandidates(u, out);
            }
            return;
        }
        if (raw instanceof JSONArray) {
            JSONArray arr = (JSONArray) raw;
            for (int i = 0; i < arr.length(); i++) {
                collectDanmakuCandidates(arr.opt(i), out);
            }
        }
    }

    static boolean hasPlaybackAddress(String value) {
        String address = normalizeCandidateUrl(value);
        return Cms.isMedia(address) || Cms.magnetFromUrl(address) != null
                || (address.regionMatches(true, 0, "webview://", 0, 10)
                        && Cms.isHttp(address.substring(10).trim()));
    }

    static boolean looksLikePlayableUrl(String s) {
        return hasPlaybackAddress(s)
                || (s != null && s.trim().regionMatches(true, 0, "push://", 0, 7));
    }

    static String normalizeCandidateUrl(String raw) {
        if (raw == null) return "";
        String t = raw.trim();
        if (t.isEmpty()) return "";
        return ProxyAddress.rewrite(t.startsWith("//") ? "https:" + t : t);
    }

    static String extractPlayUrl(Object rawUrl, JSONArray qualities) {
        if (rawUrl == null || rawUrl == JSONObject.NULL) return "";
        if (rawUrl instanceof String) {
            String s = ((String) rawUrl).trim();
            if (s.startsWith("[")) {
                try {
                    return extractPlayUrl(new JSONArray(s), qualities);
                } catch (JSONException ignored) {
                }
            } else if (s.startsWith("{")) {
                try {
                    return extractPlayUrl(new JSONObject(s), qualities);
                } catch (JSONException ignored) {
                }
            }
            return normalizeCandidateUrl(s);
        }
        if (rawUrl instanceof JSONObject) {
            JSONObject obj = (JSONObject) rawUrl;
            if (obj.has("urls")) {
                return extractPlayUrl(obj.opt("urls"), qualities);
            }
            if (obj.has("values")) {
                return extractPlayUrl(obj.opt("values"), qualities);
            }
            String u = obj.optString("url", obj.optString("playUrl", "")).trim();
            if (looksLikePlayableUrl(normalizeCandidateUrl(u)) && (obj.has("headers")
                    || obj.has("header") || obj.has("mimeType") || obj.has("type")
                    || obj.has("format") || obj.has("drm")))
                return extractPlayUrl(new JSONArray().put(obj), qualities);
            return normalizeCandidateUrl(u);
        }
        if (rawUrl instanceof JSONArray) {
            JSONArray arr = (JSONArray) rawUrl;
            if (arr.length() == 0) return "";
            // Object alternatives carry their own headers and media declaration. Never
            // select a placeholder/unsupported URL before the first valid quality.
            boolean hasObjects = false;
            for (int i = 0; i < arr.length(); i++) if (arr.opt(i) instanceof JSONObject) hasObjects = true;
            if (hasObjects) {
                String firstUrl = "";
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject item = arr.optJSONObject(i);
                    String name = item == null ? "线路 " + (i + 1)
                            : item.optString("name", item.optString("label", "线路 " + (i + 1)));
                    String u = normalizeCandidateUrl(item == null ? arr.optString(i, "")
                            : item.optString("url", item.optString("playUrl", "")));
                    if (!looksLikePlayableUrl(u)) continue;
                    if (firstUrl.isEmpty()) firstUrl = u;
                    try {
                        JSONObject quality = new JSONObject().put("name", name).put("url", u);
                        if (item != null) for (String key : new String[]{
                                "headers", "header", "mimeType", "type", "format", "drm"}) {
                            if (item.has(key)) quality.put(key, item.opt(key));
                        }
                        qualities.put(quality);
                    } catch (JSONException ignored) { }
                }
                return firstUrl;
            }
            // Case 2: CatVod alternating ["代理原画", "https://media.example/1.mkv", "直连原画",
            // "https://media.example/2.mkv"]
            if (arr.length() >= 2
                    && !looksLikePlayableUrl(arr.optString(0, ""))
                    && looksLikePlayableUrl(arr.optString(1, ""))) {
                String firstUrl = "";
                for (int i = 0; i + 1 < arr.length(); i += 2) {
                    String label = arr.optString(i, "画质 " + (i / 2 + 1)).trim();
                    String u = normalizeCandidateUrl(arr.optString(i + 1, ""));
                    if (looksLikePlayableUrl(u)) {
                        if (firstUrl.isEmpty()) firstUrl = u;
                        try {
                            qualities.put(
                                    new JSONObject()
                                            .put(
                                                    "name",
                                                    label.isEmpty() ? "画质 " + (i / 2 + 1) : label)
                                            .put("url", u));
                        } catch (JSONException ignored) {
                        }
                    }
                }
                if (!firstUrl.isEmpty()) return firstUrl;
            }
            // Case 3: Plain array of URLs ["https://media.example/1.m3u8"]
            String firstUrl = "";
            for (int i = 0; i < arr.length(); i++) {
                String cand = normalizeCandidateUrl(arr.optString(i, ""));
                if (looksLikePlayableUrl(cand)) {
                    if (firstUrl.isEmpty()) firstUrl = cand;
                    try {
                        qualities.put(
                                new JSONObject()
                                        .put("name", "画质 " + (qualities.length() + 1))
                                        .put("url", cand));
                    } catch (JSONException ignored) {
                    }
                }
            }
            return firstUrl;
        }
        return "";
    }

    static String stripInlineHeaders(String rawUrl, Map<String, String> headers) {
        if (rawUrl == null || rawUrl.isEmpty()) return "";
        String url = rawUrl.trim();
        int pipe = url.indexOf('|');
        if (pipe > 0) {
            String tail = url.substring(pipe + 1);
            url = url.substring(0, pipe).trim();
            for (String pair : tail.split("&")) {
                int eq = pair.indexOf('=');
                if (eq > 0) {
                    String k = pair.substring(0, eq).trim();
                    String v = pair.substring(eq + 1).trim();
                    put(headers, k, v);
                }
            }
        }
        java.util.regex.Matcher m =
                java.util.regex.Pattern.compile(
                                "@(?i:Referer|User-Agent|Cookie|Origin|Authorization)=")
                        .matcher(url);
        int first = -1, start = 0;
        String key = null;
        while (m.find()) {
            if (first < 0) first = m.start();
            if (key != null) put(headers, key, url.substring(start, m.start()));
            key = url.substring(m.start() + 1, m.end() - 1);
            start = m.end();
        }
        if (key != null) {
            put(headers, key, url.substring(start));
            url = url.substring(0, first).trim();
        }
        return ProxyAddress.rewrite(url);
    }

    static void put(Map<String, String> target, String key, String value) {
        if (!key.matches("[A-Za-z0-9-]+") || value.contains("\r") || value.contains("\n")) return;
        for (Iterator<String> it = target.keySet().iterator(); it.hasNext(); ) {
            if (it.next().equalsIgnoreCase(key)) it.remove();
        }
        target.put(key, value);
    }

    static void headers(Map<String, String> target, JSONObject object) {
        Iterator<String> keys = object.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            put(target, key, object.optString(key));
        }
    }

    static void subtitle(JSONArray target, Object value, String origin) throws JSONException {
        JSONObject item;
        if (value instanceof JSONObject) item = new JSONObject(value.toString());
        else if (value instanceof String) item = new JSONObject().put("url", value);
        else return;
        String url = item.optString("url", item.optString("uri"));
        try {
            url = new URL(new URL(origin), url).toString();
        } catch (Exception ignored) {
        }
        if (!Cms.isHttp(url) && !url.startsWith("content://") && !url.startsWith("file://")) return;
        item.put("url", url);
        if (!item.has("name")) item.put("name", item.optString("label", "外挂字幕"));
        target.put(item);
    }

    static String subtitleMime(String uri, String declared) {
        if (declared != null && !declared.isEmpty()) return declared;
        String path = uri.split("[?#]", 2)[0].toLowerCase(Locale.ROOT);
        if (path.endsWith(".vtt")) return "text/vtt";
        if (path.endsWith(".ass") || path.endsWith(".ssa")) return "text/x-ssa";
        if (path.endsWith(".ttml") || path.endsWith(".xml")) return "application/ttml+xml";
        return "application/x-subrip";
    }

    static String mime(JSONObject options) {
        for (String key : new String[] {"mimeType", "type", "format"}) {
            String type =
                    options.optString(key, "").split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
            if (type.equals("hls")
                    || type.equals("m3u8")
                      || type.equals("application/mpegurl")
                    || type.equals("application/x-mpegurl")
                    || type.equals("application/vnd.apple.mpegurl")
                    || type.equals("audio/mpegurl")
                    || type.equals("audio/x-mpegurl")) return "application/x-mpegURL";
            if (type.equals("dash") || type.equals("mpd")) return "application/dash+xml";
            // Generic/error response types are not playback declarations. In particular, a
            // source's application/json/text/html must not disable the bounded content probe.
            if (type.startsWith("video/") || type.startsWith("audio/")
                    || type.equals("application/dash+xml")
                    || type.equals("application/vnd.ms-sstr+xml")
                    || type.equals("application/mp4") || type.equals("application/ogg")
                    || type.equals("application/x-matroska")) return type;
        }
        return null;
    }
}
